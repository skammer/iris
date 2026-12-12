(ns agent.telegram.outbound-test
  (:require [agent.chat :as chat]
            [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.telegram-outbox :as outbox]
            [agent.system.events :as system-events]
            [agent.telegram :as telegram]
            [agent.telegram.api :as api]
            [agent.telegram.outbound :as outbound]
            [agent.telegram.test-support :refer [chat-stub eventually rich-test-config temp-db-path update-for]]
            [clj-http.multipart :as multipart]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(defn- with-store [f]
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})]
    (try
      (f store)
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest slow-upload-preserves-topic-order-and-other-topics-progress
  (with-store
    (fn [store]
      (let [token "9201:test"
            route (api/destination store 100 5)
            other (api/destination store 100 7)
            started (promise)
            release (promise)
            calls (atom [])]
        (with-redefs [api/send-document!
                      (fn [& _]
                        (swap! calls conj [:document (:thread-id api/*destination*)])
                        (deliver started true)
                        @release
                        (throw (ex-info "Socket timed out" {:type :telegram-transport-error})))
                      api/send-reply!
                      (fn [_ _ payload]
                        (swap! calls conj [(:text payload) (:thread-id api/*destination*)])
                        [{:message_id (:thread-id api/*destination*)}])]
          (outbound/enqueue! store token route "file" :document {:document "file-id"} nil)
          (outbound/enqueue! store token route "reply" :reply {:text "reply"} nil)
          (outbound/enqueue! store token other "other" :reply {:text "other"} nil)
          (let [{:keys [worker drain! stop!]}
                (outbound/start! store token (fn [_] (throw (ex-info "Event store unavailable" {}))))]
            (try
              (is (true? (deref started 2000 false)))
              (is (eventually #(= :sent (:delivery-status (outbox/status store "9201" 100 7 "other")))))
              (is (= :queued (:delivery-status (outbox/status store "9201" 100 5 "reply"))))
              (drain!)
              (deliver release true)
              (is (not= ::timeout (deref worker 3000 ::timeout)))
              (is (eventually #(= :sent (:delivery-status (outbox/status store "9201" 100 5 "reply")))))
              (is (= :unknown (:delivery-status (outbox/status store "9201" 100 5 "file"))))
              (is (= [5] (:message-ids (outbox/status store "9201" 100 5 "reply"))))
              (is (= 1 (count (filter #{[:document 5]} @calls))))
              (finally
                (deliver release true)
                (stop!)
                (is (not= ::timeout (deref worker 3000 ::timeout)))))))))))

(deftest restart-keeps-queued-items-and-does-not-replay-a-claimed-send
  (let [path (temp-db-path)
        token "9202:test"
        calls (atom [])]
    (try
      (let [store (sqlite/create-store {:path path})]
        (try
          (let [route (api/destination store 100 nil)]
            (outbound/enqueue! store token route "sending" :reply {:text "uncertain"} nil)
            (outbound/enqueue! store token route "queued" :reply {:text "pending"} nil)
            (is (= "sending" (:id (outbox/claim! store "9202")))))
          (finally (sqlite/close-store! store))))
      (let [store (sqlite/create-store {:path path})]
        (try
          (with-redefs [api/send-reply! (fn [_ _ payload]
                                         (swap! calls conj (:text payload))
                                         [{:message_id 123}])]
            (let [{:keys [worker stop!]} (outbound/start! store token nil)]
              (try
                (is (eventually #(= :sent (:delivery-status (outbox/status store "9202" 100 nil "queued")))))
                (is (= :unknown (:delivery-status (outbox/status store "9202" 100 nil "sending"))))
                (is (= ["pending"] @calls))
                (finally (stop!) (deref worker 3000 nil)))))
          (finally (sqlite/close-store! store))))
      (finally (io/delete-file path true)))))

(deftest final-reply-is-durable-and-idempotent-on-update-replay
  (with-store
    (fn [store]
      (let [system {:store store :event-bus (system-events/create-event-bus)
                    :event-sink (constantly nil)}
            config (rich-test-config)
            opts {:durable-delivery? true :send-message-fn (fn [& _] (throw (AssertionError. "unexpected send")))
                  :send-rich-message-fn (fn [& _] (throw (AssertionError. "unexpected rich send")))
                  :send-chat-action-fn (constantly nil)}
            update (update-for 1 100 7 "hi")]
        (with-redefs [chat/run! (chat-stub (fn [_ emit!]
                                            (emit! :message-end {:content "ok" :final? true})
                                            {:content "ok"}))]
          (dotimes [_ 2] (is (= :processed (telegram/process-update! system config opts update)))))
        (let [job (outbox/claim! store "default")]
          (is (= "reply" (:kind job)))
          (outbox/settle! store (:id job) :sent {})
          (is (nil? (outbox/claim! store "default"))))))))

(deftest document-snapshot-keeps-filename-in-multipart
  (with-redefs [api/multipart-request!
                (fn [_ method parts]
                  (let [part (second parts)]
                    (is (= "sendDocument" method))
                    (is (= "document" (:part-name part)))
                    (is (= "knob.stl" (.getFilename (multipart/make-multipart-body part))))
                    {:message_id 1}))]
    (is (= {:message_id 1} (api/send-document-bytes! "token" 100 (byte-array [1 2 3]) "knob.stl" nil)))))

(deftest enqueue-between-empty-claim-and-wait-wakes-worker
  (let [empty-claim (promise)
        release (promise)
        sent (promise)
        queued? (atom false)
        token "9204:test"]
    (with-redefs [outbox/mark-interrupted-unknown! (constantly nil)
                  outbox/enqueue! (fn [& _] (reset! queued? true) {:delivery-status :queued})
                  outbox/claim! (fn [& _]
                                  (if (compare-and-set! queued? true false)
                                    {:id "answer"}
                                    (do (deliver empty-claim true) @release nil)))
                  outbox/settle! (fn [& _] (deliver sent true))
                  outbound/workers-per-bot 1
                  outbound/idle-poll-ms 30000
                  outbound/delivery-outcome (fn [& _] {:state :sent})]
      (let [{:keys [worker stop!]} (outbound/start! nil token nil)]
        (try
          (is (deref empty-claim 2000 false))
          (outbound/enqueue! nil token {:chat-id 100} "answer" :reply {:text "ok"} nil)
          (deliver release true)
          (is (deref sent 2000 false))
          (finally
            (deliver release true)
            (stop!)
            (is (not= ::timeout (deref worker 2000 ::timeout)))))))))

(deftest rate-limit-resumes-at-the-unconfirmed-part
  (with-store
    (fn [store]
      (let [token "9299:test"
            calls (atom [])
            route (api/destination store 100 8)
            status #(outbox/status store "9299" 100 8 "parts")]
        (with-redefs [api/request! (fn [_ _ body]
                                    (let [n (count (swap! calls conj (:text body)))]
                                      (if (= n 2)
                                        (throw (ex-info "Limited" {:type :telegram-api-error :status 429
                                                                   :body {:parameters {:retry_after 1}}}))
                                        {:message_id n})))]
          (outbound/enqueue! store token route "parts" :reply {:text (apply str (repeat 4000 "x"))} nil)
          (let [{:keys [worker stop!]} (outbound/start! store token nil)]
            (try
              (is (eventually #(and (= 2 (count @calls)) (= :queued (:delivery-status (status))))))
              (is (nil? (outbox/claim! store "9299")))
              (is (eventually #(= :sent (:delivery-status (status)))))
              (is (= [1 3] (:message-ids (status))))
              (is (= 3 (count @calls)))
              (is (= (second @calls) (last @calls)))
              (finally (stop!) (deref worker 3000 nil)))))))))

(deftest service-rechecks-recipients-on-restart
  (with-store
    (fn [store]
      (let [token "9298:test"
            calls (atom [])
            system {:store store :event-sink identity
                    :config {:channel-adapters {:telegram {:enabled true :bot-token token
                                                           :allowlist {:user-ids [7]}}}}}
            service (telegram/create-service
                     system {:durable-delivery? true :get-updates-fn (fn [_] (Thread/sleep 20) [])
                             :menu-request-fn (fn [& _])})]
        (doseq [[chat user id] [[100 nil "revoked"] [-100 "7" "allowed"] [-100 "8" "removed"]]]
          (outbound/enqueue! store token (assoc (api/destination store chat nil) :user-id user)
                             id :reply {:text id} nil))
        (with-redefs [api/send-reply! (fn [_ _ payload] (swap! calls conj (:text payload)) [])]
          (try
            (telegram/start! service)
            (doseq [[chat id expected] [[100 "revoked" :failed] [-100 "allowed" :sent] [-100 "removed" :failed]]]
              (is (eventually #(= expected (:delivery-status (outbox/status store "9298" chat nil id))))))
            (is (= ["allowed"] @calls))
            (finally (telegram/stop! service 2000))))))))
