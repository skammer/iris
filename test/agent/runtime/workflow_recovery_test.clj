(ns agent.runtime.workflow-recovery-test
  (:require
   [agent.api :as api]
   [agent.chat :as chat]
   [agent.chat.delegation :as delegation]
   [agent.chat.service :as chat-service]
   [agent.chat.test-support :as chat-test]
   [agent.config :as config]
   [agent.llm.core :as llm]
   [agent.magi.core :as magi]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.effects :as effects]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.workflows :as workflows]
   [agent.test.chat-harness :as harness]
   [agent.tools.common.magi :as magi-tool]
   [agent.tools.core :as tools]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]))

(defrecord ReviewProvider [role result attempts fail?]
  llm/ILLMProviderInvoke
  (invoke [_ _]
    (swap! attempts update role (fnil inc 0))
    (when (and (= :judge role) @fail?) (throw (AssertionError. "simulated process death")))
    {:content (json/generate-string result)})
  (generate [this _ opts] (llm/invoke this opts)))

(defn- retired-owner []
  (assoc (requests/new-owner) :owner_started_at "1970-01-01T00:00:00Z"))

(defn- with-store [path f]
  (let [store (sqlite/create-store {:path path})]
    (try (f store) (finally (sqlite/close-store! store)))))

(defn- parent! [store owner permissions root]
  (let [session (:id (sqlite/create-session! store "parent"))
        request (str "parent-" session)]
    (requests/admit! store owner session request "input")
    (let [attempt (requests/activate! store owner session request)]
      (sqlite/append-message! store session "user" "Review this" {:metadata {:request-id request}})
      {:session-id session :request-id request :request-attempt-id attempt
       :tool-step 0 :tool-call-id "workflow-call" :permissions permissions
       :permission-profile :chat :workspace-root root})))

(defn- request-path [{:keys [session-id request-id]}]
  (str "/v1/sessions/" session-id "/requests/" request-id "/workflows"))

(defn- workflow-path [context id]
  (str (request-path context) "/" id "/resume"))

(defn- api-request [system verb path]
  (let [response ((api/create-handler system) {:request-method verb :uri path :headers {}})]
    {:status (:status response) :data (json/parse-string (:body response) true)}))

(defn- opened-system [store config registry]
  {:store store :tool-registry registry :config config
   :chat-service (chat-service/create-service)})

(defn- review-service [store cfg attempts fail?]
  (let [reviews {:filter {:kind "yes-no" :domain "policy" :risk "low"
                          :question "Allow?" :expected_response "permit"}
                 :melchior {:response "yes"}
                 :balthasar {:response "no" :comment "No matching policy."}
                 :casper {:response "yes"}
                 :judge {:decision "no" :reason "BALTHASAR found no matching policy."}}]
    (magi/create-service cfg
                         {:store store
                          :providers (into {} (map (fn [[role result]]
                                                    [role (->ReviewProvider role result attempts fail?)]))
                                           reviews)})))

