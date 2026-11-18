(ns agent.persistence.sqlite.workflows
  "Scoped tool workflows and the claim fence for each durable phase."
  (:require
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.sessions.entries :as entries]
   [agent.persistence.sqlite.sessions.queries :as queries]
   [clojure.edn :as edn]))

(defn- decode [value]
  (when value (edn/read-string value)))

(defn- workflow-row [row]
  (when row
    {:id (:id row) :kind (keyword (:kind row)) :session-id (:session_id row)
     :request-id (:request_id row) :leaf-entry-id (:leaf_entry_id row)
     :step (:step row) :call-id (:call_id row) :input (decode (:input_edn row))
     :scope (decode (:scope_edn row)) :child-session-id (:child_session_id row)
     :created-at (:created_at row)}))

(defn- select-workflow [conn id]
  (db/select-one conn ["SELECT * FROM chat_workflows WHERE id=?" id] workflow-row))

(defn get-workflow [store session-id request-id id]
  (db/with-connection
   store #(db/select-one % ["SELECT * FROM chat_workflows WHERE session_id=? AND request_id=? AND id=?"
                            session-id request-id id] workflow-row)))

(defn begin!
  [store kind {:keys [session-id request-id request-attempt-id tool-step tool-call-id]} input scope]
  (db/with-transaction
   store
   (fn [conn]
     (let [id (db/uuid-str)
           now (db/now-str)
           selected-leaf (entries/current-leaf-id conn session-id)]
       (when-not (db/select-one conn
                                ["SELECT 1 FROM chat_requests WHERE session_id=? AND request_id=?
                                  AND attempt_id=? AND phase='active'" session-id request-id request-attempt-id]
                                identity)
         (throw (ex-info "Tool workflow requires an active owned request" {:type :claim-conflict})))
       (db/execute! conn
                    ["INSERT INTO chat_workflows
                      (id, kind, session_id, request_id, leaf_entry_id, step, call_id, input_edn, scope_edn, created_at)
                      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                      ON CONFLICT(session_id, request_id, step, call_id) DO NOTHING"
                     id (name kind) session-id request-id selected-leaf tool-step tool-call-id (pr-str input) (pr-str scope) now])
       (let [workflow (db/select-one conn
                                     ["SELECT * FROM chat_workflows
                                       WHERE session_id=? AND request_id=? AND step=? AND call_id=?"
                                      session-id request-id tool-step tool-call-id]
                                     workflow-row)]
         (when-not (and (= kind (:kind workflow)) (= input (:input workflow)) (= scope (:scope workflow))
                        (= selected-leaf (:leaf-entry-id workflow)))
           (throw (ex-info "Tool workflow identity is already bound to another call" {:type :claim-conflict})))
         workflow)))))

(defn ensure-child!
  [store workflow-id metadata]
  (db/with-transaction
   store
   (fn [conn]
     (let [{:keys [child-session-id]} (select-workflow conn workflow-id)]
       (or child-session-id
           (let [id (db/uuid-str)]
             (db/execute! conn (queries/create-session-sqlvec
                                {:id id :title "Subagent" :kind "chat"
                                 :metadata_json (db/json-string metadata) :created_at (db/now-str)}))
             (when-not (pos? (db/execute! conn
                                          ["UPDATE chat_workflows SET child_session_id=?
                                            WHERE id=? AND kind='subagent' AND child_session_id IS NULL"
                                           id workflow-id]))
               (throw (ex-info "Child session could not be bound to its workflow" {:type :claim-conflict})))
             id))))))

(defn- phase-row [row]
  (when row
    {:phase (keyword (:phase row)) :status (keyword (:status row))
     :claim-token (:claim_token row) :result (decode (:result_edn row))}))

(defn- select-phase [conn id phase]
  (db/select-one conn
                 ["SELECT * FROM chat_workflow_phases WHERE workflow_id=? AND phase=?" id (name phase)]
                 identity))

(defn- check-resume! [conn id]
  (let [{:keys [session-id request-id leaf-entry-id]} (select-workflow conn id)
        parent (db/select-value conn ["SELECT phase FROM chat_requests WHERE session_id=? AND request_id=?"
                                      session-id request-id])]
    (when-not (and (contains? #{"unknown" "failed"} parent)
                   (= leaf-entry-id (entries/current-leaf-id conn session-id)))
      (throw (ex-info "Workflow can only resume on its interrupted request's selected branch"
                      {:type :claim-conflict})))
    (when (or (db/select-value conn ["SELECT 1 FROM chat_requests WHERE session_id=?
                                      AND phase IN ('admitted','active') LIMIT 1" session-id])
              (requests/recovery-owns-session? conn session-id id))
      (throw (ex-info "Another request owns the workflow session" {:type :session-busy})))))

(defn claim!
  [store id phase recovery?]
  (db/with-transaction
   store
   (fn [conn]
     (let [{:keys [owner_id owner_pid owner_started_at]} (requests/new-owner)
           row (select-phase conn id phase)
           phase-name (name phase)
           now (db/now-str)]
       (when (and recovery? (or (nil? row) (= "running" (:status row))))
         (check-resume! conn id))
       (cond
         (nil? row)
         (do
           (db/execute! conn
                        ["INSERT INTO chat_workflow_phases
                          (workflow_id, phase, status, claim_token, owner_pid, owner_started_at, claimed_at)
                          VALUES (?, ?, 'running', ?, ?, ?, ?)"
                         id phase-name owner_id owner_pid owner_started_at now])
           {:status :claimed :claim-token owner_id})

         (not= "running" (:status row)) (phase-row row)

         (requests/process-owner-dead? row)
         (if (pos? (db/execute! conn
                                ["UPDATE chat_workflow_phases
                                  SET claim_token=?, owner_pid=?, owner_started_at=?, claimed_at=?
                                  WHERE workflow_id=? AND phase=? AND status='running' AND claim_token=?"
                                 owner_id owner_pid owner_started_at now id phase-name (:claim_token row)]))
           {:status :claimed :claim-token owner_id}
           (throw (ex-info "Workflow phase changed ownership" {:type :claim-conflict})))

         :else
         (throw (ex-info "Workflow phase is already running"
                         {:type :claim-conflict :workflow-id id :phase phase})))))))

(defn settle!
  [store id phase claim-token status result]
  (db/with-connection
   store
   (fn [conn]
     (when-not (pos? (db/execute! conn
                                  ["UPDATE chat_workflow_phases SET status=?, result_edn=?, settled_at=?
                                    WHERE workflow_id=? AND phase=? AND status='running' AND claim_token=?"
                                   (name status) (pr-str result) (db/now-str) id (name phase) claim-token]))
       (throw (ex-info "Workflow phase no longer owns its outcome" {:type :claim-conflict})))
     result)))

(defn release!
  [store id phase claim-token]
  (db/with-connection
   store #(db/execute! %
                       ["DELETE FROM chat_workflow_phases
                         WHERE workflow_id=? AND phase=? AND status='running' AND claim_token=?"
                        id (name phase) claim-token])))

(defn result-state [store id]
  (db/with-connection store #(phase-row (select-phase % id :result))))

(defn list-for-request [store session-id request-id]
  (db/with-connection
   store
   #(db/select-many %
                    ["SELECT w.id, w.kind, w.step, w.call_id, w.child_session_id,
                             coalesce(p.status, 'pending') AS status, p.owner_pid, p.owner_started_at
                      FROM chat_workflows w
                      LEFT JOIN chat_workflow_phases p ON p.workflow_id=w.id AND p.phase='result'
                      WHERE w.session_id=? AND w.request_id=? ORDER BY w.step,w.call_id"
                     session-id request-id]
                    (fn [row]
                      {:id (:id row) :kind (keyword (:kind row)) :step (:step row)
                       :call-id (:call_id row) :child-session-id (:child_session_id row)
                       :status (if (and (= "running" (:status row)) (requests/process-owner-dead? row))
                                 :interrupted
                                 (keyword (:status row)))}))))
