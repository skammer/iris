(ns agent.telegram.conversation-test
  (:require [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.common :as db]
            [agent.telegram.sessions :as sessions]
            [agent.telegram.test-support :refer [temp-db-path]]
            [agent.tools.common.memory :as memory]
            [agent.tools.core :as tools]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest linear-dialogue-across-rotations
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        chat {:id 42 :bot-id "19" :thread-id 3}
        registry (-> (tools/create-registry)
                     (tools/register-tool (memory/create-message-search-tool {:store store}))
                     (tools/register-tool (memory/create-message-get-tool {:store store})))]
    (try
      (let [first-id (:session-id (sessions/ensure-session! store chat))
            old (sqlite/append-message! store first-id "user" "Камерный театр")
            _ (sqlite/append-message! store first-id "assistant" "театр hidden branch" {:select-leaf? false})
            _ (sqlite/append-message! store first-id "assistant" "театр ignored" {:excluded-from-context? true})
            _ (sqlite/append-message! store first-id "assistant" "театр checking" {:tool-calls [{:id "tool"}]})
            middle (:session-id (sessions/reset-session! store chat))
            reply (sqlite/append-message! store middle "assistant" ""
                                          {:content-blocks [{:type :thinking :text "private"}
                                                            {:type :text :text "театр найден"}]})
            current (:session-id (sessions/reset-session! store chat))
            other (:session-id (sessions/ensure-session! store (assoc chat :thread-id 4)))
            foreign (sqlite/append-message! store other "user" "театр unrelated")
            ctx {:session-id current :telegram-chat-id 42 :permissions #{:memory-read}}
            search #(tools/execute-tool registry :message_search % ctx)
            read-id #(tools/execute-tool registry :message_get {:id (:id %)} ctx)
            result (search {:query "театр"})]
        (is (str/includes? result "Камерный театр"))
        (is (str/includes? result "театр найден"))
        (is (not (re-find #"hidden|checking|ignored|unrelated|private" result)))
        (is (str/ends-with? (read-id old) "Камерный театр"))
        (is (= "Message not found" (read-id foreign)))
        (is (thrown? clojure.lang.ExceptionInfo (search {:query "театр" :session-id other})))
        (is (str/includes? (search {:before-id (:id reply)}) "Камерный театр"))
        (is (str/includes? (search {:after-id (:id old)}) "театр найден"))
        (db/with-connection store
          #(db/execute! % ["INSERT INTO conversation_reports(run_id,route,content,delivered_at)
                            VALUES ('r1','bot:19:42:3','Concert','2026-01-01T10:00:00Z'),
                                   ('r2','bot:19:42:4','Concert elsewhere','2026-01-01T10:00:00Z')"]))
        (is (str/includes? (search {:query "Concert"}) "Concert"))
        (is (not (str/includes? (search {:query "Concert"}) "elsewhere")))
        (is (str/ends-with? (read-id {:id -1}) "Concert"))
        (is (= "No messages found" (search {:before-id (:id foreign)})))
        (dotimes [n 13] (sqlite/append-message! store middle "user" (str "Recent " n)))
        (is (str/includes? (:excerpt (sessions/previous-dialogue-context store (sqlite/get-session store current) "театр"))
                           "Камерный театр")))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))
