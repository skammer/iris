(ns agent.persistence.sqlite.requests
  "Durable admission and attempt ownership for managed chat turns."
  (:require [agent.persistence.sqlite.common :as common]
            [agent.persistence.sqlite.sessions.entries :as entries]
            [agent.persistence.sqlite.sessions.messages :as messages]
            [agent.persistence.sqlite.sessions.queries :as queries]
            [agent.security :as security]
            [agent.util :as util]
            [hugsql.core :as hugsql])
  (:import (java.lang ProcessHandle)))

(declare activate-request-sqlvec get-request-sqlvec get-terminal-message-sqlvec insert-request-sqlvec interrupted-queued-messages-sqlvec
         mark-effects-interrupted-sqlvec
         pending-owners-sqlvec project-terminal-tasks-sqlvec session-pending-sqlvec settle-request-sqlvec
         unsettled-requests-sqlvec)

(hugsql/def-sqlvec-fns "agent/persistence/sqlite/requests.sql")

(defn durable-store? [store]
  (some? (:datasource store)))

(defn- started-at [^ProcessHandle process]
  (some-> (.orElse (.startInstant (.info process)) nil) str))

(defn new-owner []
  (let [process (ProcessHandle/current)]
    {:owner_id (common/uuid-str) :owner_pid (.pid process) :owner_started_at (started-at process)}))

(defn execution-scope [opts]
  (cond-> (select-keys opts [:model :permission-profile :permissions :allowed-tools :allowed-actions
                             :tool-descriptions :chat-profile :context :tool-bundle :skip-memory?
                             :loop-turn? :max-steps])
    (:provider-config opts) (assoc :provider (select-keys (:provider-config opts)
                                                          [:base-url :default-model :model :provider :type]))))

(defn input-hash [opts]
  (security/sha256-hex
   (security/canonical-json
    (cond-> (merge (execution-scope opts) (select-keys opts [:messages :persist-user?]))
      (:steer? opts) (assoc :steer? true)
      (:user-message opts) (assoc :user-message-id (get-in opts [:user-message :id]))))))

(defn- parse-result [result-json]
  (when-let [result (common/parse-json-string result-json)]
    (cond-> result (string? (:stop-reason result)) (update :stop-reason keyword))))

(defn- row->request [row]
  (when row
    {:request-id (:request_id row) :session-id (:session_id row) :input-hash (:input_hash row)
     :phase (keyword (:phase row)) :owner-id (:owner_id row) :attempt-id (:attempt_id row)
     :branch-leaf-id (:branch_leaf_id row) :result (parse-result (:result_json row))
     :error (:error row) :created-at (:created_at row) :started-at (:started_at row)
     :settled-at (:settled_at row)}))

(defn- get-request* [conn request-id]
  (common/select-one conn (get-request-sqlvec {:request_id request-id}) row->request))

