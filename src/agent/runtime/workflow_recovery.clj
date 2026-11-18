(ns agent.runtime.workflow-recovery
  "Resume a recorded workflow using its original scope and current authority."
  (:require
   [agent.chat.delegation :as delegation]
   [agent.chat.service :as chat-service]
   [agent.chat.turn :as turn]
   [agent.config :as config]
   [agent.magi.core :as magi]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.workflows :as workflows]
   [agent.runtime.workflow :as workflow]
   [agent.tools.core :as tools]
   [clojure.set :as set]))

(defn- configured-profile [system permission-profile]
  (let [tools-config (get-in system [:config :tools])
        profile (get-in tools-config [:profiles permission-profile])]
    (assoc profile :permissions (set (map keyword (or (:permissions profile)
                                                       (get-in tools-config [:permissions permission-profile])))))))

(defn- bounded-context [system parent {:keys [kind scope session-id request-id step call-id] :as row}]
  (let [permission-profile (or (:permission-profile scope) :chat)
        profile (configured-profile system permission-profile)
        permissions (set/intersection (set (:permissions scope)) (:permissions profile))
        required (case kind
                   :magi #{:magi-evaluate}
                   :subagent #{:agent-delegate :filesystem-read})
        current-tools (some->> (:allowed-tools profile) (map keyword) set)]
    (when-not (set/subset? required permissions)
      (throw (tools/permission-error required permissions)))
    (when (and current-tools (not (or (contains? current-tools :*) (contains? current-tools kind))))
      (throw (tools/tool-error :tool-blocked "Tool is outside the current profile" {:tool-name kind})))
    (when-not (= (:workspace-path scope) (workflow/workspace-path scope))
      (throw (tools/tool-error :path-not-allowed "Recorded workspace now resolves to a different location" {})))
    (merge (select-keys scope [:user :allowed-tools :working-dir :tool-scopes :scopes :delegated?])
           {:session-id session-id :request-id request-id
            :request-attempt-id (:attempt-id parent) :tool-step step :tool-call-id call-id
            :workspace-root (:workspace-root scope)
            :permission-profile permission-profile :permissions permissions
            ::workflow/recovery row})))

(defn- recovery-registry [system {:keys [kind scope] :as row} completed?]
  (let [registry (:tool-registry system)]
    (case kind
      :magi
      (do
        (when (and (not completed?)
                   (not= (:revision scope) (magi/revision (:magi-service system))))
          (throw (ex-info "MAGI configuration changed since the workflow started" {:type :claim-conflict})))
        registry)

      :subagent
      (do
        (when (and (not completed?) (false? (:subagents? (config/chat-profile (:config system)))))
          (throw (tools/tool-error :tool-blocked "Foreground delegation is disabled by the current chat profile" {})))
        (tools/register-tool registry
                             (delegation/create-tool system #(turn/run-turn! system %)
                                                     (select-keys (:scope row) [:parent-bundle :max-steps :permitted-tools])))))))

(defn resume!
  [system parent row]
  (let [store (:store system)
        {:keys [id kind input session-id request-id]} row]
    (when-not (and (= session-id (:session-id parent)) (= request-id (:request-id parent)))
      (throw (ex-info "Workflow does not belong to this request" {:type :not-found})))
    (let [status (:status (workflows/result-state store id))
          completed? (= :completed status)
          context (bounded-context system parent row)
          registry (recovery-registry system row completed?)]
      (if (= :cancelled status)
        {:id id :kind kind :status :cancelled}
        (let [context (if completed?
                        context
                        (do
                          (requests/reconcile! store)
                          (assoc context ::workflow/with-recovery-claim
                                 #(chat-service/with-session-mutation! system session-id %))))]
          {:id id :kind kind :status :completed
           :result (tools/execute-tool registry kind input context)})))))
