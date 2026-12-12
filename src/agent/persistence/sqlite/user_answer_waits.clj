(ns agent.persistence.sqlite.user-answer-waits
  "User-answer checkpoints and their one durable continuation."
  (:require
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.sessions.entries :as entries])
  (:import (java.time Instant)))

(defn- fail! [type message wait-id]
  (throw (ex-info message {:type type :wait-id wait-id})))

(defn- expired? [expires-at]
  (not (.isAfter (Instant/parse expires-at) (Instant/now))))

(defn- row->wait [{:keys [id session_id request_id step call_id leaf_entry_id scope_json question choices_json created_at
                           expires_at phase answer_hash continuation_request_id decided_at]}]
  {:id id :session-id session_id :request-id request_id :step step :tool-call-id call_id
   :leaf-entry-id leaf_entry_id
   :scope (db/parse-json-string scope_json) :question question :choices (vec (db/parse-json-string choices_json))
   :created-at created_at :expires-at expires_at :decided-at decided_at
   :phase (if (and (= "waiting" phase) (expired? expires_at)) :expired (keyword phase))
   :answer-hash answer_hash :continuation-request-id continuation_request_id})

(defn- read-wait [conn id]
  (db/select-one conn ["SELECT * FROM user_answer_waits WHERE id=?" id] row->wait))

(defn get-wait [store id]
  (db/with-connection store #(read-wait % id)))

(defn for-request [store session-id request-id]
  (db/with-connection store
    #(db/select-one % ["SELECT * FROM user_answer_waits WHERE session_id=? AND request_id=?"
                       session-id request-id] row->wait)))

(defn scope-matches? [wait scope]
  (= scope (get-in wait [:scope :channel])))

(defn selected-wait [store session-id scope]
  (when (and (:datasource store) scope)
    (db/with-connection
     store
     (fn [conn]
       (let [wait (db/select-one conn ["SELECT * FROM user_answer_waits WHERE session_id=? AND leaf_entry_id=?"
                                      session-id (entries/current-leaf-id conn session-id)] row->wait)]
         (when (scope-matches? wait scope) wait))))))

(defn require-scoped! [wait session-id scope wait-id]
  (when-not (and wait (= session-id (:session-id wait)) (scope-matches? wait scope))
    (fail! :user-answer-not-found "Question not found in this conversation" wait-id))
  wait)

(defn park! [store {:keys [id session-id request-id attempt-id step tool-call-id scope question choices expires-at]}]
  (db/with-transaction
   store
   (fn [conn]
     (when-not (db/select-value conn ["SELECT 1 FROM chat_requests
                                      WHERE request_id=? AND session_id=? AND attempt_id=? AND phase='active'"
                                     request-id session-id attempt-id])
       (fail! :user-answer-unavailable "Questions require a managed interactive request" id))
     (db/execute! conn ["INSERT INTO user_answer_waits
                          (id, session_id, request_id, step, call_id, scope_json, question, choices_json, created_at, expires_at)
                          VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                        id session-id request-id step tool-call-id (db/json-string scope) question (db/json-string choices)
                        (db/now-str) expires-at])
     (read-wait conn id))))

(defn checkpoint! [conn session-id request-id id leaf-id]
  (when-not (pos? (db/execute! conn ["UPDATE user_answer_waits SET leaf_entry_id=?
                                      WHERE id=? AND session_id=? AND request_id=? AND leaf_entry_id IS NULL"
                                     leaf-id id session-id request-id]))
    (fail! :chat-persistence-failed "Could not record the question checkpoint" id)))

(defn- require-checkpoint! [conn {:keys [id session-id request-id leaf-entry-id]}]
  (let [request-phase (db/select-value conn ["SELECT phase FROM chat_requests WHERE request_id=?" request-id])
        current-leaf (entries/current-leaf-id conn session-id)]
    (when (contains? #{"admitted" "active"} request-phase)
      (fail! :user-answer-pending "Question is still being prepared" id))
    (when-not (and (= "completed" request-phase) leaf-entry-id (= leaf-entry-id current-leaf))
      (fail! :user-answer-stale "The question checkpoint is no longer selected" id))
    (when (db/select-value conn ["SELECT 1 FROM tool_effects WHERE session_id=? AND request_id=?
                                 AND phase IN ('intent', 'unknown') LIMIT 1" session-id request-id])
      (fail! :user-answer-effect-unsettled "Inspect the original request's unsettled tool effects before continuing" id))))

(defn- require-session-idle! [conn {:keys [id session-id]} continuation-id]
  (when (db/select-value conn ["SELECT 1 FROM chat_requests WHERE session_id=? AND request_id<>?
                               AND phase IN ('admitted', 'active') LIMIT 1" session-id continuation-id])
    (fail! :session-busy "Conversation already has an active or queued request" id)))

(defn admit-answer! [conn session-id scope id answer-hash continuation-id]
  (let [{:keys [phase] :as wait} (require-scoped! (read-wait conn id) session-id scope id)]
    (case phase
      :expired (fail! :user-answer-expired "Question expired" id)
      :cancelled (fail! :user-answer-conflict "Question was cancelled" id)
      :answered (when-not (and (= answer-hash (:answer-hash wait))
                               (= continuation-id (:continuation-request-id wait)))
                  (fail! :user-answer-conflict "Question already has an answer" id))
      :waiting nil)
    (require-checkpoint! conn wait)
    (require-session-idle! conn wait continuation-id)
    (when (= :waiting phase)
      (db/execute! conn ["UPDATE user_answer_waits SET phase='answered', answer_hash=?, continuation_request_id=?,
                          decided_at=? WHERE id=? AND phase='waiting'"
                         answer-hash continuation-id (db/now-str) id]))))

(defn cancel! [store session-id scope id]
  (db/with-transaction
   store
   (fn [conn]
     (case (:phase (require-scoped! (read-wait conn id) session-id scope id))
       :waiting (db/execute! conn ["UPDATE user_answer_waits SET phase='cancelled', decided_at=?
                                   WHERE id=? AND phase='waiting'" (db/now-str) id])
       :answered (fail! :user-answer-conflict "Question already has an answer" id)
       nil)
     (read-wait conn id))))

(defn claim-delivery! [store id continuation?]
  (db/with-connection
   store
   #(pos? (db/execute! % (if continuation?
                          ["UPDATE user_answer_waits SET continuation_delivery_started_at=? WHERE id=?
                            AND phase='answered' AND continuation_delivery_started_at IS NULL" (db/now-str) id]
                          ["UPDATE user_answer_waits SET delivery_started_at=? WHERE id=?
                            AND phase='waiting' AND delivery_started_at IS NULL
                            AND julianday(expires_at)>julianday('now')" (db/now-str) id])))))

(defn release-delivery! [store id continuation?]
  (db/with-connection
   store
   #(db/execute! % (if continuation?
                     ["UPDATE user_answer_waits SET continuation_delivery_started_at=NULL WHERE id=? AND phase='answered'" id]
                     ["UPDATE user_answer_waits SET delivery_started_at=NULL WHERE id=? AND phase='waiting'" id]))))
