(ns agent.telegram.reactions-test
  (:require
   [agent.chat :as chat]
   [agent.persistence.sqlite :as sqlite]
   [agent.system.events :as system-events]
   [agent.telegram :as telegram]
   [agent.telegram.api :as api]
   [agent.telegram.test-support :refer [chat-stub eventually temp-db-path update-for]]
   [agent.tools.common.telegram :as telegram-tools]
   [agent.tools.core :as tools]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]))

(deftest reactions-follow-the-telegram-update-and-tool-path
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        config {:bot-token "123:fixture" :allowlist {:user-ids [7] :chat-ids [-100]}}
        system {:store store :event-bus (system-events/create-event-bus) :event-sink identity}
        opts {:send-message-fn (fn [& _])
              :send-chat-action-fn (fn [& _])
              :send-message-draft-fn (fn [& _])}
        emoji {:type "emoji" :emoji "👍"}
        change {:chat {:id -100} :message_id 50 :date 101
                :user {:id 7} :old_reaction [] :new_reaction [emoji]}
        individual {:update_id 1 :message_reaction change}
        counts {:update_id 2
                :message_reaction_count {:chat {:id -100} :message_id 50 :date 102
                                         :reactions [{:type emoji :total_count 4}]}}
        removal {:update_id 3 :message_reaction
                 (assoc change :date 103 :old_reaction [emoji] :new_reaction [])}
        blocked {:update_id 4 :message_reaction
                 (assoc change :chat {:id -200} :user {:id 8})}
        bot-change {:update_id 5 :message_reaction
                    (assoc change :user {:id 7 :is_bot true})}
        read-tool (telegram-tools/create-list-reactions-tool store config)
        react-tool (telegram-tools/create-react-tool config)
        calls (atom [])
        seen (atom nil)
        updates (atom [individual counts removal blocked bot-change bot-change])
        service (telegram/create-service
                 (assoc-in system [:config :channel-adapters :telegram] (assoc config :enabled true))
                 (assoc opts :get-updates-fn (fn [_] (first (swap-vals! updates (constantly []))))))]
    (try
      (with-redefs [chat/run! (fn [& _] (throw (AssertionError. "Reaction started a turn")))]
        (telegram/start! service)
        (is (eventually #(= "processed" (:status (sqlite/get-channel-inbox-update store "telegram:123" 3)))))
        (telegram/stop! service 1000))
      (is (= 6 (:last-offset (telegram/health-check service))))
      (is (= "{\"update_id\":4}" (:raw_json (sqlite/get-channel-inbox-update store "telegram:123" 4))))
      (is (empty? (sqlite/list-channel-session-mappings store :telegram)))
      (is (= :processed (telegram/process-update! system config opts removal)))
      (is (empty? (:events (tools/execute read-tool {} {:telegram-chat-id -200}))))
      (let [other-bot (telegram-tools/create-list-reactions-tool store {:bot-token "456:fixture"})]
        (is (empty? (:events (tools/execute other-bot {} {:telegram-chat-id -100})))))
      (with-redefs [api/request! (fn [_ method params]
                                   (swap! calls conj [method params])
                                   true)
                    chat/run! (chat-stub
                               (fn [{:keys [context]} _]
                                 (reset! seen (tools/execute read-tool {:target "reply"} context))
                                 (tools/execute react-tool {:emoji "👍"} context)
                                 (tools/execute react-tool {:target "reply" :emoji nil} context)
                                 {:content "ok"}))]
        (is (= :processed
               (telegram/process-update!
                system config opts
                (-> (update-for 6 -100 7 "React to this and clear the previous reaction")
                    (assoc-in [:message :message_id] 51)
                    (assoc-in [:message :reply_to_message] {:message_id 50 :chat {:id -100}}))))))
      (is (= {:current-message-id 51 :replied-to-message-id 50}
             (dissoc @seen :events)))
      (is (= ["change" "counts" "change"] (mapv :kind (:events @seen))))
      (is (= [] (get-in @seen [:events 0 :new])))
      (is (= [{:reaction emoji :count 4}] (get-in @seen [:events 1 :counts])))
      (is (= [emoji] (get-in @seen [:events 2 :new])))
      (is (= [["setMessageReaction" {:chat_id -100 :message_id 51 :reaction [emoji]}]
              ["setMessageReaction" {:chat_id -100 :message_id 50 :reaction []}]]
             @calls))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"requires a Telegram session"
                            (tools/execute react-tool {:message-id 51 :emoji "👍"} {})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no such Telegram message"
                            (tools/execute react-tool {:emoji "👍" :target "reply"}
                                           {:telegram-chat-id -100})))
      (finally
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))
