(ns agent.tools.service
  "Production tool registry assembly. Applies configured policy, wires telemetry
   hooks, registers built-in tools and MCP tools, and exposes lookup/execution
   helpers used by the runtime."
  (:require
   [agent.logging :as logging]
   [agent.magi.core :as magi]
   [agent.mcp.registry :as mcp]
   [agent.runtime.trace :as runtime-trace]
   [agent.restart-handoff :as restart-handoff]
   [agent.telemetry :as telemetry]
   [agent.telemetry.observer :as telemetry-observer]
   [agent.tools.approvals :as tool-approvals]
   [agent.tools.bundles :as bundles]
   [agent.tools.authority :as authority]
   [agent.tools.common.cron :as cron-tool]
   [agent.tools.common.discovery :as discovery]
   [agent.tools.common.fs :as fs]
   [agent.tools.common.homeassistant :as homeassistant-tool]
   [agent.tools.common.http :as http-tool]
   [agent.tools.common.magi :as magi-tool]
   [agent.tools.common.memory :as memory-tool]
   [agent.tools.common.workspace :as workspace]
   [agent.tools.common.pi-fs :as pi-fs-tool]
   [agent.tools.common.shell :as shell-tool]
   [agent.tools.common.skills :as skills-tool]
   [agent.tools.common.telegram :as telegram-tool]
   [agent.tools.common.todo :as todo-tool]
   [agent.tools.common.tool-results :as tool-results]
   [agent.tools.common.wasm :as wasm-tool]
   [agent.tools.common.web :as web-tool]
   [agent.tools.core :as tools]
   [agent.wasm.bundles :as wasm-bundles]
   [clojure.set :as set]))

(defn- normalize-tool-name [tool]
  (cond
    (keyword? tool) tool
    (string? tool) (keyword tool)
    :else tool))

