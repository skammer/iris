(ns agent.telegram.resilience-test
  (:require [agent.chat :as chat]
            [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.telegram-inbox :as inbox]
            [agent.system.events :as events]
            [agent.telegram :as telegram]
            [agent.telegram.api :as api]
            [agent.telegram.maintenance :as maintenance]
            [agent.telegram.test-support :refer [chat-stub eventually temp-db-path update-for]]
            [agent.telegram.topics :as topics]
            [agent.tools.common.telegram :as tools]
            [agent.tools.core :as tool]
            [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]])
  (:import (java.io ByteArrayInputStream)
           (java.nio.file Files)
           (java.nio.file.attribute FileTime)
           (java.time Instant)))

(defn- system-for [store token]
  {:store store :event-bus (events/create-event-bus) :event-sink identity
   :config {:channel-adapters {:telegram {:enabled true :bot-token token
                                         :allowlist {:allow-all? true}}}}})

(def ^:private no-send
  {:send-message-fn (fn [& _])
   :send-message-draft-fn (fn [& _])
   :send-chat-action-fn (fn [& _])})

(deftest only-one-poller-per-bot-and-pending-work-survives-restart
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        system (system-for store "953:fixture")
        fetched (promise)
        processed (promise)
        other-offset (promise)
        first-service (telegram/create-service
                       system (assoc no-send :get-updates-fn
                                     (fn [opts] (deliver fetched (:offset opts)) [])))
        duplicate (telegram/create-service system no-send)
        next-service (telegram/create-service
                      (system-for store "954:fixture")
                      (assoc no-send :get-updates-fn
                             (fn [{:keys [offset]}] (deliver other-offset offset) [])))]
    (try
      (sqlite/save-channel-offset! store :telegram 99000)
      (inbox/enqueue! store "telegram:953" [{:update_id 12 :partition "100"
                                             :update (update-for 12 100 7 "read after restart")}])
      (with-redefs [chat/run! (chat-stub (fn [opts _] (deliver processed opts) {:content "ok"}))]
        (telegram/start! first-service)
        (telegram/start! duplicate)
        (telegram/start! next-service)
        (is (= 13 (deref fetched 3000 ::timeout)))
        (is (nil? (deref other-offset 3000 ::timeout)))
        (is (= :lease-conflict (:state (telegram/health-check duplicate))))
        (is (false? (:healthy (telegram/health-check duplicate))))
        (is (= "telegram:953:12" (:request-id (deref processed 3000 nil))))
        (is (eventually #(:last-success-at (telegram/health-check first-service))))
        (is (eventually #(= "processed" (:status (sqlite/get-channel-inbox-update store "telegram:953" 12))))))
      (finally
        (doseq [service [duplicate next-service first-service]] (telegram/stop! service 1000))
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest forced-stop-does-not-settle-an-interrupted-handler
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        system (system-for store "960:fixture")
        handlers (atom [])
        entered (promise)
        interrupted (promise)
        opts (assoc no-send :get-updates-fn (constantly []))
        first-service (telegram/create-service system opts)
        next-service (telegram/create-service system opts)]
    (try
      (inbox/enqueue! store "telegram:960" [{:update_id 1 :partition "100"
                                             :update (update-for 1 100 7 "recover")}])
      (with-redefs [telegram/process-update! (fn [& _]
                                               (deliver entered true)
                                               (try
                                                 (Thread/sleep 60000)
                                                 (catch InterruptedException _
                                                   (deliver interrupted true))))]
        (telegram/start! first-service)
        (is (true? (deref entered 3000 false)))
        (let [done (get-in (deref @(:workers first-service)) ["100" :done])]
          (telegram/stop! first-service 100)
          (is (true? (deref interrupted 3000 false)))
          (is (true? (deref done 3000 false)))))
      (is (= "received" (:status (sqlite/get-channel-inbox-update store "telegram:960" 1))))
      (with-redefs [telegram/process-update! (fn [_ _ _ update] (swap! handlers conj (:update_id update)))]
        (telegram/start! next-service)
        (is (eventually #(= "processed" (:status (sqlite/get-channel-inbox-update store "telegram:960" 1)))))
        (is (= [1] @handlers)))
      (finally
        (doseq [service [first-service next-service]] (telegram/stop! service 1000))
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest polling-health-reports-backoff-and-stale-cursor-is-cleared
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        offset (promise)
        reply (promise)
        service (telegram/create-service
                 (system-for store "955:fixture")
                 (assoc no-send :get-updates-fn
                        (fn [opts]
                          (deliver offset (:offset opts))
                          @reply
                          (throw (ex-info "Conflict" {:type :telegram-api-error :status 409})))))]
    (try
      (sqlite/save-channel-offset! store "telegram:955" 99000)
      (db/with-connection store
        #(db/execute! % ["UPDATE channel_offsets SET updated_at = ? WHERE source = ?"
                        "2020-01-01T00:00:00Z" "telegram:955"]))
      (telegram/start! service)
      (is (nil? (deref offset 3000 ::timeout)))
      (is (false? (:healthy (telegram/health-check service))))
      (deliver reply true)
      (is (eventually #(= :backoff (:state (telegram/health-check service)))))
      (let [health (telegram/health-check service)]
        (is (false? (:healthy health)))
        (is (= 409 (get-in health [:last-error :status])))
        (is (some? (:retry-at health)))
        (is (:dispatcher-running health)))
      (finally
        (deliver reply true)
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest topics-isolate-sessions-delivery-and-reactions
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        system (system-for store "956:fixture")
        config (get-in system [:config :channel-adapters :telegram])
        chat-id -200
        calls (atom [])
        contexts (atom {})
        opts {:send-chat-action-fn (fn [& _])}
        update (fn [message-id thread-id text]
                 {:update_id message-id
                  :message {:chat {:id chat-id :type "supergroup" :is_forum true}
                            :from {:id 7} :message_id message-id
                            :message_thread_id thread-id :is_topic_message true :text text}})
        reaction (fn [update-id message-id]
                   {:update_id update-id
                    :message_reaction {:chat {:id chat-id :is_forum true} :message_id message-id
                                       :date 200 :user {:id 7} :old_reaction []
                                       :new_reaction [{:type "emoji" :emoji "👍"}]}})]
    (try
      (with-redefs [chat/run! (chat-stub (fn [{:keys [session-id context]} _]
                                         (swap! contexts assoc (:telegram-thread-id context) [session-id context])
                                         {:content (str "reply " (:telegram-thread-id context))}))
                    http/post (fn [_ opts]
                                (let [body (json/parse-string (:body opts) true)]
                                  (swap! calls conj body)
                                  {:status 200 :body {:ok true :result {:message_id (+ 100 (:message_thread_id body))}}}))]
        (telegram/process-update! system config opts (update 11 10 "one"))
        (telegram/process-update! system config opts (update 21 20 "two")))
      (is (not= (first (@contexts 10)) (first (@contexts 20))))
      (is (= [10 20] (mapv :message_thread_id @calls)))
      (is (= 10 (topics/thread-for store "956" chat-id 110)))
      (telegram/process-update! system config opts (reaction 30 110))
      (telegram/process-update! system config opts (reaction 31 21))
      (telegram/process-update! system config opts (reaction 32 999))
      (let [read-tool (tools/create-list-reactions-tool store config)
            react-tool (tools/create-react-tool (assoc config :store store))
            context (second (@contexts 10))]
        (is (= [110] (mapv :message-id (:events (tool/execute read-tool {} context)))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outside the current topic"
                              (tool/execute react-tool {:emoji "👍" :message-id 21} context)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"outside the current topic"
                              (tool/execute react-tool {:emoji "👍" :message-id 999} context)))
        (with-redefs [api/set-message-reaction! (fn [_ cid mid emoji]
                                                 (is (= [chat-id 110 "👍"] [cid mid emoji]))
                                                 true)]
          (is (:applied (tool/execute react-tool {:emoji "👍" :message-id 110} context)))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest stop-targets-the-started-draft-while-the-next-turn-is-queued
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        system (system-for store "957:fixture")
        config (get-in system [:config :channel-adapters :telegram])
        tasks (atom {})
        entered (promise)
        queued (promise)
        release-first (promise)
        release-second (promise)
        cancelled (atom [])
        opts (assoc no-send :active-tasks tasks :async-chat? true)]
    (try
      (with-redefs [chat/run! (fn [_ {:keys [start! request-id]}]
                                (if (= "telegram:957:1" request-id)
                                  (do (start!) (deliver entered true) @release-first)
                                  (do (deliver queued true) @release-second (start!)))
                                {:content "done"})
                    chat/cancel-request! (fn [_ _ request-id]
                                           (swap! cancelled conj request-id)
                                           (deliver release-first true))]
        (telegram/process-update! system config opts (update-for 1 100 7 "first"))
        (is (true? (deref entered 3000 false)))
        (telegram/process-update! system config opts (update-for 2 100 7 "next"))
        (is (true? (deref queued 3000 false)))
        (is (= "telegram:957:1" (get-in @tasks [100 :request-id])))
        (is (= :processed
               (telegram/process-update! system config opts {:update_id 3 :stopped_message_generation
                                                             {:chat {:id 100}
                                                              :draft_id @(get-in @tasks [100 :draft-id])}})))
        (is (= ["telegram:957:1"] @cancelled))
        (deliver release-second true)
        (is (eventually #(empty? @tasks))))
      (finally
        (deliver release-first true)
        (deliver release-second true)
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest streaming-download-enforces-limit-without-size-metadata
  (let [closed? (atom false)
        bytes-read (atom 0)
        stream (proxy [ByteArrayInputStream] [(byte-array 32)]
                 (read [buffer offset length]
                   (let [n (proxy-super read buffer offset length)]
                     (swap! bytes-read + n)
                     n))
                 (close [] (reset! closed? true)))]
    (with-redefs [http/get (fn [_ opts]
                             (is (= :stream (:as opts)))
                             {:status 200 :body stream})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"byte limit exceeded"
                            (api/download-file! "token" "photo.jpg" 4))))
    (is (= 5 @bytes-read))
    (is @closed?)))

(deftest album-crosses-poll-boundaries-and-becomes-one-turn
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        system (system-for store "958:fixture")
        received (atom [])
        event (fn [id caption] {:update_id id
                                :message {:chat {:id 100 :type "private"} :from {:id 7}
                                          :message_id id :media_group_id "album" :caption caption
                                          :photo [{:file_id (str id) :file_size 1}]}})
        service (telegram/create-service
                 system (assoc no-send
                               :get-updates-fn (fn [{:keys [offset]}]
                                                 (case offset nil [(event 1 "caption")]
                                                       2 [(event 2 nil)] []))
                               :get-file-fn (fn [_ id] {:file_path (str id ".jpg")})
                               :download-file-fn (fn [_ _] (byte-array 1))))]
    (try
      (with-redefs [chat/run! (chat-stub (fn [opts _] (swap! received conj opts) {:content "ok"}))]
        (telegram/start! service)
        (is (eventually #(= "processed" (:status (sqlite/get-channel-inbox-update store "telegram:958" 2)))))
        (is (= 1 (count @received)))
        (let [content (get-in @received [0 :messages 0 :content])]
          (is (= [:text :image :image] (mapv :type content)))
          (is (= "caption" (:text (first content))))))
      (finally
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest maintenance-keeps-active-and-referenced-media
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        root (.toFile (Files/createTempDirectory "iris-retention-" (make-array java.nio.file.attribute.FileAttribute 0)))
        now (Instant/now)
        old (.minusSeconds now (* 40 86400))
        create! (fn [name]
                  (let [file (io/file root "100" name)]
                    (io/make-parents file)
                    (spit file "media")
                    (Files/setLastModifiedTime (.toPath file) (FileTime/from old))
                    file))
        retained (create! "11-01-referenced.pdf")
        pending (create! "12-01-pending.pdf")
        orphan (create! "13-01-orphan.pdf")]
    (try
      (let [mapping (sqlite/ensure-channel-session! store {:source :telegram :external-chat-id 100 :title "media"})]
        (sqlite/append-message! store (:session-id mapping) "user" "attachment"
                                {:content-blocks [{:type :file :source {:local-path (str retained)}}]}))
      (inbox/enqueue! store "telegram:959" [{:update_id 12 :partition "100" :update (update-for 12 100 7 "pending")}
                                            {:update_id 13 :update {:update_id 13}}])
      (db/with-connection store
        #(db/execute! % ["UPDATE channel_inbox SET updated_at = ?" (str old)]))
      (maintenance/sweep! store root now)
      (is (.exists retained))
      (is (.exists pending))
      (is (not (.exists orphan)))
      (is (nil? (sqlite/get-channel-inbox-update store "telegram:959" 13)))
      (is (= "received" (:status (sqlite/get-channel-inbox-update store "telegram:959" 12))))
      (finally
        (sqlite/close-store! store)
        (doseq [file (reverse (file-seq root))] (io/delete-file file true))
        (io/delete-file path true)))))
