(ns agent.iris2-test
  (:require [agent.tools.common.workspace :as workspace]
            [agent.tools.core :as tools]
            [agent.cron.briefing :as briefing]
            [agent.persistence.sqlite.conversation :as conversation]
            [clojure.test :refer [deftest is]]))

(deftest private-tools
  (let [cfg {:owner 42}
        context {:telegram-chat-id 42 :permissions #{:memory-read :memory-write}
                 :workspace-meter (atom {:step 3})}
        registry (tools/register-tool (tools/create-registry) (workspace/workspace-tool cfg))]
    (is (workspace/authorized? cfg context))
    (is (not (workspace/authorized? cfg (assoc context :telegram-thread-id 1))))
    (is (not (workspace/authorized? cfg {:telegram-chat-id 8})))
    (is (not (workspace/authorized? cfg {:cron-run-id "a" :permissions #{:workspace}})))
    (is (workspace/authorized? cfg {:cron-run-id "a" :permissions #{:workspace} :owner-session "s"}))
    (is (= {:step 3} (tools/execute-tool registry :workspace {:action "meter"} context)))
    (is (= {:requested true} (tools/execute-tool registry :workspace {:action "compact"} context)))
    (is (:compact @(:workspace-meter context)))
    (with-redefs [workspace/call! (fn [_ req] (:params req))]
      (is (= [1 "b" nil 0.1] (tools/execute-tool registry :workspace
                                                 {:action "sql_execute" :sql "insert" :params [1 "b" nil 0.1]}
                                                 (assoc context :permission-profile :cron :owner-session "s"
                                                        :cron-run-id "r" :permissions #{:workspace :memory-read :memory-write})))))))

(deftest private-snapshot
  (let [system {:config {:tools {:workspace {:owner 42 :root "resources" :route "bot:1:42"}}}}
        job {:id "test" :prompt "@prompt DREAM.md changes" :timezone "UTC" :tool-profile :iris-dream}]
    (with-redefs-fn {#'briefing/private-session (constantly "s")
                     #'briefing/previous (constantly {:cursor 22})
                     #'briefing/read-prompt (constantly "Dream")}
      (fn []
        (with-redefs [conversation/dialogue (constantly [])]
          (is (:skip-idle (briefing/snapshot system job)))
          (is (thrown? Exception (briefing/snapshot system (assoc-in job [:notification :target]
                                                                      {:adapter :telegram :recipient 43})))))
        (with-redefs [conversation/dialogue (constantly [{:id 23 :role "user" :content "театр"}])]
          (let [snap (briefing/snapshot system job)]
            (is (false? (:skip-idle snap)))
            (is (= 23 (:cursor snap)))
            (is (= "s" (:owner-session snap)))
            (is (re-find #"театр" (:prompt snap)))))))))
