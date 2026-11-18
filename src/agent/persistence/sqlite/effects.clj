(ns agent.persistence.sqlite.effects
  "The effect intent and outcome live independently of the model transcript."
  (:require [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.requests :as requests]
            [agent.security :as security])
  (:import (java.time Instant)))

(defn- identity-args [{:keys [session-id request-id tool-step tool-call-id]}]
  [session-id request-id tool-step tool-call-id])

(defn- input-hash [input]
  (security/sha256-hex (security/canonical-json input)))

(defn- effect-input-hash [mcp-contract input]
  (if mcp-contract
    (security/sha256-hex (security/canonical-wire-json input))
    (input-hash input)))

(defn- effect-key [execution]
  (input-hash (identity-args execution)))

(defn- checkpoint! [store key claim-id handle]
  (let [value (db/json-string handle)]
    (when-not (and (some? handle) (<= (count value) 16384))
      (throw (ex-info "Invalid external operation handle" {:type :validation-failed})))
    (let [updated (db/with-connection
                   store
                   #(db/execute! % ["UPDATE tool_effect_recovery SET resume_json=?
                                      WHERE effect_key=? AND claim_id IS ? AND strategy='resume'
                                        AND EXISTS (SELECT 1 FROM tool_effects e
                                                    WHERE e.session_id=tool_effect_recovery.session_id
                                                      AND e.request_id=tool_effect_recovery.request_id
                                                      AND e.step=tool_effect_recovery.step
                                                      AND e.call_id=tool_effect_recovery.call_id
                                                      AND e.phase=?)"
                                     value key claim-id (if claim-id "unknown" "intent")]))]
      (when-not (pos? updated)
        (throw (ex-info "Effect no longer owns its external checkpoint"
                        {:type :claim-conflict :effect-key key}))))))

