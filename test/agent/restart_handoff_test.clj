(ns agent.restart-handoff-test
  (:require
   [agent.chat :as chat]
   [agent.persistence.sqlite :as sqlite]
   [agent.restart-handoff :as restart-handoff]
   [agent.system.events :as events]
   [agent.telegram :as telegram]
   [agent.telegram.api :as tg-api]
   [agent.telegram.test-support :refer [chat-stub]]
   [agent.test.chat-harness :as harness]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]))

(defn- temp-db-path []
  (.getAbsolutePath (java.io.File/createTempFile "iris-handoff-" ".db")))

(defn- wait-for-status [store handoff-id expected]
  (loop [remaining 100]
    (let [handoff (sqlite/get-restart-handoff store handoff-id)]
      (cond
        (= expected (:status handoff)) handoff
        (zero? remaining) handoff
        :else (do
                (Thread/sleep 10)
                (recur (dec remaining)))))))

(deftest dispatch-pending-runs-persisted-message-as-next-turn-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "handoff")
        handoff (restart-handoff/schedule!
                 {:store store}
                 {:session-id (:id session)
                  :message "check service health"
                  :permission-profile :admin})
        turn-opts (promise)]
    (try
      (with-redefs [chat/run! (fn [_ opts]
                                (deliver turn-opts opts)
                                {:content "healthy"})]
        (is (= 1 (restart-handoff/dispatch-pending! {:store store})))
        (let [opts (deref turn-opts 1000 ::timeout)
              completed (wait-for-status store (:id handoff) :succeeded)
              [message] (sqlite/list-messages store (:id session))]
          (is (not= ::timeout opts))
          (is (= [{:role "user" :content "check service health"}]
                 (:messages opts)))
          (is (false? (:persist-user? opts)))
          (is (= :admin (:permission-profile opts)))
          (is (= (:id handoff) (get-in opts [:context :restart-handoff-id])))
          (is (= (:id handoff) (get-in message [:metadata :restart-handoff-id])))
          (is (= :succeeded (:status completed)))
          (is (zero? (restart-handoff/dispatch-pending! {:store store})))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest running-handoff-is-reclaimed-after-another-restart-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "reclaim")
        handoff (restart-handoff/schedule!
                 {:store store}
                 {:session-id (:id session) :message "continue"})]
    (try
      (is (= 1 (:attempts (first (sqlite/claim-restart-handoffs! store)))))
      (with-redefs [chat/run! (fn [_ _] {:content "done"})]
        (is (= 1 (restart-handoff/dispatch-pending! {:store store})))
        (let [completed (wait-for-status store (:id handoff) :succeeded)]
          (is (= :succeeded (:status completed)))
          (is (= 2 (:attempts completed)))
          (is (= 1 (sqlite/count-messages store (:id session))))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest automatic-handoff-runs-through-real-chat-queue-test
  (let [h (harness/start!)]
    (try
      (let [session-id (harness/create-session! h "restart integration")
            handoff (restart-handoff/schedule!
                     (:system h)
                     {:session-id session-id
                      :message "verify after restart"})]
        (is (= 1 (restart-handoff/dispatch-pending! (:system h))))
        (let [completed (wait-for-status (:store h) (:id handoff) :succeeded)
              messages (harness/list-messages h session-id)]
          (is (= :succeeded (:status completed)))
          (is (= ["user" "assistant"] (mapv :role messages)))
          (is (= "verify after restart" (:content (first messages))))))
      (finally
        (harness/stop! h)))))

(deftest telegram-handoff-resumes-in-the-original-topic
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        session-id (:session-id (sqlite/ensure-channel-session! store {:source :telegram
                                                                     :external-chat-id "bot:123:-100:42"
                                                                     :title "Telegram handoff"}))
        sent (atom [])
        typing (promise)
        turn-opts (promise)
        system {:store store :event-bus (events/create-event-bus) :event-sink identity
                :config {:channel-adapters {:telegram {:enabled true
                                                       :bot-token "123:fixture"
                                                       :allowlist {:user-ids [7]}}}}}
        service (telegram/create-service
                 system
                 {:send-message-fn (fn [chat-id text]
                                     (swap! sent conj [chat-id (:thread-id tg-api/*destination*) text]))
                  :send-chat-action-fn (fn [chat-id action]
                                         (deliver typing [chat-id (:thread-id tg-api/*destination*) action]))})
        system (assoc system :telegram-service service)
        route {:bot-id "123" :user-id "7"
               :chat {:id -100 :type "supergroup" :is_forum true :thread-id 42}}
        handoff (restart-handoff/schedule!
                 system {:session-id session-id :message "resume export" :telegram-route route})]
    (try
      (reset! (:running? service) true)
      (is (nil? (telegram/handoff-runner system (assoc route :bot-id "456"))))
      (is (nil? (telegram/handoff-runner system (assoc route :user-id "8"))))
      (with-redefs [chat/run! (chat-stub
                               (fn [opts _]
                                 (deliver turn-opts opts)
                                 (deref typing 1000 ::timeout)
                                 {:content "export complete"}))]
        (is (= 1 (restart-handoff/dispatch-pending! system)))
        (is (= :succeeded (:status (wait-for-status store (:id handoff) :succeeded))))
        (let [opts (deref turn-opts 1000 ::timeout)]
          (is (= session-id (:session-id opts)))
          (is (false? (:persist-user? opts)))
          (is (= route (:telegram-handoff-route opts))))
        (is (= [-100 42 "typing"] (deref typing 1000 ::timeout)))
        (is (= [[-100 42 "export complete"]] @sent))
        (is (= 1 (sqlite/count-messages store session-id))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest revoked-telegram-handoff-never-falls-back-to-chat
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        session-id (:session-id (sqlite/ensure-channel-session! store {:source :telegram
                                                                     :external-chat-id "bot:123:77"
                                                                     :title "Telegram"}))
        calls (atom 0)
        system {:store store :config {:channel-adapters {:telegram {:enabled true :bot-token "123:test"
                                                                   :allowlist {:user-ids []}}}}}
        service (telegram/create-service system)
        handoff (restart-handoff/schedule! system {:session-id session-id :message "resume"
                                                   :telegram-route {:bot-id "123" :user-id "77"
                                                                    :chat {:id 77}}})]
    (try
      (reset! (:running? service) true)
      (with-redefs [chat/run! (fn [& _] (swap! calls inc) {})]
        (restart-handoff/dispatch-pending! (assoc system :telegram-service service))
        (let [result (wait-for-status store (:id handoff) :failed)]
          (is (= :failed (:status result)))
          (is (nil? (:message-id result)))
          (is (zero? @calls))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))
