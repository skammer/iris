(ns agent.runtime.effect-recovery
  "Explicit, scoped recovery for an interrupted effect with an adapter contract."
  (:require [agent.chat.service :as chat-service]
            [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.effects :as effects]
            [agent.persistence.sqlite.requests :as requests]
            [agent.tools.common.tool-results :as results]
            [agent.tools.core :as tools]
            [agent.tools.outcome :as outcome]
            [clojure.set :as set]))

(defn- verify-request! [system session-id request-id]
  (let [request (requests/get-request (:store system) request-id)]
    (when-not (= session-id (:session-id request))
      (throw (tools/tool-error :not-found "Request not found in this session")))
    request))

(defn list-effects [system session-id request-id]
  (verify-request! system session-id request-id)
  (mapv #(select-keys % [:step :call_id :tool_name :phase :error_type :output_ref
                        :effect_key :strategy :attempts :expires_at :started_at :settled_at])
        (effects/list-for-request (:store system) session-id request-id)))

(defn- permissions [system profile]
  (set (get-in system [:config :tools :permissions profile] #{})))

(defn- execution-context [system caller-permissions row]
  (let [scope (db/parse-json-string (:scope_json row))
        profile (keyword (or (:permission-profile scope) :chat))
        captured (set (map keyword (:permissions scope)))
        effective (set/intersection captured (permissions system profile) (set caller-permissions))]
    (merge (select-keys scope [:allowed-tools :allowed-actions :workspace-root
                               :working-dir :delegated? :tool-scopes :tool-bundle])
           {:session-id (:session_id row) :request-id (:request_id row)
            :tool-step (:step row) :tool-call-id (:call_id row)
            :permission-profile profile :permissions effective :user (:session_id row)
            :yolo? false})))

(defn- verify-action! [context tool-name input]
  (when-let [allowed (get (:allowed-actions context) tool-name)]
    (when-not (and (= :http tool-name)
                   (contains? (set (map keyword allowed)) (:method input)))
      (throw (tools/tool-error :tool-blocked "Tool action is outside the recorded authority")))))

(defn recover! [system session-id request-id key caller-permissions]
  (verify-request! system session-id request-id)
  (let [store (:store system)
        row (or (effects/get-recovery store session-id request-id key)
                (throw (tools/tool-error :not-found "This effect has no recovery contract")))
        tool-name (keyword (:tool_name row))
        registry (:tool-registry system)
        tool (or (tools/get-tool registry tool-name)
                 (throw (tools/tool-error :tool-not-found "Recorded tool is unavailable")))
        description (tools/describe tool)
        input (db/parse-json-string (:input_json row))
        normalized ((:validate-fn tool) input)
        context (execution-context system caller-permissions row)
        active-claim (volatile! nil)
        data-dir (get-in system [:config :iris :data-dir])
        storage-policy (results/storage-policy system)
        artifact-context (assoc context :tool-name tool-name)
        claim! (fn [actual validated]
                 (let [{:keys [claim-id execution]}
                       (chat-service/with-session-mutation!
                        system session-id
                        #(effects/claim-recovery! store row
                                                  (assoc (:recovery-policy actual) :mcp-contract (:mcp-contract actual))
                                                  validated))]
                   (vreset! active-claim claim-id)
                   execution))
        context (cond-> (assoc context :record-tool-intent! claim! :preflight-tool tool)
                  data-dir (assoc :save-tool-output! #(results/save! data-dir session-id storage-policy artifact-context %)))]
    (verify-action! context tool-name normalized)
    (let [{:keys [error receipt]}
          (try
            {:receipt (outcome/result-fields tool-name
                                             (tools/execute-tool (assoc registry :event-sink nil) tool-name input context))}
            (catch Exception e
              {:error e :receipt {:status :error :error-type (:type (ex-data e))
                                  :error-data (select-keys (ex-data e) [:status :effect-outcome])}}))
          receipt (if @active-claim
                    (effects/settle-recovery! store row @active-claim description
                                              (if data-dir
                                                (results/preserve! data-dir session-id storage-policy artifact-context receipt)
                                                receipt))
                    receipt)]
      (when error (throw error))
      (select-keys receipt [:status :result :output-ref :error-type]))))
