(ns agent.iris2-test
  (:require [agent.tools.common.context :as context-tool]
            [agent.tools.common.workspace :as workspace]
            [agent.tools.core :as tools]
            [agent.cron.briefing :as briefing]
            [agent.runtime.loop :as runtime]
            [agent.persistence.sqlite.conversation :as conversation]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest workspace-briefing-includes-note-tails
  (let [root (io/file "target" (str "briefing-" (random-uuid)))
        cfg {:root (str root) :owner 42}
        file (io/file root "memory" "NOW.md")]
    (io/make-parents file)
    (spit file (str (apply str (repeat 12000 "я")) " evidence at the end"))
    (is (str/ends-with? (workspace/briefing cfg {:telegram-chat-id 42}) "evidence at the end"))
    (is (nil? (workspace/briefing cfg {:telegram-chat-id 8})))))

(deftest context-control-is-bound-to-the-calling-turn
  (let [registry (-> (tools/create-registry)
                     (tools/register-tool (workspace/workspace-tool {:owner 42}))
                     (tools/register-tool (context-tool/create-tool)))
        child {:context-meter (atom {:step 2}) :permissions #{} :delegated? true}
        parent {:context-meter (atom {:step 9}) :permissions #{}}
        call #(tools/execute-tool registry :context %1 %2)]
    (is (= {:requested true} (call {:action "compact" :summary "Child work"} child)))
    (is (= {:step 9} (call {:action "meter"} parent)))
    (is (= {:step 2 :compact true} (call {:action "meter"} child)))
    (is (thrown? Exception (tools/execute-tool registry :workspace {:action "list"} child)))
    (is (thrown? Exception (call {:action "meter"} {})))
    (doseq [input [{:action "meter" :session-id "parent"} {:action "read" :path "NOW.md"}
                   {:action "sql_query" :sql "select 1"} {:action "meter" :summary "private"}]]
      (is (thrown? Exception (call input child))))))

(deftest private-tools
  (let [cfg {:owner 42}
        context {:telegram-chat-id 42 :permissions #{:memory-read :memory-write}
                 :context-meter (atom {:step 3})}
        registry (tools/register-tool (tools/create-registry) (workspace/workspace-tool cfg))]
    (is (workspace/authorized? cfg context))
    (is (not (workspace/authorized? cfg (assoc context :telegram-thread-id 1))))
    (is (not (workspace/authorized? cfg {:telegram-chat-id 8})))
    (is (not (workspace/authorized? cfg {:cron-run-id "a" :permissions #{:workspace}})))
    (is (workspace/authorized? cfg {:cron-run-id "a" :permissions #{:workspace} :owner-session "s"}))
    (is (= {:step 3} (tools/execute-tool registry :workspace {:action "meter"} context)))
    (is (= {:requested true} (tools/execute-tool registry :workspace {:action "compact"} context)))
    (is (:compact @(:context-meter context)))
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

(deftest bounded-worker
  (let [limit #'briefing/step-limit
        plan #'runtime/worker-step
        ctx {:result-tool? true :private-worker? true :max-steps 12
             :planner-messages [] :tools [{:name :workspace}] :step-no 9}]
    (is (= 12 (limit "look up an event" :iris-research)))
    (is (= 24 (limit "file notes" :iris-dream)))
    (is (= 6 (limit "@steps 6\nheartbeat" :iris-research)))
    (is (= 32 (limit "@steps 500\nanything" :iris-research)))
    (is (= 2 (limit "@steps 0\nanything" :iris-research)))
    (is (= ctx (plan ctx)))
    (is (= [:workspace] (mapv :name (:tools (plan (assoc ctx :step-no 10))))))
    (is (= [:return_result] (mapv :name (:tools (plan (assoc ctx :step-no 11))))))
    (is (= [:workspace] (mapv :name (:tools (plan (assoc ctx :step-no 11 :private-worker? false))))))))
