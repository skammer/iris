(ns agent.persistence.sqlite.tools
  (:require
   [agent.persistence.sqlite.common :as common]
   [agent.persistence.sqlite.requests :as requests]
   [hugsql.core :as hugsql]))

(declare create-tool-approval-sqlvec
         get-tool-approval-sqlvec
         list-tool-approvals-sqlvec
         decide-tool-approval-sqlvec
         count-tool-approvals-sqlvec)

(hugsql/def-sqlvec-fns "agent/persistence/sqlite/tools.sql")

(def ^:private statuses #{"pending" "approved" "denied"})

(defn- valid-status! [status]
  (common/valid-enum! (common/normalize-name status) statuses
                      {:message "Invalid tool approval status"
                       :type :invalid-tool-approval
                       :field :status
                       :value status}))

(defn- row->approval [{:keys [id tool_name status input_json input_hash requested_permissions_json requested_by
                              reason actor decision_reason expires_at created_at decided_at wait_phase wait_session_id
                              wait_request_id wait_call_id wait_leaf_entry_id wait_output_ref
                              wait_owner_pid wait_owner_started_at]}]
  (cond-> {:id id
           :tool-name tool_name
           :status status
           :input (common/parse-json-string input_json)
           :input-hash input_hash
           :requested-permissions (set (map keyword (or (common/parse-json-string requested_permissions_json) [])))
           :requested-by requested_by
           :reason reason
           :actor actor
           :decision-reason decision_reason
           :expires-at expires_at
           :created-at created_at
           :decided-at decided_at}
    wait_phase (assoc :wait {:phase (if (and (= "claimed" wait_phase) wait_owner_pid
                                            (requests/process-owner-dead? {:owner_pid wait_owner_pid
                                                                           :owner_started_at wait_owner_started_at}))
                                     :unknown (keyword wait_phase))
                             :session-id wait_session_id :request-id wait_request_id
                             :tool-call-id wait_call_id :checkpointed? (boolean wait_leaf_entry_id)
                             :output-ref wait_output_ref})))

(defn create-tool-approval* [conn {:keys [tool-name input input-hash requested-permissions requested-by reason expires-at]}]
  (let [approval {:id (common/uuid-str)
                  :tool_name (common/normalize-name tool-name)
                  :input_json (common/json-string input)
                  :input_hash input-hash
                  :requested_permissions_json (common/json-string (mapv name requested-permissions))
                  :requested_by requested-by
                  :reason reason
                  :expires_at expires-at
                  :created_at (common/now-str)}]
    (common/execute! conn (create-tool-approval-sqlvec approval))
    (row->approval (assoc approval
                          :status "pending"
                          :actor nil
                          :decision_reason nil
                          :decided_at nil))))

(defn create-tool-approval! [store approval]
  (common/with-connection store #(create-tool-approval* % approval)))

(defn get-tool-approval* [conn approval-id]
  (common/select-one conn (get-tool-approval-sqlvec {:id approval-id}) row->approval))

(defn get-tool-approval [store approval-id]
  (common/with-connection store #(get-tool-approval* % approval-id)))

(defn list-tool-approvals
  ([store] (list-tool-approvals store {}))
  ([store {:keys [status limit] :or {limit 100}}]
   (common/with-connection
     store
     (fn [conn]
       (mapv row->approval
             (common/select-many conn
                                 (list-tool-approvals-sqlvec {:status (some-> status valid-status!)
                                                              :limit (common/bounded-limit limit)})
                                 identity))))))

(defn decide-tool-approval! [store approval-id status actor decision-reason]
  (let [status* (valid-status! status)
        decided-at (common/now-str)]
    (when (= "pending" status*)
      (throw (ex-info "Cannot decide approval back to pending"
                      {:type :invalid-tool-approval
                       :field :status
                       :value status})))
    (common/with-transaction
      store
      (fn [conn]
        (let [updated (common/execute! conn
                                       (decide-tool-approval-sqlvec {:id approval-id
                                                                     :status status*
                                                                     :actor actor
                                                                     :decision_reason decision-reason
                                                                     :decided_at decided-at}))]
          (when (zero? updated)
            (throw (ex-info "Approval request is not pending or does not exist"
                            {:type :approval-decision-conflict
                             :approval-id approval-id})))
          (when (= "denied" status*)
            (common/execute! conn ["UPDATE approval_waits SET phase='failed', error_type='approval-denied', settled_at=?
                                    WHERE approval_id=? AND phase='waiting'" decided-at approval-id]))))))
  (get-tool-approval store approval-id))

(defn consume-direct! [store id]
  (common/with-connection
    store
    (fn [conn]
      (= 1 (common/execute! conn
             ["UPDATE tool_approvals SET status='consumed'
               WHERE id=? AND status='approved'
               AND NOT EXISTS (SELECT 1 FROM approval_waits WHERE approval_id=?)" id id])))))

(defn count-tool-approvals [store]
  (common/count-rows store (count-tool-approvals-sqlvec)))
