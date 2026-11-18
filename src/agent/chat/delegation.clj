(ns agent.chat.delegation
  "Foreground delegation with a separate, workspace-bound transcript."
  (:require
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.workflows :as workflows]
   [agent.runtime.cancel :as cancel]
   [agent.runtime.workflow :as workflow]
   [agent.security :as security]
   [agent.tools.bundles :as bundles]
   [agent.tools.core :as tools]
   [clojure.set :as set]
   [clojure.string :as str]))

(defn- terminal-child [{:keys [phase result error]}]
  (case phase
    :completed result
    :cancelled (or result {:stop-reason :cancelled :cancelled? true :content "Child was cancelled."})
    :failed (or result {:stop-reason :error :error? true :content error})
    (:unknown :interrupted)
    {:stop-reason phase :error? true :content error}
    (throw (ex-info "Child request is already running" {:type :claim-conflict :phase phase}))))

(defn- run-owned-child! [system run-child! opts]
  (let [owner (get-in system [:chat-service :request-owner])
        store (:store system)
        {:keys [session-id request-id]} opts]
    (if (and owner (requests/durable-store? store))
      (let [fingerprint (requests/input-hash opts)
            previous (requests/admit! store owner session-id request-id fingerprint)
            request (if (= :interrupted (:phase previous))
                      (requests/resume-unstarted! store owner session-id request-id fingerprint (constantly nil))
                      previous)]
        (if-not (:new? request)
          (terminal-child request)
          (let [attempt (requests/activate! store owner session-id request-id)
                outcome (try
                          {:result (run-child! (assoc-in opts [:context :request-attempt-id] attempt))}
                          (catch Exception e
                            (if (= :chat-cancelled (:type (ex-data e)))
                              {:result {:stop-reason :cancelled :cancelled? true :content "Child was cancelled."}}
                              {:error e})))]
            (when-not (pos? (requests/settle! store owner request-id outcome))
              (throw (ex-info "Child request lost its settlement claim" {:type :chat-persistence-failed})))
            (terminal-child (requests/get-request store request-id)))))
      (run-child! opts))))

(defn- child-result!
  [system run-child! {:keys [task bundle]} context child-tools child-permissions max-steps evaluation]
  (let [{:keys [session-id request-id tool-step tool-call-id workspace-root cancellation-token]} context
        child-request-id (str "subagent/" (security/sha256-hex
                                          (pr-str [session-id request-id tool-step tool-call-id])))
        metadata {:session-role :subagent :parent-session-id session-id :parent-request-id request-id
                  :child-request-id child-request-id :bundle bundle}
        store (:store system)
        child-id (if evaluation
                   (workflows/ensure-child! store (get-in evaluation [:row :id]) metadata)
                   (:id (sqlite/create-session! store "Subagent" {:metadata metadata})))
        response (run-owned-child! system run-child! {:session-id child-id
                                                       :request-id child-request-id
                                                       :messages [{:role "user" :content task}]
                                                       :tool-bundle (keyword bundle)
                                                       :chat-profile {:subagents? false}
                                                       :allowed-tools (conj child-tools :tool_result_read)
                                                       :context {:workspace-root workspace-root :delegated? true
                                                                 :permissions child-permissions}
                                                       :cancellation-token cancellation-token
                                                       :skip-memory? true
                                                       :skip-title? true
                                                       :max-steps max-steps})]
    (cond-> {:child-session-id child-id
             :child-request-id child-request-id
             :stop-reason (:stop-reason response)
             :usage (:usage response)
             :result-text (str "Subagent session " child-id "\n" (:content response))}
      (:error? response) (assoc :error (or (:content response) "Child request failed.")
                                :error-type (case (:stop-reason response)
                                              (:unknown :interrupted) :child-outcome-unknown
                                              :child-request-failed))
      (:cancelled? response) (assoc :error "Child was cancelled." :error-type :chat-cancelled))))

(defn create-tool [system run-child! {:keys [parent-bundle permitted-tools max-steps]}]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :subagent
     "Delegate a self-contained workspace task and wait for its report. Use read-only for evidence or review, coding for an authorized implementation."
     :category :system
     :input-schema [:map {:closed true}
                    [:task [:string {:min 1 :max 16000}]]
                    [:bundle {:optional true} [:enum "read-only" "coding"]]]
     :operation :act
     :approval-sensitive? false
     :required-permissions #{:agent-delegate}
     :source :builtin)
    :execute-fn
    (fn [{:keys [task bundle] :or {bundle "read-only"}}
         {:keys [session-id permissions workspace-root cancellation-token] :as context}]
      (cancel/throw-if-cancelled! cancellation-token)
      (when-not (and session-id workspace-root (not (str/blank? task)))
        (throw (tools/validation-error "Delegation requires a session, workspace and nonblank task" {})))
      (when (and (= "coding" bundle) (not= :coding (keyword parent-bundle)))
        (throw (tools/tool-error :tool-blocked "Coding delegation requires a Coding parent" {})))
      (let [mcp-tools (bundles/mcp-tool-names (tools/list-tools (:tool-registry system)) bundle)
            requested (into (bundles/tool-names bundle) mcp-tools)
            child-tools (if permitted-tools (set/intersection requested permitted-tools) requested)
            child-permissions (set/intersection (set permissions)
                                                (cond-> (if (= "coding" bundle)
                                                          #{:filesystem-read :filesystem-write :shell-exec}
                                                          #{:filesystem-read})
                                                  (some child-tools mcp-tools) (conj :mcp-call)))]
        (when (or (empty? child-tools) (empty? child-permissions))
          (throw (tools/tool-error :tool-blocked "No delegated workspace capability" {})))
        (let [input {:task task :bundle bundle}
              steps (min 64 (max 1 (long (or max-steps 12))))
              evaluation (workflow/for-tool! (:store system) :subagent input context
                                             {:parent-bundle parent-bundle :permitted-tools permitted-tools
                                              :max-steps steps})]
          (workflow/run-phase! evaluation :result
                               #(child-result! system run-child! input context
                                               child-tools child-permissions steps evaluation)))))}))