(defn get-request [store request-id]
  (common/with-connection store #(get-request* % request-id)))

(declare process-owner-dead?)

(defn ^:no-doc recovery-owns-session?
  ([conn session-id] (recovery-owns-session? conn session-id nil))
  ([conn session-id except-workflow]
   (boolean
    (some (complement process-owner-dead?)
          (common/select-many
           conn
           ["SELECT p.owner_pid,p.owner_started_at
             FROM chat_workflows w
             JOIN chat_workflow_phases p ON p.workflow_id=w.id AND p.phase='result'
             JOIN chat_requests r ON r.request_id=w.request_id
             WHERE w.session_id=? AND p.status='running' AND r.phase IN ('unknown','failed')
               AND (? IS NULL OR w.id<>?)"
            session-id except-workflow except-workflow] identity)))))

(defn session-pending? [store session-id]
  (and (durable-store? store)
       (common/with-connection store
         #(or (boolean (common/select-one % (session-pending-sqlvec {:session_id session-id}) identity))
              (recovery-owns-session? % session-id)))))

(defn verify-admission! [request session-id input-hash]
  (when-not (and (= session-id (:session-id request)) (= input-hash (:input-hash request)))
    (throw (ex-info "Request ID was already used for different input"
                    {:type :request-id-conflict :request-id (:request-id request)})))
  request)

(defn admit!
  ([store owner session-id request-id input-hash]
   (admit! store owner session-id request-id input-hash nil))
  ([store owner session-id request-id input-hash on-admit!]
   (common/with-transaction
    store
    (fn [conn]
      (let [created? (pos? (common/execute! conn (insert-request-sqlvec
                                                (assoc owner :session_id session-id :request_id request-id
                                                             :input_hash input-hash :now (common/now-str)))))
            request (verify-admission! (get-request* conn request-id) session-id input-hash)]
        (when (and created? (recovery-owns-session? conn session-id))
          (throw (ex-info "Workflow recovery owns this session" {:type :session-busy :session-id session-id})))
        (when (and created? on-admit!) (on-admit! conn))
        (assoc request :new? created?))))))

(defn resume-unstarted! [store owner session-id request-id fingerprint validate!]
  (common/with-transaction
   store
   (fn [conn]
     (let [{:keys [owner_id owner_pid owner_started_at]} owner
           resumed? (pos? (common/execute! conn ["UPDATE chat_requests SET phase='admitted', owner_id=?, owner_pid=?,
                                                  owner_started_at=?, result_json=NULL, error=NULL, settled_at=NULL
                                                  WHERE request_id=? AND session_id=? AND input_hash=?
                                                  AND phase='interrupted' AND attempt_id IS NULL"
                                                 owner_id owner_pid owner_started_at request-id session-id fingerprint]))
           request (verify-admission! (get-request* conn request-id) session-id fingerprint)]
       (when resumed?
         (when (recovery-owns-session? conn session-id)
           (throw (ex-info "Workflow recovery owns this session" {:type :session-busy :session-id session-id})))
         (validate! conn))
       (assoc request :new? resumed?)))))

(defn activate! [store owner session-id request-id]
  (common/with-transaction
   store
   (fn [conn]
     (let [attempt-id (common/uuid-str)
           leaf-id (entries/current-leaf-id conn session-id)]
       (when-not (pos? (common/execute! conn (activate-request-sqlvec
                                             {:request_id request-id :owner_id (:owner_id owner)
                                              :attempt_id attempt-id :branch_leaf_id leaf-id :now (common/now-str)})))
         (throw (ex-info "Chat request could not acquire session ownership"
                         {:type :session-busy :session-id session-id :request-id request-id})))
       attempt-id))))

(defn- settlement [{:keys [error result]}]
  (let [summary (select-keys result [:request-id :content :stop-reason :cancelled? :error? :usage
                                    :approvals :result-submitted? :stream? :guardrail? :approval? :user-answer-wait])]
    (cond
      error {:phase :failed :error (.getMessage ^Throwable error)}
      (:cancelled? result) {:phase :cancelled :result summary}
      (:error? result) {:phase :failed :result summary :error (:content result)}
      :else {:phase :completed :result summary})))

(defn- settle-request* [conn owner-id request-id {:keys [phase result error]}]
  (common/execute! conn (settle-request-sqlvec {:owner_id owner-id :request_id request-id :phase (name phase)
                                               :result_json (common/json-string result) :error error :now (common/now-str)})))

(defn settle! [store owner request-id outcome]
  (common/with-connection store #(settle-request* % (:owner_id owner) request-id (settlement outcome))))

(defn consume-steering! [store owner session-id active-id items]
  (common/with-transaction
   store
   (fn [conn]
     (let [parent (get-request* conn active-id)
           owner-id (:owner_id owner)]
       (when-not (and (= :active (:phase parent)) (= session-id (:session-id parent)) (= owner-id (:owner-id parent)))
         (throw (ex-info "Active request no longer owns this session"
                         {:type :session-busy :session-id session-id :request-id active-id})))
       (mapv
        (fn [{:keys [request-id queued-message]}]
          (let [child (get-request* conn request-id)
                metadata (-> (:metadata queued-message)
                             (dissoc :queued)
                             (assoc :activated-at (util/message-time) :steered-into active-id))
                result {:request-id request-id :content "Steering added to the active request."
                        :stop-reason :steered :steered-into active-id}]
            (when-not (and (= :admitted (:phase child)) (= session-id (:session-id child)) (= owner-id (:owner-id child)))
              (throw (ex-info "Steering request no longer owns this session"
                              {:type :session-busy :session-id session-id :request-id request-id})))
            (let [entry (messages/update-message-runtime-flags-on-connection!
                         conn (:id queued-message) {:metadata metadata :session-id session-id
                                                    :reparent-to-current-leaf? true :select-leaf? true})]
              (when-not (and entry (pos? (settle-request* conn owner-id request-id {:phase :completed :result result})))
                (throw (ex-info "Could not persist steering result"
                                {:type :chat-persistence-failed :session-id session-id :request-id request-id})))
              {:message (entries/entry->llm-message entry true)
               :result result})))
        items)))))

(defn process-owner-dead? [{:keys [owner_pid owner_started_at]}]
  (if owner_pid
    (let [process (.orElse (ProcessHandle/of (long owner_pid)) nil)]
      (or (nil? process)
          (not (.isAlive ^ProcessHandle process))
          (when-let [current-start (started-at process)]
            (and owner_started_at (not= owner_started_at current-start)))))
    true))

(defn- recovery-settlement [conn {:keys [phase request-id session-id]}]
  (if (= :admitted phase)
    {:phase :interrupted :error "Iris stopped before this request acquired the session."}
    (if-let [{:keys [content metadata_json]} (common/select-one
                                             conn (get-terminal-message-sqlvec {:session_id session-id :request_id request-id}) identity)]
      (let [reason (:request-terminal (common/parse-json-string metadata_json))
            result {:request-id request-id :content content :stop-reason reason}]
        (cond
          (= "cancelled" reason) {:phase :cancelled :result (assoc result :cancelled? true)}
          (contains? #{"error" "max-tokens" "context-overflow"} reason)
          {:phase :failed :result (assoc result :error? true) :error content}
          :else {:phase :completed :result result}))
      {:phase :unknown :error "Iris stopped during this request. Inspect transcript and tool receipts before retrying."})))

(defn- mark-interrupted-queued-messages! [conn request-id session-id]
  (doseq [{:keys [id metadata_json]} (common/select-many
                                     conn (interrupted-queued-messages-sqlvec {:request_id request-id :session_id session-id}) identity)]
    (let [metadata (-> (common/parse-json-string metadata_json) (dissoc :queued) (assoc :interrupted? true))
          params {:id id :metadata_json (common/json-string metadata) :excluded_from_context 1}]
      (common/execute! conn (queries/update-message-runtime-flags-sqlvec params))
      (common/execute! conn (queries/update-message-entry-runtime-flags-sqlvec params)))))

(defn reconcile! [store]
  (when (durable-store? store)
    (common/with-transaction
     store
     (fn [conn]
       (doseq [{:keys [owner_id]} (filter process-owner-dead? (common/select-many conn (pending-owners-sqlvec) identity))
               {:keys [request-id session-id attempt-id] :as request} (common/select-many conn (unsettled-requests-sqlvec {:owner_id owner_id}) row->request)]
         (mark-interrupted-queued-messages! conn request-id session-id)
         (common/execute! conn (mark-effects-interrupted-sqlvec {:request_id request-id :session_id session-id
                                                                :attempt_id attempt-id :now (common/now-str)}))
         (settle-request* conn owner_id request-id (recovery-settlement conn request)))
       (common/execute! conn (project-terminal-tasks-sqlvec))))))