(def ^:private tool-family-aliases
  {:fs (conj bundles/read-only-tools :edit :write)
   :memory #{:workspace :memory_recall :vault_search :memory_find_similar
             :scratchpad_read :scratchpad_search :scratchpad_replace
             :memory_propose_create :memory_propose_update
             :memory_propose_move :memory_propose_delete :memory_propose_merge
             :skill_propose_update :memory_extract_session
             :message_search :message_get}
   :skills #{:skills_list :skills_read}
   :web #{:web_search :web_extract}
   :todo #{:todo_write :todo_get :todo_list :todo_search}})

(defn- expand-tool-name [tool]
  (let [tool* (normalize-tool-name tool)]
    (or (tool-family-aliases tool*) #{tool*})))

(defn- tool-name-set [tools]
  (set (mapcat expand-tool-name tools)))

;; Keep old policy restrictions effective after removing the old tool names.
(def ^:private retired-policy-names
  {:fs_read :read, :fs_list :ls, :fs_search :grep, :fs_write :write
   :fs_create :write, :fs_replace :edit, :shell :bash})

(defn- policy-name [tool-name]
  (get retired-policy-names tool-name tool-name))

(defn create-tool-policy-hook
  [cfg]
  (let [policy (:policy cfg)
        allowlist (tool-name-set (:allowlist policy))
        blocklist (into #{} (map policy-name) (tool-name-set (:blocklist policy)))
        tool-scopes (reduce-kv
                     (fn [result tool scopes]
                       (reduce (fn [result tool-name]
                                 (update result (policy-name tool-name)
                                         (fnil conj #{}) (set (map keyword scopes))))
                               result (expand-tool-name tool)))
                     {} (:tool-scopes policy))]
    (fn [{:keys [tool context]}]
      (let [tool-name (:name tool)
            canonical-name (policy-name tool-name)
            context-scopes (set (map keyword (or (:tool-scopes context) (:scopes context) [])))
            scope-sets (get tool-scopes canonical-name)]
        (cond
          (or (contains? blocklist :*) (contains? blocklist canonical-name))
          {:block true
           :reason "Tool blocked by startup policy"}

          (and (seq allowlist)
               (not (or (contains? allowlist :*) (contains? allowlist tool-name))))
          {:block true
           :reason "Tool not in startup allowlist"}

          (some #(and (seq %) (empty? (set/intersection % context-scopes))) scope-sets)
          {:block true
           :reason "Tool scope missing"}

          :else nil)))))

(defn- fs-cfg-with-vault-roots [fs-cfg memory-service]
  (let [fs-cfg* (or fs-cfg {})
        roots (vec (distinct (concat (or (:roots fs-cfg*) ["."])
                                     (:vault-roots memory-service))))]
    (assoc fs-cfg* :roots roots)))

(defn- schedule-handoff-from-context!
  [system message context]
  (restart-handoff/schedule!
   system
   {:session-id (:session-id context)
    :message message
    :telegram-route (:telegram-handoff-route context)
    :permission-profile (or (:permission-profile context) :chat)}))

(defn- handoff-tool
  [system-control]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :system_handoff
     "Persist a message that will automatically start the next turn in this session after Iris restarts. Call this in a completed tool step before restarting the process. A later call replaces this session's pending handoff."
     :category :system
     :required-permissions #{:system-reload}
     :input-schema [:map
                    [:message [:string {:min 1 :max restart-handoff/max-message-chars}]]]
     :operation :act)
    :execute-fn
    (fn [{:keys [message]} context]
      (let [system (or (some-> (:system-ref system-control) deref)
                       (:system context))
            handoff (schedule-handoff-from-context! system message context)]
        {:status :scheduled
         :handoff-id (:id handoff)
         :session-id (:session-id handoff)}))
    :health-fn
    (fn [] {:healthy true})}))

(defn- reload-tool
  [system-control]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :system_reload
     "Reload Iris runtime configuration from disk. Soft reload applies hot-safe runtime config. Full reload rebuilds components inside the existing JVM; it does not restart the process or load a new JAR. A scheduled full reload ends the current turn; resume_message schedules a new automatic turn after the rebuild."
     :category :system
     :required-permissions #{:system-reload}
     :input-schema [:map
                    [:mode {:optional true} [:enum "soft" "full"]]
                    [:resume_message {:optional true}
                     [:maybe [:string {:min 1 :max restart-handoff/max-message-chars}]]]]
     :operation :act)
    :execute-fn
    (fn [{:keys [mode resume_message]} context]
      (let [system (or (some-> (:system-ref system-control) deref)
                       (:system context))
            mode* (keyword (or mode "soft"))]
        (when (and resume_message (not= :full mode*))
          (throw (ex-info "resume_message requires mode=full"
                          {:type :validation-failed})))
        (let [handoff (when resume_message
                        (schedule-handoff-from-context! system resume_message context))
              result ((:reload! system-control)
                      system
                      {:mode mode*
                       :source (or (:user context) "tool")})]
          (cond-> result
            (and (= :full mode*) (= :scheduled (:status result)))
            (assoc :terminate true :content "Iris runtime reload scheduled.")
            handoff (assoc :handoff-id (:id handoff))))))
    :health-fn
    (fn [] {:healthy true})}))

(defn- attach-mcp [registry previous config event-sink telemetry]
  (or (mcp/reuse registry previous config)
      (mcp/attach registry config event-sink telemetry)))

(defn start-mcp! [registry] (mcp/start! registry))

(defn close-mcp! [registry] (mcp/close! registry))

(defn create-tool-registry
  "Build the production tool registry from a dependency map:
   {:cfg <:tools config> :event-sink :store :telemetry :memory-service
    :skills-registry :channel-adapters-cfg :system-control :observer :trace}"
  [{:keys [cfg data-dir event-sink store memory-service skills-registry channel-adapters-cfg cron-service
           system-control observer trace magi-service note-llm-provider llm-provider
           user-profile-service telegram-reply-keyboards previous-registry]
    telemetry-collector :telemetry}]
   (let [http-cfg (get cfg :http)
         web-cfg (get cfg :web)
         fs-cfg (get cfg :fs)
         homeassistant-cfg (get cfg :homeassistant)
         wasm-cfg (get cfg :wasm)
         shell-cfg (get cfg :shell)
         shell-working-dir (:working-dir shell-cfg)
         working-dir (first (fs/configured-roots {:roots [(or (when-not (= "." shell-working-dir)
                                                                shell-working-dir)
                                                              (first (:roots fs-cfg))
                                                              ".")]}))
         todo-cfg (get cfg :todo)
         mcp-cfg (get cfg :mcp)
         telegram-cfg (assoc (get channel-adapters-cfg :telegram) :store store)
         wasm-bundles-cfg (get cfg :wasm-bundles)
         policy-hook (create-tool-policy-hook cfg)
         registry (tools/create-registry
                   {:event-sink event-sink
                    :approval-check (tool-approvals/create-policy-hook
                                     {:store store
                                      :magi-service magi-service
                                      :event-sink event-sink
                                      :approval-ttl-seconds (get-in cfg [:approvals :ttl-seconds])})
                    :before-execute policy-hook
                    :after-execute (fn [{:keys [tool context duration-ms is-error error input result] :as hook}]
                                     (let [observation {:tool-name (:name tool)
                                                        :duration-ms duration-ms
                                                        :success? (not is-error)
                                                        :error error
                                                        :user (:user context)}]
                                       (if observer
                                         (do
                                           (telemetry-observer/record-event! observer {:event-type :tool/call
                                                                                       :payload observation})
                                           (telemetry-observer/record-metric! observer {:metric-type :request-latency-ms
                                                                                        :component :tool
                                                                                        :tool-name (:name tool)
                                                                                        :value duration-ms}))
                                         (telemetry/record-tool! telemetry-collector observation))
                                       (runtime-trace/record-event!
                                        trace
                                        {:event-type :tool.call
                                         :turn-id (:request-id context)
                                         :success (not is-error)
                                         :error-message (some-> error .getMessage)
                                         :payload {:tool-name (some-> (:name tool) name)
                                                   :duration-ms duration-ms
                                                   :input input
                                                   :result result}}))
                                     hook)})]
     (cond-> registry
       (get-in cfg [:workspace :root])
       (assoc :authority (authority/load-policy (:workspace cfg)))

       true
       (tools/register-tool (discovery/create-search-tool))

       data-dir
       (tools/register-tool (tool-results/create-read-tool data-dir))

       (not= false (:enabled http-cfg))
       (tools/register-tool (http-tool/create-http-tool http-cfg))

       (not= false (:enabled web-cfg))
       (as-> registry*
             (reduce tools/register-tool registry* (web-tool/create-web-tools web-cfg)))

       (not= false (:enabled fs-cfg))
       (as-> registry*
             (reduce tools/register-tool registry*
                     (pi-fs-tool/create-pi-tools
                      (assoc (fs-cfg-with-vault-roots fs-cfg memory-service)
                             :working-dir working-dir))))

       (true? (:enabled homeassistant-cfg))
       (tools/register-tool (homeassistant-tool/create-homeassistant-tool homeassistant-cfg))

       (true? (:enabled wasm-cfg))
       (tools/register-tool (wasm-tool/create-wasm-tool wasm-cfg))

       (true? (:enabled? wasm-bundles-cfg))
       (as-> registry*
             (reduce tools/register-tool
                     registry*
                     (try
                       (wasm-bundles/create-bundle-tools wasm-bundles-cfg)
                       (catch Exception e
                         (logging/log-error! :agent.tools/wasm-bundles-skipped e {})
                         []))))

       skills-registry
       (as-> registry*
             (-> registry*
                 (tools/register-tool (skills-tool/create-skills-list-tool skills-registry))
                 (tools/register-tool (skills-tool/create-skills-read-tool skills-registry))))

       (get-in cfg [:workspace :root])
       (tools/register-tool (workspace/workspace-tool (:workspace cfg)))

       (and memory-service (get-in cfg [:workspace :root]))
       (-> (tools/register-tool (memory-tool/create-message-search-tool memory-service))
           (tools/register-tool (memory-tool/create-message-get-tool memory-service))
           (tools/register-tool (memory-tool/create-scratchpad-read-tool memory-service))
           (tools/register-tool (memory-tool/create-scratchpad-replace-tool memory-service))
           (tools/register-tool (memory-tool/create-scratchpad-search-tool memory-service)))

       (and memory-service (not (get-in cfg [:workspace :root])))
       (as-> registry*
             (reduce tools/register-tool
                     registry*
                     (conj (memory-tool/create-memory-tools memory-service
                                                            (or note-llm-provider llm-provider)
                                                            user-profile-service
                                                            skills-registry)
                           (memory-tool/create-message-search-tool memory-service)
                           (memory-tool/create-message-get-tool memory-service))))

       (and store (not= false (:enabled todo-cfg)))
       (as-> registry*
             (reduce tools/register-tool
                     registry*
                     (todo-tool/create-todo-tools store)))

       cron-service
       (-> (tools/register-tool (cron-tool/create-cronjob-tool cron-service))
           (tools/register-tool (cron-tool/create-cron-notify-tool cron-service)))

       (not= false (:enabled shell-cfg))
       (tools/register-tool (shell-tool/create-bash-tool (assoc shell-cfg :working-dir working-dir)))

       (telegram-tool/enabled? telegram-cfg)
       (-> (tools/register-tool (telegram-tool/create-send-photo-tool telegram-cfg))
           (tools/register-tool (telegram-tool/create-send-document-tool telegram-cfg))
           (tools/register-tool (telegram-tool/create-react-tool telegram-cfg))
           (tools/register-tool
            (telegram-tool/create-ask-tool
             (assoc telegram-cfg :reply-keyboards telegram-reply-keyboards))))

       (and store (telegram-tool/enabled? telegram-cfg))
       (-> (tools/register-tool (telegram-tool/create-list-reactions-tool store telegram-cfg))
           (tools/register-tool (telegram-tool/create-delivery-status-tool telegram-cfg)))

       system-control
       (-> (tools/register-tool (handoff-tool system-control))
           (tools/register-tool (reload-tool system-control)))

       (and magi-service (magi/tool-enabled? magi-service))
       (tools/register-tool (magi-tool/create-magi-tool magi-service))

       (and (:enabled mcp-cfg) (seq (:servers mcp-cfg)))
       (attach-mcp previous-registry mcp-cfg event-sink telemetry-collector))))

(defn list-tools
  [system]
  (tools/list-tools (:tool-registry system)))

(defn tool-permissions
  [system profile]
  (set (get-in system [:config :tools :permissions profile] #{})))

(defn execute-tool
  ([system tool-name input]
   (execute-tool system tool-name input {}))
  ([system tool-name input context]
   (tools/execute-tool (:tool-registry system)
                       tool-name
                       input
                       (assoc context :yolo? (true? (get-in system [:config :tools :yolo?]))))))
