(ns agent.persistence.sqlite.effects
  "The effect intent and outcome live independently of the model transcript."
  (:require [agent.persistence.sqlite.common :as db]
            [agent.security :as security]))

(defn- identity-args [{:keys [session-id request-id tool-step tool-call-id]}]
  [session-id request-id tool-step tool-call-id])

(defn start! [store execution description input]
  (let [identity (identity-args execution)
        tool-name (name (:name description))
        can-read? (= :read (:operation description))
        inserted (db/with-connection
                   store
                   #(db/execute! %
                                 (into ["INSERT INTO tool_effects
                                         (session_id, request_id, step, call_id, attempt_id, tool_name, input_hash, replay, phase, started_at)
                                         VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'intent', ?)
                                         ON CONFLICT(session_id, request_id, step, call_id) DO NOTHING"]
                                       (concat identity [(:request-attempt-id execution) tool-name
                                                         (security/sha256-hex (security/canonical-json input))
                                                         (if can-read? "read" "unsafe")
                                                         (db/now-str)]))))]
    (when-not (pos? inserted)
      (throw (ex-info "Tool call already has a recorded intent. Inspect the saved outcome before retrying."
                      {:type :effect-already-recorded :request-id (:request-id execution)
                       :tool-call-id (:tool-call-id execution)})))
    true))

(defn settle! [store execution description receipt]
  (let [error-type (some-> (:error-type receipt) name)
        phase (cond
                (= :ok (:status receipt)) "succeeded"
                (and (= :act (:operation description))
                     (contains? #{nil "timeout" "chat-cancelled" "mcp-http-error" "transport"} error-type))
                "unknown"
                :else "failed")
        changed (db/with-connection
                  store
                  #(db/execute! %
                                (into ["UPDATE tool_effects SET phase=?, output_ref=?, error_type=?, settled_at=?
                                        WHERE session_id=? AND request_id=? AND step=? AND call_id=? AND phase='intent'"
                                       phase (:output-ref receipt) error-type (db/now-str)]
                                      (identity-args execution))))]
    (when-not (pos? changed)
      (throw (ex-info "Tool effect intent no longer owns the outcome"
                      {:type :chat-persistence-failed :operation :settle-tool-effect})))
    receipt))

(defn list-for-request [store session-id request-id]
  (db/with-connection store
    #(db/select-many % ["SELECT * FROM tool_effects WHERE session_id=? AND request_id=? ORDER BY step, call_id"
                        session-id request-id] identity)))
