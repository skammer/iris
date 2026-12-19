(ns agent.tools.authority-test
  (:require [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.requests :as requests]
            [agent.security :as security]
            [agent.tools.approvals :as approvals]
            [agent.tools.authority :as authority]
            [agent.tools.common.shell :as shell]
            [agent.tools.core :as tools]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(defn- registry [store]
  (-> (tools/create-registry {:approval-check (approvals/create-policy-hook {:store store})})
      (assoc :authority {:owner 42})
      (tools/register-tool (shell/create-bash-tool {:default-decision :allow :rules []}))))

(defn- attempt [registry input context]
  (try (:stdout (tools/execute-tool registry :bash {:command input}
                                   (merge {:user "operator" :permissions #{:shell-exec} :yolo? true} context)))
       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest authority-before-effects
  (let [file (java.io.File/createTempFile "authority" ".db")
        store (sqlite/create-store {:path (str file)})
        reg (registry store)]
    (try
      (doseq [scope [{:delegated? true} {:private-worker? true} {:telegram-chat-id 41}
                     {:telegram-chat-id 42 :telegram-thread-id 123}]]
        (is (= :tool-blocked (attempt reg "printf no" scope))))
      (is (= :cron-action-not-authorized (attempt reg "printf no" {:cron-run-id "x"})))
      (is (= :approval-required (attempt reg "printf yes" {})))
      (let [id (:id (first (sqlite/list-tool-approvals store)))
            ctx {:approval-id id}]
        (approvals/approve! store id "owner" "one call")
        (doseq [[command scope] [["printf other" {}] ["printf yes" {:user "other"}]
                                 ["printf yes" {:session-id "other"}]]]
          (is (= :tool-blocked (attempt reg command (merge ctx scope)))))
        (let [calls (mapv (fn [_] (future (attempt reg "printf yes" ctx))) (range 2))]
          (is (= {"yes" 1 :tool-blocked 1} (frequencies (map deref calls)))))
        (is (= "consumed" (:status (sqlite/get-tool-approval store id))))
        (is (= :tool-blocked (attempt (registry store) "printf yes" ctx))))
      (finally (sqlite/close-store! store) (io/delete-file file true)))))

(deftest explicit-autonomy-only
  (doseq [name [:browser :bash :write :edit :wasm_execute :telegram_send_document :unknown
                :http :vetka :system_reload]]
    (is (authority/protected? {} {:source :builtin :name name} {} :read {})))
  (doseq [name [:read :context]]
    (is (authority/protected? {} {:source :mcp :name name} {} :read {})))
  (doseq [name [:context :workspace :web_search :web_extract :subagent :message_get]]
    (is (not (authority/protected? {} {:source :builtin :name name} {} :act {})))))

(deftest scheduled-command-is-data
  (let [file (java.io.File/createTempFile "authority" ".txt")
        run {:trigger :scheduled :job-id "job" :job-revision 3 :scheduled-for "t"
             :snapshot {:prompt "read"}}
        grant {:revision 3 :prompt (security/sha256-hex "read")
               :commands [["/usr/bin/printf" "%s" :reference :text]]
               :files {(str file) (security/sha256-hex "")}}
        reg (assoc-in (registry nil) [:authority :grants "job"] grant)
        scope #(assoc (authority/run-scope %) :used (atom #{}))
        ctx {:cron-run-id "r" :scheduled-scope (scope run)}
        cmd "/usr/bin/printf %s t '$(printf injected)'"]
    (try
      (is (string? (requests/input-hash {:context {:scheduled-scope (authority/run-scope run)}})))
      (doseq [r [(assoc run :trigger :manual) (assoc run :job-id "other")
                 (assoc run :job-revision 4) (assoc-in run [:snapshot :prompt] "other")]]
        (is (= :cron-action-not-authorized (attempt reg cmd (assoc ctx :scheduled-scope (scope r))))))
      (is (= :cron-action-not-authorized (attempt reg (str cmd "; true") ctx)))
      (is (= "t$(printf injected)" (attempt reg cmd ctx)))
      (is (= :cron-action-not-authorized (attempt reg cmd ctx)))
      (spit file "changed")
      (is (= :cron-action-not-authorized (attempt reg cmd (assoc ctx :scheduled-scope (scope run)))))
      (finally (io/delete-file file true)))))

(deftest scheduled-scalar-arguments
  (let [file (java.io.File/createTempFile "authority" ".txt")
        policy {:grants {"sensors" {:revision 8 :prompt "hash"
                                    :commands [["read" :reference :number :number-or-null]]
                                    :files {(str file) (security/sha256-hex "")}}}}
        scope {:job "sensors" :revision 8 :prompt "hash" :reference "2026-12-15T06:00:00Z"}
        parse #(authority/scheduled-argv policy (assoc scope :used (atom #{})) %)]
    (try
      (is (= ["read" (:reference scope) "-1.2" "null"]
             (parse "read \"2026-12-15T06:00:00Z\" '-1.2' null")))
      (is (= ["read" (:reference scope) "1" "2"]
             (parse "read '2026-12-15T06:00:00Z' 1 \"2\"")))
      (doseq [cmd ["read \"yesterday\" 1 null" "read 2026-12-15T06:00:00Z null 1"
                   "read 2026-12-15T06:00:00Z 1 $(id)" "read 2026-12-15T06:00:00Z 1 2;"]]
        (is (nil? (parse cmd))))
      (finally (io/delete-file file true)))))

(deftest local-admin-is-opt-in-and-owner-chat-only
  (let [policy {:owner 42 :owner-admin? true}
        ctx {:permission-profile :chat :telegram-chat-id 42 :yolo? true}
        protected? #(authority/protected? policy {:source :builtin :name %1} {} :act (merge ctx %2))]
    (doseq [tool [:bash :write :edit :system_reload]]
      (is (not (protected? tool {})))
      (is (authority/protected? {:owner 42} {:source :builtin :name tool} {} :act ctx)))
    (doseq [scope [{:delegated? true} {:private-worker? true} {:telegram-chat-id 41}
                   {:telegram-thread-id 123} {:telegram-topic-scoped? true} {:yolo? false}
                   {:permission-profile :api} {:cron-run-id "x"} {:approval-id "past"}]]
      (is (protected? :bash scope)))
    (doseq [tool [:http :telegram_send_document :cronjob :homeassistant :vetka]]
      (is (protected? tool {})))
    (is (authority/protected? policy {:source :mcp :name :bash} {} :act ctx))
    (is (= "ok" (attempt (assoc (registry nil) :authority policy) "printf ok" ctx)))))
