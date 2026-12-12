(ns agent.persistence.sqlite.approval-waits
  "Persisted approval gate identity, checkpoint, claim and settlement."
  (:require
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.sessions.entries :as entries]
   [agent.persistence.sqlite.tools :as approvals]))

(defn- row->wait [row]
  (when row
    (let [{:keys [approval_id session_id request_id step call_id effect_hash raw_input_json scope_json leaf_entry_id
                  phase owner_pid owner_started_at output_ref error_type claimed_at settled_at]} row]
      {:approval-id approval_id :session-id session_id :request-id request_id :step step :tool-call-id call_id
       :effect-hash effect_hash :raw-input (db/parse-json-string raw_input_json) :scope (db/parse-json-string scope_json)
       :card-message-id (:card_message_id row) :leaf-entry-id leaf_entry_id :phase (keyword phase) :owner-pid owner_pid :owner-started-at owner_started_at
       :output-ref output_ref :error-type (some-> error_type keyword) :claimed-at claimed_at :settled-at settled_at})))

(defn- read-wait [conn approval-id]
  (db/select-one conn ["SELECT * FROM approval_waits WHERE approval_id = ?" approval-id] row->wait))

(defn get-wait [store approval-id]
  (when (requests/durable-store? store)
    (db/with-connection store
      (fn [conn]
        (when-let [wait (read-wait conn approval-id)]
          (if (and (= :claimed (:phase wait))
                   (requests/process-owner-dead? {:owner_pid (:owner-pid wait)
                                                  :owner_started_at (:owner-started-at wait)}))
            (assoc wait :phase :unknown :error-type :process-interrupted)
            wait))))))

(defn park! [store {:keys [session-id request-id step tool-call-id effect-hash raw-input scope approval-id]}
             approval-request validate-approval!]
  (db/with-transaction
   store
   (fn [conn]
     (let [wait (db/select-one conn ["SELECT * FROM approval_waits
                                     WHERE session_id=? AND request_id=? AND step=? AND call_id=?"
                                    session-id request-id step tool-call-id] row->wait)]
       (if wait
         (do
           (when (not= effect-hash (:effect-hash wait))
             (throw (ex-info "The approval call was already parked with different arguments"
                             {:type :approval-invalid :approval-id (:approval-id wait)})))
           (let [existing (approvals/get-tool-approval* conn (:approval-id wait))]
             (validate-approval! existing true)
             {:approval existing :created? false}))
         (let [approval (if approval-id
                          (approvals/get-tool-approval* conn approval-id)
                          (approvals/create-tool-approval* conn approval-request))]
           (validate-approval! approval false)
           (db/execute! conn ["INSERT INTO approval_waits
                               (approval_id, session_id, request_id, step, call_id, effect_hash,
                                raw_input_json, scope_json, created_at)
                               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"
                              (:id approval) session-id request-id step tool-call-id effect-hash
                              (db/json-string raw-input) (db/json-string scope) (db/now-str)])
           {:approval approval :created? (nil? approval-id)}))))))

(defn- checkpoint-leaf [conn session-id request-id]
  (when-let [leaf (entries/current-leaf-id conn session-id)]
    (let [entry (db/select-one conn ["SELECT payload_json FROM session_entries WHERE id=? AND session_id=?"
                                     leaf session-id] identity)
          payload (db/parse-json-string (:payload_json entry))
          metadata (:metadata (or (:message payload) payload))]
      (when (and (= request-id (:request-id metadata))
                 (= "approval-required" (some-> (:request-terminal metadata) name)))
        leaf))))

(defn checkpoint! [store session-id request-id]
  (when (requests/durable-store? store)
    (db/with-transaction
     store
     (fn [conn]
       (when-let [leaf (checkpoint-leaf conn session-id request-id)]
         (db/execute! conn ["UPDATE approval_waits SET leaf_entry_id=?
                             WHERE session_id=? AND request_id=? AND phase='waiting' AND leaf_entry_id IS NULL"
                            leaf session-id request-id]))))))

(defn pending-for-request [store session-id request-id]
  (db/with-connection
   store
   (fn [conn]
     (mapv #(approvals/get-tool-approval* conn %)
           (db/select-many conn ["SELECT w.approval_id FROM approval_waits w
                                  JOIN tool_approvals a ON w.approval_id=a.id
                                  WHERE w.session_id=? AND w.request_id=? AND w.phase='waiting'
                                    AND a.status='pending'
                                    AND (a.expires_at IS NULL OR julianday(a.expires_at)>julianday('now'))
                                  ORDER BY w.rowid"
                                 session-id request-id] :approval_id)))))

(defn remember-card! [store approval-id message-id]
  (when (pos-int? message-id)
    (db/with-connection
     store
     #(db/execute! % ["UPDATE approval_waits SET card_message_id=? WHERE approval_id=? AND phase='waiting'"
                      message-id approval-id]))))

(defn reset-cards [store session-id]
  (db/with-connection
   store
   #(db/select-many % ["SELECT approval_id, card_message_id FROM approval_waits
                         WHERE session_id=? AND error_type='session-reset' AND card_message_id IS NOT NULL"
                        session-id] identity)))

