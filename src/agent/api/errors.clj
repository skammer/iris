(ns agent.api.errors
  "API error helpers — ex-info construction with HTTP status, error code, and details.")

(defn api-error
  ([status error-code message] (api-error status error-code message nil))
  ([status error-code message details]
   (ex-info message {:type ::api-error
                     :status status
                     :error error-code
                     :details details})))

(defn- error-details
  [error]
  (dissoc (ex-data error) :type))

(defn- permission-denied-details
  [error]
  {:required_permissions (mapv name (:required-permissions (ex-data error)))
   :actual_permissions (mapv name (:actual-permissions (ex-data error)))})

(defn- unknown-prompt-mode-details
  [error]
  (let [{:keys [mode available-modes]} (ex-data error)]
    {:mode mode
     :available_modes available-modes}))

(def ^:private domain-error-table
  "Domain ex-data :type → [status error-code details-fn?]. Default details-fn
   is ex-data minus :type."
  {:tool-not-found [404 "tool_not_found" (constantly nil)]
   :permission-denied [403 "permission_denied" permission-denied-details]
   :validation-failed [400 "validation_failed"]
   :revision-conflict [409 "revision_conflict"]
   :active-overlap [409 "active_overlap"]
   :claim-conflict [409 "claim_conflict"]
   :name-conflict [409 "name_conflict"]
   :run-not-active [409 "run_not_active"]
   :job-not-runnable [409 "job_not_runnable"]
   :path-not-allowed [403 "path_not_allowed"]
   :not-found [404 "not_found"]
   :not-directory [400 "not_directory"]
   :file-too-large [400 "file_too_large"]
   :timeout [408 "timeout"]
   :chat-overloaded [429 "chat_overloaded"]
   :chat-draining [503 "chat_draining"]
   :chat-service-stopped [503 "chat_service_stopped"]
   :reload-in-progress [409 "reload_in_progress"]
   :runtime-closed [503 "runtime_closed"]
   :session-busy [409 "session_busy"]
   :steering-scope-conflict [409 "steering_scope_conflict"]
   :request-id-conflict [409 "request_id_conflict"]
   :request-in-progress [409 "request_in_progress"]
   :request-unavailable [409 "request_unavailable"]
   :user-answer-not-found [404 "user_answer_not_found"]
   :user-answer-expired [410 "user_answer_expired"]
   :user-answer-conflict [409 "user_answer_conflict"]
   :user-answer-pending [409 "user_answer_pending"]
   :user-answer-stale [409 "user_answer_stale"]
   :user-answer-effect-unsettled [409 "user_answer_effect_unsettled"]
   :approval-not-found [404 "approval_not_found"]
   :approval-not-approved [409 "approval_not_approved"]
   :approval-decision-conflict [409 "approval_decision_conflict"]
   :approval-expired [403 "approval_expired"]
   :approval-forbidden [403 "approval_forbidden"]
   :approval-invalid [403 "approval_invalid"]
   :approval-required [403 "approval_required"]
   :tool-blocked [403 "tool_blocked"]
   :tool-catalog-changed [409 "tool_catalog_changed"]
   :mcp-catalog-stale [409 "mcp_catalog_stale"]
   :mcp-session-expired [409 "mcp_session_expired"]
   :mcp-client-closed [503 "mcp_client_closed"]
   :mcp-tools-unavailable [503 "mcp_tools_unavailable"]
   :mcp-timeout [504 "mcp_timeout"]
   :mcp-http-error [502 "mcp_http_error"]
   :mcp-json-rpc-error [502 "mcp_json_rpc_error"]
   :mcp-transport-error [502 "mcp_transport_error"]
   :mcp-invalid-response [502 "mcp_invalid_response"]
   :mcp-invalid-schema [502 "mcp_invalid_schema"]
   :mcp-response-too-large [502 "mcp_response_too_large"]
   :vault-read-only [403 "vault_read_only"]
   :invalid-memory-fact [400 "invalid_memory_fact"]
   :invalid-memory-fact-selector [400 "invalid_memory_fact_selector"]
   :invalid-memory-scope [400 "invalid_memory_scope"]
   :invalid-project-id [400 "invalid_project_id"]
   :unknown-provider [404 "unknown_provider"]
   :entry-not-found [404 "entry_not_found"]
   :unknown-prompt-mode [400 "unknown_mode" unknown-prompt-mode-details]})

(defn domain-error->api-error
  "Translate a domain ex-info into an api-error when its :type is known;
   otherwise return the error unchanged."
  [error]
  (if-let [[status error-code details-fn] (get domain-error-table (:type (ex-data error)))]
    (api-error status error-code (.getMessage ^Throwable error)
               ((or details-fn error-details) error))
    error))
