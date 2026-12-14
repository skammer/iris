(ns agent.telegram.adapter-streaming-test
  (:require
   [agent.telegram.test-support :refer [chat-stub recording-opts rich-test-config temp-db-path update-for]]
   [agent.chat :as chat]
   [agent.persistence.sqlite :as sqlite]
   [agent.system.events :as system-events]
   [agent.telegram :as telegram]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]))

(deftest telegram-records-typing-failures
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        typing-failure (promise)
        system {:store store
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [event]
                              (when (= :telegram.operation.failed (:event-type event))
                                (deliver typing-failure event)))}
        config {:bot-token "token"
                :allowlist {:allow-all? true}}
        opts {:send-message-fn (fn [_ _] nil)
              :send-chat-action-fn (fn [_ _]
                                     (throw (ex-info "typing failed" {:type :typing-down})))}]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [_ _emit!]
                                 (is (some? (deref typing-failure 1000 nil)))
                                 {:content "pong"}))]
        (is (= :processed
               (telegram/process-update! system config opts (update-for 1 100 7 "hi")))))
      (let [failure (deref typing-failure 1000 nil)]
        (is (= :typing (get-in failure [:payload :operation])))
        (is (= "typing failed" (get-in failure [:payload :message])))
        (is (= :typing-down (get-in failure [:payload :type]))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-sends-typing-while-chat-running
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        actions (atom [])
        typing-seen (promise)
        system {:store store
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}}
        opts {:send-message-fn (fn [_ _] nil)
              :send-chat-action-fn (fn [chat-id action]
                                     (swap! actions conj {:chat-id chat-id
                                                          :action action})
                                     (deliver typing-seen true))}]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [_ _emit!]
                                 (is (true? (deref typing-seen 1000 false)))
                                 {:content "pong"}))]
        (is (= :processed
               (telegram/process-update! system config opts (update-for 1 100 7 "hi")))))
      (is (some #(= {:chat-id 100 :action "typing"} %) @actions))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest only-terminal-answer-reaches-telegram
  (doseq [rich? [true false] durable? [true false]]
    (let [path (temp-db-path)
          store (sqlite/create-store {:path path :evict-on-close? true})
          system {:store store :event-bus (system-events/create-event-bus) :event-sink (constantly nil)
                  :config {:tools {:display {:telegram {:show-tool-calls? true}}}}}
          recordings (zipmap [:sent :html-sent :drafts :rich-sent :rich-drafts] (repeatedly #(atom [])))
          queued (atom [])
          opts (cond-> (recording-opts recordings)
                 durable? (assoc :enqueue-reply-fn #(swap! queued conj [%1 %2])))]
      (try
        (with-redefs [chat/run!
                      (chat-stub
                       (fn [_ emit!]
                         (dotimes [i 4]
                           (emit! :message-update {:thinking-delta "private"})
                           (emit! :message-update {:delta "checking"})
                           (emit! :message-end {:tool-turn? true :role "assistant" :content "checking"})
                           (emit! :tool-execution-start {:tool-name "shell" :tool-call-id i})
                           (emit! :tool-execution-end {:receipt {:tool-name "shell" :tool-call-id i
                                                                 :status :ok :result "sensitive"}}))
                         (emit! :message-end {:final? true :content "done"})
                         {:content "<think>private</think>done"}))]
          (is (= :processed (telegram/process-update! system (assoc (rich-test-config) :rich-messages? rich?)
                                                    opts (update-for 1 100 7 "hi")))))
        (is (= (if durable? [[true {:text "done" :rich? rich? :reply-markup {:remove_keyboard true}}]] [])
               @queued))
        (is (= (if durable? [] [{:chat-id 100 (if rich? :markdown :text) "done"}])
               (mapcat deref (vals (dissoc recordings :rich-drafts)))))
        (is (every? #(and rich? (= "<tg-thinking>Думаю…</tg-thinking>" (:markdown %)))
                    @(:rich-drafts recordings)))
        (finally
          (sqlite/close-store! store)
          (io/delete-file path true))))))