(defn start! [store execution description input]
  (let [identity (identity-args execution)
        tool-name (name (:name description))
        can-read? (= :read (:operation description))
        policy (:recovery-policy description)
        key (effect-key execution)
        mcp-contract (:mcp-contract description)
        scope (cond-> (select-keys execution [:permission-profile :permissions :allowed-tools :allowed-actions
                                              :delegated? :workspace-root :working-dir :tool-scopes :tool-bundle])
                mcp-contract (assoc :mcp-contract mcp-contract))
        raw-input (when policy (db/json-string input))
        policy (when (and policy (<= (count raw-input) (* 256 1024))) policy)]
    (db/with-transaction
     store
     (fn [conn]
       (when-not (pos?
                  (db/execute! conn
                               (into ["INSERT INTO tool_effects
                                       (session_id, request_id, step, call_id, attempt_id, tool_name, input_hash, replay, phase, started_at)
                                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'intent', ?)
                                       ON CONFLICT(session_id, request_id, step, call_id) DO NOTHING"]
                                     (concat identity [(:request-attempt-id execution) tool-name (effect-input-hash mcp-contract input)
                                                       (if can-read? "read" "unsafe") (db/now-str)]))))
         (throw (ex-info "Tool call already has a recorded intent. Inspect the saved outcome before retrying."
                         {:type :effect-already-recorded :request-id (:request-id execution)
                          :tool-call-id (:tool-call-id execution)})))
       (when policy
         (db/execute! conn
                      (into ["INSERT INTO tool_effect_recovery
                              (effect_key, session_id, request_id, step, call_id, strategy, contract, input_json, scope_json, expires_at)
                              VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"]
                            (concat [key] identity [(name (:strategy policy)) (:contract policy) raw-input (db/json-string scope)
                                                    (some->> (:window-seconds policy) long (.plusSeconds (Instant/now)) str)]))))))
    (cond-> {:effect-key (when policy key)}
      (= :resume (:strategy policy)) (assoc :checkpoint-tool-effect! #(checkpoint! store key nil %)))))

(defn- outcome-phase [description {:keys [status error-type error-data]}]
  (let [code (:status error-data)]
    (cond
      (= :ok status) "succeeded"
      (and (= :act (:operation description))
           (or (= :unknown (:effect-outcome error-data))
               (contains? #{nil :timeout :chat-cancelled :mcp-http-error :transport :http-transport} error-type)
               (and (= :http-error error-type) (number? code) (or (= 408 code) (>= code 500)))))
      "unknown"
      :else "failed")))

(defn settle! [store execution description receipt]
  (let [changed (db/with-connection
                  store
                  #(db/execute! %
                                (into ["UPDATE tool_effects SET phase=?, output_ref=?, error_type=?, settled_at=?
                                        WHERE session_id=? AND request_id=? AND step=? AND call_id=? AND phase='intent'"
                                       (outcome-phase description receipt) (:output-ref receipt)
                                       (some-> (:error-type receipt) name) (db/now-str)]
                                      (identity-args execution))))]
    (when-not (pos? changed)
      (throw (ex-info "Tool effect intent no longer owns the outcome"
                      {:type :chat-persistence-failed :operation :settle-tool-effect})))
    receipt))

(def ^:private recovery-columns
  " FROM tool_effects e LEFT JOIN tool_effect_recovery r
      ON r.session_id=e.session_id AND r.request_id=e.request_id AND r.step=e.step AND r.call_id=e.call_id")

(defn list-for-request [store session-id request-id]
  (db/with-connection store
    #(db/select-many % [(str "SELECT e.*, r.effect_key, r.strategy, r.attempts, r.expires_at" recovery-columns
                            " WHERE e.session_id=? AND e.request_id=? ORDER BY e.step, e.call_id")
                        session-id request-id] identity)))

(defn- recovery-row [conn session-id request-id key]
  (db/select-one conn [(str "SELECT e.*, r.*" recovery-columns " WHERE e.session_id=? AND e.request_id=? AND r.effect_key=?")
                       session-id request-id key] identity))

(defn get-recovery [store session-id request-id key]
  (db/with-connection store #(recovery-row % session-id request-id key)))

(def ^:private max-recovery-attempts 3)

(defn claim-recovery! [store {:keys [session_id request_id effect_key]} policy input]
  (db/with-transaction
   store
   (fn [conn]
     (let [{:keys [phase strategy contract input_hash scope_json resume_json claim_id attempts expires_at] :as row}
           (recovery-row conn session_id request_id effect_key)
           mcp-contract (some-> scope_json db/parse-json-string :mcp-contract)
           parent (db/select-one conn ["SELECT phase FROM chat_requests WHERE session_id=? AND request_id=?"
                                       session_id request_id] :phase)
           owner (requests/new-owner)
           claim (db/uuid-str)]
       (when-not (and (= "unknown" phase) (= contract (:contract policy)) (= strategy (some-> (:strategy policy) name))
                      (= mcp-contract (:mcp-contract policy))
                      (= input_hash (effect-input-hash mcp-contract input))
                      (contains? #{"unknown" "failed" "completed"} parent)
                      (or (nil? expires_at) (.isAfter (Instant/parse expires_at) (Instant/now)))
                      (or (not= "resume" strategy) (some? resume_json))
                      (< attempts max-recovery-attempts)
                      (or (nil? claim_id) (requests/process-owner-dead? row)))
         (throw (ex-info "Effect is not currently safe to recover"
                         {:type :claim-conflict :effect-key effect_key})))
       (when-not (pos? (db/execute! conn ["UPDATE tool_effect_recovery
                                         SET claim_id=?, owner_pid=?, owner_started_at=?, attempts=attempts+1
                                         WHERE effect_key=? AND claim_id IS ? AND attempts=?"
                                        claim (:owner_pid owner) (:owner_started_at owner)
                                        effect_key claim_id attempts]))
         (throw (ex-info "Another caller claimed the effect" {:type :claim-conflict :effect-key effect_key})))
       {:claim-id claim
        :execution (cond-> {:effect-key effect_key}
                     (= "resume" strategy)
                     (assoc :effect-resume (db/parse-json-string resume_json)
                            :checkpoint-tool-effect! #(checkpoint! store effect_key claim %)))}))))

(defn settle-recovery! [store {:keys [effect_key session_id request_id step call_id]} claim description receipt]
  (let [phase (outcome-phase description receipt)]
    (db/with-transaction
     store
     (fn [conn]
       (when-not (pos? (db/execute! conn ["UPDATE tool_effect_recovery SET claim_id=NULL, result_json=?
                                          WHERE effect_key=? AND claim_id=?"
                                         (db/json-string (select-keys receipt [:status :error-type :output-ref :result]))
                                         effect_key claim]))
         (throw (ex-info "Recovery claim lost ownership" {:type :claim-conflict :effect-key effect_key})))
       (when-not (pos? (db/execute! conn ["UPDATE tool_effects SET phase=?, output_ref=?, error_type=?, settled_at=?
                                          WHERE session_id=? AND request_id=? AND step=? AND call_id=? AND phase='unknown'"
                                         phase (:output-ref receipt) (some-> (:error-type receipt) name)
                                         (db/now-str) session_id request_id step call_id]))
         (throw (ex-info "Effect no longer owns its recovery outcome"
                         {:type :chat-persistence-failed :effect-key effect_key})))
       receipt))))