(defn require-current! [conn {:keys [session-id scope]}]
  (when-let [key (:telegram-session-key scope)]
    (when-not (db/select-value conn ["SELECT 1 FROM channel_session_mappings
                                     WHERE source='telegram' AND external_chat_id=? AND session_id=?"
                                    (str key) session-id])
      (throw (ex-info "Telegram session changed" {:type :approval-forbidden})))))

(defn close! [store id reason]
  (db/with-connection
   store
   #(db/execute! % ["UPDATE approval_waits SET phase='failed', error_type=?, settled_at=?
                     WHERE approval_id=? AND phase='waiting'"
                    (name reason) (db/now-str) id])))

(defn expire-telegram! [store bot-id]
  (db/with-transaction
   store
   #(db/select-many % ["UPDATE approval_waits SET phase='failed', error_type='approval-expired', settled_at=?
                         WHERE phase='waiting' AND json_extract(scope_json,'$.telegram-handoff-route.bot-id')=?
                           AND approval_id IN (SELECT id FROM tool_approvals WHERE expires_at IS NOT NULL
                                               AND julianday(expires_at)<=julianday('now'))
                         RETURNING *" (db/now-str) bot-id] row->wait)))

(defn step-ready? [store {:keys [session-id request-id step]}]
  (db/with-connection
   store
   (fn [conn]
     (let [rows (db/select-many conn ["SELECT phase, error_type,
                                              result_json IS NOT NULL AND
                                                json_extract(result_json,'$.telegram-completion') IS NOT 1 AS executed,
                                              json_extract(result_json,'$.cancelled') AS cancelled
                                       FROM approval_waits WHERE session_id=? AND request_id=? AND step=?"
                                      session-id request-id step] identity)]
       (and (every? #(contains? #{"succeeded" "failed"} (:phase %)) rows)
            (not-any? #(or (= 1 (:cancelled %))
                           (contains? #{"session-reset" "chat-cancelled"} (:error_type %))) rows)
            (some #(pos? (:executed %)) rows))))))

(defn admit-continuation! [conn {:keys [approval-id]}]
  (let [{:keys [session-id leaf-entry-id] :as wait} (read-wait conn approval-id)]
    (require-current! conn wait)
    (when-not (and leaf-entry-id (= leaf-entry-id (entries/current-leaf-id conn session-id)))
      (throw (ex-info "The approval checkpoint changed" {:type :claim-conflict})))))

(defn claim! [store approval-id effect-hash validate-approval!]
  (db/with-transaction
   store
   (fn [conn]
     (let [{:keys [session-id request-id leaf-entry-id phase] :as wait} (read-wait conn approval-id)
           current-leaf (when wait (entries/current-leaf-id conn session-id))
           checkpoint (or leaf-entry-id (checkpoint-leaf conn session-id request-id))
           request-phase (when wait
                           (db/select-value conn ["SELECT phase FROM chat_requests WHERE session_id=? AND request_id=?"
                                                  session-id request-id]))]
       (when-not (and (= :waiting phase) (= effect-hash (:effect-hash wait)))
         (throw (ex-info "The approval effect has already been claimed or its arguments changed"
                         {:type :claim-conflict :approval-id approval-id :phase phase})))
       (when-not (and checkpoint (= checkpoint current-leaf))
         (throw (ex-info "The original approval checkpoint is no longer selected"
                         {:type :claim-conflict :approval-id approval-id :session-id session-id})))
       (when (contains? #{"cancelled" "failed" "interrupted" "unknown"} request-phase)
         (throw (ex-info "The original request did not settle as an approval wait"
                         {:type :claim-conflict :approval-id approval-id :request-phase request-phase})))
       (require-current! conn wait)
       (validate-approval! (approvals/get-tool-approval* conn approval-id))
       (let [owner (requests/new-owner)
             claimed (db/execute! conn ["UPDATE approval_waits
                                        SET phase='claimed', claim_token=?, owner_pid=?, owner_started_at=?,
                                            leaf_entry_id=?, claimed_at=?
                                        WHERE approval_id=? AND phase='waiting' AND effect_hash=?"
                                       (:owner_id owner) (:owner_pid owner) (:owner_started_at owner)
                                       checkpoint (db/now-str) approval-id effect-hash])]
         (when-not (pos? claimed)
           (throw (ex-info "The approval effect has already been claimed"
                           {:type :claim-conflict :approval-id approval-id})))
         (:owner_id owner))))))

(defn settle! [store approval-id token {:keys [phase output-ref error-type result]}]
  (db/with-connection
   store
   (fn [conn]
     (let [updated (db/execute! conn ["UPDATE approval_waits SET phase=?, settled_at=?, output_ref=?, error_type=?, result_json=?
                                       WHERE approval_id=? AND claim_token=? AND phase='claimed'"
                                      (name phase) (db/now-str) output-ref (some-> error-type name)
                                      (when result (db/json-string result)) approval-id token])]
       (when-not (pos? updated)
         (throw (ex-info "The approval effect has lost settlement ownership"
                         {:type :chat-persistence-failed :operation :settle-approval :approval-id approval-id})))))))