(deftest magi-resumes-only-the-uncommitted-judge-through-the-api
  (let [path (harness/temp-db-path)
        old (retired-owner)
        permissions #{:magi-evaluate}
        cfg (-> config/default-config
                (assoc-in [:tools :permissions :chat] permissions)
                (assoc :magi {:execution :sequential :timeout-ms 1000}))
        attempts (atom {})
        fail? (atom true)]
    (try
      (let [context (with-store path (fn [store]
                      (let [ctx (parent! store old permissions nil)
                            service (review-service store cfg attempts fail?)
                            registry (tools/register-tool (tools/create-registry)
                                                          (magi-tool/create-magi-tool service))]
                        (with-redefs [requests/new-owner (constantly old)]
                          (is (thrown? AssertionError
                                       (tools/execute-tool registry :magi {:question "Allow?"} ctx))))
                        ctx)))]
        (with-store path (fn [store]
          (requests/reconcile! store)
          (let [{:keys [session-id request-id]} context
                service (review-service store cfg attempts fail?)
                registry (tools/register-tool (tools/create-registry) (magi-tool/create-magi-tool service))
                system (assoc (opened-system store cfg registry) :magi-service service)
                listed (api-request system :get (request-path context))
                [{:keys [id status]}] (get-in listed [:data :data])
                route (workflow-path context id)
                original (sqlite/leaf-entry store session-id)
                other (:id (sqlite/create-session! store "unrelated"))]
            (is (= 200 (:status listed)))
            (is (= "interrupted" status))
            (is (= 404 (:status (api-request system :post (workflow-path (assoc context :session-id other) id)))))
            (is (= :unknown (:phase (requests/get-request store request-id))))
            (reset! fail? false)
            (testing "Branch and current authority are checked before any new provider call"
              (sqlite/append-message! store session-id "user" "Different branch" {})
              (is (= 409 (:status (api-request system :post route))))
              (sqlite/select-leaf! store session-id (:id original))
              (is (= 403 (:status (api-request (assoc-in system [:config :tools :permissions :chat] #{})
                                               :post route))))
              (is (every? #(= 1 %) (vals @attempts))))
            (let [response (api-request system :post route)]
              (is (= 200 (:status response)))
              (is (= "no" (get-in response [:data :data :result :decision])))
              (is (= "No matching policy." (get-in response [:data :data :result :agents :balthasar :comment])))
              (is (= response (api-request system :post route)))
              (is (= {:filter 1 :melchior 1 :balthasar 1 :casper 1 :judge 2} @attempts)))))))
      (finally (io/delete-file path true)))))

(deftest child-join-reuses-the-terminal-child-and-refuses-an-uncertain-effect
  (doseq [uncertain? [false true]]
    (let [path (harness/temp-db-path)
          old (retired-owner)
          permissions #{:agent-delegate :filesystem-read :filesystem-write}
          cfg (assoc-in config/default-config [:tools :permissions :chat] permissions)
          launches (atom 0)]
      (try
        (let [context (with-store path (fn [store]
                        (let [context (parent! store old permissions (System/getProperty "java.io.tmpdir"))
                              system (assoc-in (opened-system store cfg (tools/create-registry))
                                               [:chat-service :request-owner] old)
                              run-child (fn [{:keys [session-id request-id] :as opts}]
                                          (swap! launches inc)
                                          (if uncertain?
                                            (do
                                              (effects/start! store {:session-id session-id :request-id request-id
                                                                     :tool-step 0 :tool-call-id "possible-write"
                                                                     :request-attempt-id (get-in opts [:context :request-attempt-id])}
                                                              {:name :write :operation :act}
                                                              {:path "possible.txt" :content "changed"})
                                              (throw (AssertionError. "simulated process death during child effect")))
                                            {:request-id request-id :content "Reviewed one file."
                                             :stop-reason :completed :usage {:tokens 17}}))
                              registry (tools/register-tool
                                        (:tool-registry system)
                                        (delegation/create-tool system run-child {:parent-bundle :coding}))]
                          (with-redefs [requests/new-owner (constantly old)
                                        workflows/settle! (fn [& _] (throw (AssertionError. "simulated process death before join")))]
                            (is (thrown? AssertionError
                                         (tools/execute-tool registry :subagent {:task "Review file" :bundle "coding"}
                                                             context))))
                          context)))]
          (with-store path (fn [store]
            (requests/reconcile! store)
            (let [system (opened-system store cfg (tools/create-registry))
                  [{:keys [id child-session-id]}] (get-in (api-request system :get (request-path context)) [:data :data])
                  child (sqlite/get-session store child-session-id)
                  child-request (get-in child [:metadata :child-request-id])
                  route (workflow-path context id)
                  response (api-request system :post route)
                  result (get-in response [:data :data :result])]
              (is (= 200 (:status response)))
              (is (= 1 @launches))
              (is (= child-session-id (:child-session-id result)))
              (is (= 2 (count (sqlite/list-sessions store))))
              (is (= response (api-request system :post route)))
              (if uncertain?
                (do
                  (is (= "unknown" (:stop-reason result)))
                  (is (= "unknown" (:phase (first (effects/list-for-request store child-session-id child-request))))))
                (do
                  (is (= {:tokens 17} (:usage result)))
                  (is (= (str "Subagent session " child-session-id "\nReviewed one file.")
                         (:result-text result)))))))))
        (finally (io/delete-file path true))))))

(deftest recovery-claims-fence-stale-workers-and-session-admission
  (let [path (harness/temp-db-path)
        old (retired-owner)]
    (try
      (with-store path (fn [store]
        (let [{:keys [session-id] :as context} (parent! store old #{:magi-evaluate} nil)
              {:keys [id]} (workflows/begin! store :magi context {:question "Review"} {})
              other (:id (workflows/begin! store :magi (assoc context :tool-call-id "other")
                                           {:question "Review too"} {}))
              before (with-redefs [requests/new-owner (constantly old)]
                       (workflows/claim! store id :result false))]
          (requests/reconcile! store)
          (let [owner (requests/new-owner)
                reopened (workflows/claim! store id :result true)]
            (is (not= (:claim-token before) (:claim-token reopened)))
            (is (requests/session-pending? store session-id))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"already running"
                                  (workflows/claim! store id :result true)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Another request owns"
                                  (workflows/claim! store other :result true)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"recovery owns this session"
                                  (requests/admit! store owner session-id "new-request" "input")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no longer owns"
                                  (workflows/settle! store id :result (:claim-token before) :completed {:stale true})))
            (is (= {:decision :yes}
                   (workflows/settle! store id :result (:claim-token reopened) :completed {:decision :yes})))
            (is (not (requests/session-pending? store session-id)))
            (is (:new? (requests/admit! store owner session-id "new-request" "input")))))))
      (finally (io/delete-file path true)))))

(deftest managed-parent-publishes-the-durable-child-result
  (let [path (harness/temp-db-path)
        root (System/getProperty "java.io.tmpdir")
        permissions #{:agent-delegate :filesystem-read}
        cfg (assoc-in config/default-config [:tools :permissions :chat] permissions)
        requests (atom [])
        provider (chat-test/->PlannerProvider
                  (atom [(chat-test/tool-call-response "subagent" {:task "Read the source."})
                         "Found the source." "Child reported its finding."])
                  requests)]
    (try
      (with-store
        path
        (fn [store]
          (let [system (assoc (opened-system store cfg (tools/create-registry)) :llm-provider provider)
                session (:id (sqlite/create-session! store "parent"))
                context {:session-id session :request-id "parent"}
                opts (merge context
                            {:messages [{:role "user" :content "Delegate review."}]
                             :tool-bundle :read-only :chat-profile {:subagents? true}
                             :context {:workspace-root root} :skip-title? true :skip-memory? true})]
            (try
              (is (= "Child reported its finding." (:content (chat/run! system opts))))
              (let [[{:keys [id child-session-id status]}] (workflows/list-for-request store session "parent")
                    response (api-request system :post (workflow-path context id))]
                (is (= :completed status))
                (is (string? child-session-id))
                (is (= 200 (:status response)))
                (is (= (str "Subagent session " child-session-id "\nFound the source.")
                       (get-in response [:data :data :result :result-text])))
                (is (= 3 (count @requests))))
              (finally (chat-service/stop! (:chat-service system)))))))
      (finally (io/delete-file path true)))))
