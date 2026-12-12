(ns agent.api.chat-flow-test
  (:require
   [agent.api.test-support :refer [->TestProvider eventually free-port http-get http-post http-post-form http-post-legacy message-text sse-data-lines started-test-system temp-db-path]]
   [agent.api :as api]
   [agent.chat :as chat]
   [agent.runtime.context-pack :as context-pack]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]))

(deftest api-chat-request-id-reuses-result-and-rejects-different-input
  (let [path (temp-db-path)
        port (free-port)
        base-url (str "http://127.0.0.1:" port)
        {:keys [server]} (started-test-system path port #(assoc-in % [:memory :notes :extractor :enabled] false))
        submit #(http-post (str base-url "/v1/chat/completions") %)]
    (try
      (let [session-id (-> (http-post (str base-url "/v1/sessions") {:title "idempotency"})
                           :body (json/parse-string true) :id)
            other-id (-> (http-post (str base-url "/v1/sessions") {:title "separate"})
                         :body (json/parse-string true) :id)
            request {:session_id session-id :request_id "browser-123" :prompt "persist once"}
            response (submit request)
            repeated (submit request)
            streamed (http-post-legacy (str base-url "/v1/chat/completions") (assoc request :stream true))
            status (-> (http-get (str base-url "/v1/sessions/" session-id "/requests/browser-123"))
                       :body (json/parse-string true))
            history (-> (http-get (str base-url "/v1/sessions/" session-id "/messages")) :body (json/parse-string true))]
        (is (= [200 200 200] (mapv :status [response repeated streamed])))
        (is (= "browser-123" (-> repeated :body (json/parse-string true) :request_id)))
        (is (str/includes? (:body streamed) "test-response"))
        (is (= ["persist once" "test-response"] (mapv :content (:data history))))
        (is (= "completed" (get-in status [:data :phase])))
        (let [model-phase (some #(when (= "model" (:phase %)) %) (:invocations status))]
          (is (= "chat" (get-in model-phase [:contract :permission-profile])))
          (is (seq (get-in model-phase [:contract :tools])))
          (is (re-matches #"[0-9a-f]{64}" (or (get-in model-phase [:contract :prompt-revision]) ""))))
        (is (= [] (:approval-waits status)))
        (is (= 404 (:status (http-get (str base-url "/v1/sessions/" other-id "/requests/"
                                           (get-in status [:data :request-id]))))))
        (is (= 409 (:status (submit (assoc request :prompt "different")))))
        (is (= 400 (:status (submit (dissoc request :session_id)))))
        (is (= 400 (:status (submit (-> request (dissoc :request_id) (assoc :steer true)))))))
      (finally
        (api/stop-server! server)
        (io/delete-file path true)))))

(deftest api-steering-repacks-input-arriving-during-context-preparation
  (let [path (temp-db-path)
        port (free-port)
        base-url (str "http://127.0.0.1:" port)
        messages* (atom nil)
        {:keys [system server]} (started-test-system path port
                                                    #(assoc-in % [:memory :notes :extractor :enabled] false)
                                                    (->TestProvider messages*))
        session-id (-> (http-post (str base-url "/v1/sessions") {:title "steering"})
                       :body (json/parse-string true) :id)
        prepare (promise) release (promise) blocked? (atom false)
        pack-context context-pack/pack-context
        submit (fn [fields]
                 (http-post (str base-url "/v1/chat/completions") (assoc fields :session_id session-id)))]
    (try
      (with-redefs [context-pack/pack-context (fn [input]
                                                (when (compare-and-set! blocked? false true)
                                                  (deliver prepare true)
                                                  @release)
                                                (pack-context input))]
        (let [active (future (submit {:request_id "active" :prompt "initial prompt"}))]
          (is (true? (deref prepare 3000 false)))
          (let [steered (future (submit {:request_id "steering" :prompt "important adjustment" :steer true}))]
            (is (eventually #(= 1 (:queued-count (chat/session-state system session-id)))))
            (deliver release true)
            (is (= 200 (:status (deref active 5000 nil))))
            (let [response (deref steered 5000 nil)]
              (is (= 200 (:status response)))
              (is (= "Steering added to the active request."
                     (-> response :body (json/parse-string true) (get-in [:choices 0 :message :content])))))
            (is (some #(= "important adjustment" (message-text %)) @messages*)))))
      (finally
        (deliver release true)
        (api/stop-server! server)
        (io/delete-file path true)))))

(deftest api-session-chat-flow-test
  (let [path (temp-db-path)
        port (free-port)
        base-url (str "http://127.0.0.1:" port)
        messages* (atom nil)
        {:keys [server]} (started-test-system
                         path port
                         #(-> %
                              (assoc-in [:memory :notes :extractor :enabled] false)
                              (assoc-in [:chat :compaction :max-context-tokens] 100000)
                              (assoc-in [:tools :http :allow-private?] true)
                              (assoc-in [:tools :shell :rules] [])
                              (update-in [:tools :permissions :api] conj :shell-exec))
                         (->TestProvider messages*))]
    (try
      (let [bad-session (http-post (str base-url "/v1/sessions") {:title 42})
            bad-chat (http-post (str base-url "/v1/chat/completions")
                                {:messages [{:role "bogus" :content "hello"}]})
            ui-index (http-get base-url)
            ui-dashboard (http-get (str base-url "/ui/dashboard"))
            ui-operator-board (http-get (str base-url "/ui/operator-board"))
            health (http-get (str base-url "/health"))
            health-body (json/parse-string (:body health) true)
            tools (http-get (str base-url "/v1/tools"))
            tools-body (json/parse-string (:body tools) true)
            tool-exec (http-post (str base-url "/v1/tools/ls/execute")
                                 {:input {:path "."}
                                  :permissions ["filesystem-read"]})
            tool-exec-body (json/parse-string (:body tool-exec) true)
            shell-exec-blocked (http-post (str base-url "/v1/tools/bash/execute")
                                          {:input {:command "printf hello"}})
            shell-approval-create (http-post (str base-url "/v1/tool-approvals")
                                             {:tool "bash"
                                              :input {:command "printf hello"}
                                              :reason "test shell"})
            shell-approval-create-body (json/parse-string (:body shell-approval-create) true)
            approval-id (get-in shell-approval-create-body [:data :id])
            shell-approval-approve (http-post (str base-url "/v1/tool-approvals/" approval-id "/approve")
                                              {:actor "tester"
                                               :reason "ok"})
            shell-approved-exec (http-post (str base-url "/v1/tools/bash/execute")
                                           {:input {:command "printf hello"}
                                            :approval_id approval-id})
            shell-approved-exec-body (json/parse-string (:body shell-approved-exec) true)
            skills (http-get (str base-url "/v1/skills"))
            skills-body (json/parse-string (:body skills) true)
            memory-surfaces (http-get (str base-url "/v1/memory/surfaces"))
            memory-surfaces-body (json/parse-string (:body memory-surfaces) true)
            prompt-memory (http-get (str base-url "/v1/memory/prompt"))
            ui-prompt-memory (http-get (str base-url "/ui/memory/prompt"))
            old-memory-search (http-post (str base-url "/v1/memory/search")
                                         {:query "hello"})
            memory-recall (http-post (str base-url "/v1/memory/recall")
                                     {:query "hello"})
            memory-recall-body (json/parse-string (:body memory-recall) true)
            old-fact-save (http-post (str base-url "/v1/memory/facts")
                                     {:subject "alice"
                                      :predicate "likes"
                                      :object "clojure"
                                      :scope {:type "global"}})
            old-fact-search (http-post (str base-url "/v1/memory/facts/search")
                                       {:query "alice"
                                        :scope {:type "global"}})
	            ui-memory-search (http-post-form (str base-url "/ui/memory/search")
	                                             "query=hello")
	            channel-adapters (http-get (str base-url "/v1/channel-adapters"))
            channel-adapters-body (json/parse-string (:body channel-adapters) true)
            created (http-post (str base-url "/v1/sessions") {:title "api-test"})
            created-body (json/parse-string (:body created) true)
            session-id (:id created-body)
            ui-chat-page (http-get (str base-url "/chat/" session-id))
            ui-created (http-post-form (str base-url "/ui/sessions") "title=ui-test")
            session-detail (http-get (str base-url "/ui/session-detail?session_id=" session-id))
            session-messages (http-get (str base-url "/ui/session-messages?session_id=" session-id))
            completion (http-post (str base-url "/v1/chat/completions")
                                  {:session_id session-id
                                   :prompt "hello"})
            ui-chat (http-post-form (str base-url "/ui/chat")
                                    (str "session_id=" session-id "&prompt=hello+ui"))
            streamed (http-post-legacy (str base-url "/v1/chat/completions")
                                       {:session_id session-id
                                        :prompt "hello"
                                        :stream true})
            streamed-lines (sse-data-lines (:body streamed))
            events (http-get (str base-url "/v1/events"))
            events-body (json/parse-string (:body events) true)
            messages (http-get (str base-url "/v1/sessions/" session-id "/messages"))
            messages-body (json/parse-string (:body messages) true)]
        (is (= 400 (:status bad-session)))
        (is (= 400 (:status bad-chat)))
        (is (= 200 (:status ui-index)))
        (is (str/includes? (:body ui-index) "web-components.js"))
        (is (= 200 (:status ui-chat-page)))
        (is (str/includes? (:body ui-chat-page) (str "/ui/shell?tab=chat&amp;session_id=" session-id)))
        (is (= 200 (:status ui-dashboard)))
        (is (str/includes? (:body ui-dashboard) "Current deployment"))
        (is (str/includes? (:body ui-dashboard) "pending approvals"))
        (is (= 200 (:status ui-operator-board)))
        (is (str/includes? (:body ui-operator-board) "Operator Board"))
        (is (str/includes? (:body ui-operator-board) "Approval queue"))
        (is (str/includes? (:body ui-operator-board) "Kernel receipts"))
        (is (= 200 (:status health)))
        (is (= (count (:data tools-body)) (get-in health-body [:tools :count])))
        (is (= true (get-in health-body [:memory :healthy])))
        (is (= 1 (get-in health-body [:channel-adapters :count])))
        (is (map? (:health-snapshot health-body)))
        (is (= "ok" (get-in health-body [:health-snapshot :components :api :status])))
        (is (= "ok" (get-in health-body [:health-snapshot :components :sqlite :status])))
        (is (integer? (get-in health-body [:health-snapshot :components :runtime :restart-count])))
        (is (map? (get-in health-body [:sse :metrics])))
        (is (integer? (get-in health-body [:sse :metrics :opened])))
        (is (= 200 (:status tools)))
        (is (every? (set (map :name (:data tools-body)))
                    ["read" "http" "bash" "memory_recall" "cronjob" "system_reload"]))
        (is (= "builtin" (get-in tools-body [:data 0 :source])))
        (is (= 200 (:status tool-exec)))
        (is (vector? (get-in tool-exec-body [:data :entries])))
        (is (= 403 (:status shell-exec-blocked)))
        (is (= 201 (:status shell-approval-create)))
        (is (re-matches #"[0-9a-f]{64}" (get-in shell-approval-create-body [:data :input_hash])))
        (is (= ["shell-exec"] (get-in shell-approval-create-body [:data :requested_permissions])))
        (is (string? (get-in shell-approval-create-body [:data :expires_at])))
        (is (= 200 (:status shell-approval-approve)))
        (is (= 200 (:status shell-approved-exec)))
        (is (= "hello" (get-in shell-approved-exec-body [:data :stdout])))
        (is (= 200 (:status skills)))
        (is (every? (set (mapv :name (:data skills-body)))
                    ["memory-vault" "dream" "distill"]))
        (is (= 200 (:status memory-surfaces)))
	        (is (= ["search" "vault"] (mapv :name (:data memory-surfaces-body))))
        (is (= 404 (:status prompt-memory)))
        (is (= 404 (:status ui-prompt-memory)))
        (is (= 404 (:status old-memory-search)))
        (is (= 200 (:status memory-recall)))
        (is (= "hello" (:query memory-recall-body)))
        (is (vector? (:results memory-recall-body)))
        (is (= 404 (:status old-fact-save)))
        (is (= 404 (:status old-fact-search)))
        (is (= 200 (:status ui-memory-search)))
        (is (str/includes? (:body ui-memory-search) "Recall Results"))
        (is (= 200 (:status channel-adapters)))
        (is (= ["telegram"] (mapv :name (:data channel-adapters-body))))
        (is (= 201 (:status created)))
        (is (= 200 (:status ui-created)))
        (is (str/includes? (:body ui-created) "datastar-patch-elements"))
        (is (str/includes? (:body ui-created) "Untitled session"))
        (is (str/includes? (:body ui-created) "session-link--active"))
        (is (str/includes? (:body ui-created) "/ui/session/live?session_id="))
        (is (= 200 (:status session-detail)))
        (is (str/includes? (:body session-detail) session-id))
        (is (= 200 (:status session-messages)))
        (is (str/includes? (:body session-detail) "/ui/session/live?session_id="))
        (is (= 200 (:status completion)))
        (is (= 200 (:status ui-chat)))
        ;; /ui/chat streams via chat/run! fallback → final patch frame contains "hello world".
        (is (str/includes? (:body ui-chat) "hello world"))
        (is (= 200 (:status streamed)))
        (is (str/includes? (first streamed-lines) "\"role\":\"assistant\""))
        (is (some #(str/includes? % "\"event_type\":\"agent-start\"") streamed-lines))
        (is (some #(str/includes? % "\"content\":\"hello world\"") streamed-lines))
        (is (= "[DONE]" (last streamed-lines)))
        (is (= 200 (:status events)))
        (is (some #{"session.created"} (map :event_type (:data events-body))))
        (is (some #{"message-end"} (map :event_type (:data events-body))))
        (is (= 6 (count (:data messages-body))))
        (is (= "test-response" (get-in messages-body [:data 1 :content])))
        (is (= "hello ui" (get-in messages-body [:data 2 :content])))
        (is (= "hello world" (get-in messages-body [:data 3 :content])))
        (is (= "hello" (get-in messages-body [:data 4 :content])))
        (is (= "hello world" (get-in messages-body [:data 5 :content])))
        (let [memory? #(str/starts-with? (message-text %) "Relevant memory JSON: ")
              dialogue (remove #(or (= "system" (:role %)) (memory? %)) @messages*)]
          (is (some #(str/includes? (message-text %) "# SOUL") @messages*))
          (is (some memory? @messages*))
          (is (= ["user" "assistant" "user" "assistant" "user"] (mapv :role dialogue)))
          (is (= ["hello" "test-response" "hello ui" "hello world" "hello"]
                 (mapv message-text dialogue)))))
      (finally
        (api/stop-server! server)
        (io/delete-file path true)))))
