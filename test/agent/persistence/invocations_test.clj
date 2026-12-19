(ns agent.persistence.invocations-test
  (:require [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.common :as common]
            [agent.persistence.sqlite.invocations :as invocations]
            [agent.persistence.sqlite.requests :as requests]
            [agent.security :as security]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest invocation-contract-is-attempt-owned-redacted-and-reopenable
  (let [path (str (java.io.File/createTempFile "iris-invocations" ".db"))
        owner (requests/new-owner)
        revision (security/sha256-hex "private-rendered-prompt")]
    (try
      (let [installed (let [store (sqlite/create-store {:path path})
                          session (:id (sqlite/create-session! store "invocations"))
                          other (:id (sqlite/create-session! store "other"))]
                      (try
                        (requests/admit! store owner session "request" "input")
                        (let [attempt (requests/activate! store owner session "request")
                              opts {:session-id session :request-id "request" :attempt-id attempt
                                    :step 2 :prompt-revision revision :profile-revision "profile-v2"
                                    :edit {:revision 1 :order [1 nil 3] :saved-tokens 895
                                           :removed [{:ref 2 :role "assistant" :tools ["read"] :tokens 950
                                                      :content "private-rendered-prompt"}]
                                           :note "sensitive working note"}
                                    :permission-profile :admin :permissions #{:filesystem-read :http-request}
                                    :allowed-actions {:http #{:get :head}}
                                    :tools [{:name :fs_read :operation :read :required-permissions #{:filesystem-read}
                                             :description "private-tool-description"}]
                                    :discoverable-tools [:http {:name :log_query :description "private-discovery"}]
                                    :provider :gateway :provider-type :openai-compatible :model "vendor/model"
                                    :workspace-root "/private/testing/workspace-secret-path"
                                    :provider-config {:api-key "test-key-canary"}
                                    :system-prompt "private-rendered-prompt"}]
                          (is (nil? (invocations/record! store (dissoc opts :attempt-id))))
                          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer owns"
                                                (invocations/record! store (assoc opts :attempt-id "retired"))))
                          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256"
                                                (invocations/record! store (assoc opts :prompt-revision "private-prompt"))))
                          (invocations/record! store opts)
                          (invocations/record! store (assoc opts :phase :fallback :provider :alternate :model "other/model"))
                          (let [approval (sqlite/create-tool-approval! store {:tool-name :fs_write :requested-by "fixture" :input {}})]
                            (common/with-connection
                             store #(common/execute! % ["INSERT INTO approval_waits
                                                         (approval_id, session_id, request_id, step, call_id, effect_hash,
                                                          raw_input_json, scope_json, created_at, phase, owner_pid, owner_started_at)
                                                         VALUES (?, ?, 'request', 2, 'call', 'digest', ?, ?, ?, 'claimed', ?, ?)"
                                                        (:id approval) session
                                                        (common/json-string {:content "approval-private-input"})
                                                        (common/json-string {:workspace-root "/approval-private-scope"})
                                                        (common/now-str) (:owner_pid owner) "1970-01-01T00:00:00Z"])))
                          (requests/settle! store owner "request" {:result {:content "saved"}})
                          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer owns"
                                                (invocations/record! store opts)))
                          {:session session :other other :attempt attempt})
                        (finally (sqlite/close-store! store))))
            store (sqlite/create-store {:path path})]
        (try
          (let [{:keys [session other attempt]} installed
                {first-page :invocations cursor :next-after} (invocations/page store session "request" {:limit 1})
                {second-page :invocations} (invocations/page store session "request" {:after cursor})
                [primary fallback] (into first-page second-page)
                snapshot (:contract primary)
                waits (:approval-waits (invocations/wait-phases store session "request"))
                persisted (pr-str [primary fallback waits])]
            (is (= [:model :fallback] (mapv :phase [primary fallback])))
            (is (= [attempt 2 1] ((juxt :attempt-id :step :contract-version) primary)))
            (is (= ["admin" "profile-v2" "gateway" "openai-compatible" "vendor/model" revision]
                   ((juxt :permission-profile :profile-revision :provider :provider-type :model :prompt-revision) snapshot)))
            (is (= ["filesystem-read" "http-request"] (:permissions snapshot)))
            (is (= {:http ["get" "head"]} (:allowed-actions snapshot)))
            (is (= {:revision 1 :order [1 nil 3] :saved-tokens 895
                    :removed [{:ref 2 :role "assistant" :tools ["read"] :tokens 950}]} (:edit snapshot)))
            (is (= ["http" "log_query"] (:discoverable-tools snapshot)))
            (is (= [{:name "fs_read" :operation "read" :permissions ["filesystem-read"]}] (:tools snapshot)))
            (is (re-matches #"sha256:[0-9a-f]{64}" (:workspace-id snapshot)))
            (is (not-any? #(str/includes? persisted %)
                          ["test-key-canary" "sensitive working note" "private-rendered-prompt" "workspace-secret-path" "private-tool-description"
                           "private-discovery" "approval-private-input" "approval-private-scope"]))
            (is (= "alternate" (get-in fallback [:contract :provider])))
            (is (= [{:step 2 :phase :unknown :decision :pending :error-type :process-interrupted}]
                   (mapv #(select-keys % [:step :phase :decision :error-type]) waits)))
            (is (empty? (:invocations (invocations/page store other "request" {}))))
            (is (empty? (:approval-waits (invocations/wait-phases store other "request")))))
          (finally (sqlite/close-store! store))))
      (finally (io/delete-file path true)))))
