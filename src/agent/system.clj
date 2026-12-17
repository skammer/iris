(ns agent.system
  "Top-level Iris lifecycle. Builds the component graph, keeps the live system
   reference used by reloads, starts/stops API and channel adapters, and swaps
   runtime config without forcing callers to know component wiring."
  (:require
   [agent.api :as api]
   [agent.board.worker :as board-worker]
   [agent.api.ui-state :as ui-state]
   [agent.channels.core :as channel-adapters]
   [agent.chat :as chat]
   [agent.chat.service :as chat-service]
   [agent.config :as config]
   [agent.cron.service :as cron]
   [agent.health :as health]
   [agent.logging :as logging]
   [agent.memory.idle :as memory-idle]
   [agent.memory.magi-review :as memory-magi-review]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.requests :as requests]
   [agent.restart-handoff :as restart-handoff]
   [agent.system.components :as components]
   [agent.system.health :as system-health]
   [agent.system.resources :as resources]
   [agent.tools.service :as tool-service]
   [agent.util :as util]))

(declare reload! start-api! current-system close-system!)

(defn- system-control
  [system-ref]
  {:system-ref system-ref
   :current-system current-system
   :reload! reload!
   :health-check system-health/health-check})

(defn create-system
  ([] (create-system nil))
  ([config-path]
   (let [system-ref (atom nil)
         reload-state (atom {:status :idle})
         health-registry (health/create-registry)
         control (system-control system-ref)
         system* (components/create-system-components config-path
                                                       system-ref
                                                       reload-state
                                                       health-registry
                                                       control)]
     (reset! system-ref system*)
     (try
       (requests/reconcile! (:store system*))
       (tool-service/start-mcp! (:tool-registry system*))
       system*
       (catch Throwable error
         (close-system! system*)
         (throw error))))))

(defn current-system
  [system]
  (if-let [system-ref (:system-ref system)]
    (or @system-ref system)
    system))

(defn- provider-summary [cfg]
  (let [provider-cfg (config/active-provider-config (:llm cfg))]
    {:provider (:provider provider-cfg)
     :model (:model provider-cfg)}))

(defn- reload-result [mode old-cfg new-cfg status]
  {:mode mode
   :status status
   :previous (provider-summary old-cfg)
   :current (provider-summary new-cfg)})

(defn- running-adapter? [service]
  (let [{:keys [started running]} (channel-adapters/adapter-health-check service)]
    (or (true? started) (true? running))))

(defn- telegram-config [system]
  (get-in system [:config :channel-adapters :telegram]))

(defn- refresh-telegram [old-system new-system]
  (if (= (telegram-config old-system) (telegram-config new-system))
    (assoc new-system
           :telegram-service (:telegram-service old-system)
           :channel-adapter-registry (:channel-adapter-registry old-system))
    (components/attach-telegram-service new-system)))

(defn- safe-stop!
  [label f]
  (try
    (f)
    (catch Exception e
      (logging/log-error! label e {}))))

(defn- stop-api-server!
  [system]
  (when-let [server (:api-server system)]
    (logging/log! :agent.api/stopping {})
    (api/stop-server! server)))

(defn- stop-runtime-edges!
  [system]
  (safe-stop! :agent.system.lifecycle/ui-stop-failed #(ui-state/close! (:ui-state system)))
  (safe-stop! :agent.system.lifecycle/cron-stop-failed
              #(some-> (:cron-service system) cron/stop!))
  (safe-stop! :agent.system.lifecycle/memory-magi-review-stop-failed
              #(some-> (:memory-magi-review-service system) memory-magi-review/stop!))
  (safe-stop! :agent.system.lifecycle/memory-idle-stop-failed
              #(some-> (:memory-idle-service system) memory-idle/stop!))
  (safe-stop! :agent.system.lifecycle/telegram-stop-failed
              #(some-> (:telegram-service system) channel-adapters/stop-adapter!))
  (let [chat-stop (safe-stop! :agent.system.lifecycle/chat-stop-failed
                              #(some-> (:chat-service system) chat/stop!))]
    (safe-stop! :agent.system.lifecycle/api-stop-failed
                #(stop-api-server! system))
    chat-stop))

(defn- mcp-manager-changed? [old new]
  (not (identical? (:mcp-manager (:tool-registry old))
                   (:mcp-manager (:tool-registry new)))))

(defn- rebuild-hot-system [old-system new-cfg]
  (let [new (components/rebuild-runtime-components old-system new-cfg)]
    (try
      (refresh-telegram old-system new)
      (catch Throwable error
        (when (mcp-manager-changed? old-system new)
          (tool-service/close-mcp! (:tool-registry new)))
        (throw error)))))

(defn- background-running [system]
  {:cron (cron/running? (:cron-service system))
   :idle (memory-idle/running? (:memory-idle-service system))
   :review (boolean (some-> system :memory-magi-review-service :running? deref))})

(defn- stop-background! [system]
  (cron/stop! (:cron-service system))
  (memory-idle/stop! (:memory-idle-service system))
  (memory-magi-review/stop! (:memory-magi-review-service system)))

(defn- start-background! [system flags own!]
  (doseq [[flag key start! stop!] [[:idle :memory-idle-service memory-idle/start! memory-idle/stop!]
                                  [:review :memory-magi-review-service memory-magi-review/start! memory-magi-review/stop!]
                                  [:cron :cron-service cron/start! cron/stop!]]
          :when (get flags flag)]
    (start! (own! (get system key) stop!))))

(defn- soft-reload! [system opts]
  (let [old (current-system system)
        system-ref (:system-ref old)
        new-cfg (config/load-config (:config-path old))
        flags (background-running old)
        new (rebuild-hot-system old new-cfg)
        adapter-changed? (not (identical? (:telegram-service old) (:telegram-service new)))
        refresh-adapter? (and adapter-changed? (or (:api-server old)
                                                  (some-> (:telegram-service old) running-adapter?)))
        result (reload-result :soft (:config old) new-cfg :reloaded)]
    (resources/with-rollback
     (fn [own!]
       (own! old (fn [previous]
                   (reset! system-ref previous)
                   (logging/start! (get-in previous [:config :logging]))
                   (when refresh-adapter?
                     (channel-adapters/start-adapter! (:telegram-service previous)))
                   (start-background! previous flags (fn [value _] value))))
       (when (mcp-manager-changed? old new)
         (tool-service/start-mcp! (own! (:tool-registry new) tool-service/close-mcp!)))
       (stop-background! old)
       (when refresh-adapter?
         (channel-adapters/stop-adapter! (:telegram-service old)))
       (logging/start! (:logging new-cfg))
       (reset! system-ref new)
       (when refresh-adapter?
         (let [started (channel-adapters/start-adapter!
                        (own! (:telegram-service new) channel-adapters/stop-adapter!))]
           (swap! system-ref assoc :telegram-service started)))
       (start-background! @system-ref flags own!)
       ((:event-sink @system-ref)
        {:event-type :system.config.reloaded :entity-type :system
         :entity-id "runtime" :payload result})
       (reset! (:reload-state old)
               (assoc result :source (:source opts) :reloaded-at (util/now-str)))))
    (when (mcp-manager-changed? old new)
      (safe-stop! :agent.system.lifecycle/mcp-stop-failed
                  #(tool-service/close-mcp! (:tool-registry old))))
    result))

(defn- close-generation! [system]
  (let [service (:chat-service system)
        close-store! #(safe-stop! :agent.system.lifecycle/store-close-failed
                                  (fn [] (some-> (:store system) sqlite/close-store!)))]
    (chat-service/set-admission! service false)
    (doseq [session-id (some-> service :session-runtimes deref keys)]
      (safe-stop! :agent.system.lifecycle/chat-cancel-failed #(chat/cancel-session! system session-id)))
    (let [chat-stop (stop-runtime-edges! system)]
      (safe-stop! :agent.system.lifecycle/mcp-stop-failed
                  #(tool-service/close-mcp! (:tool-registry system)))
      (if (= false (:settled? chat-stop))
        (let [worker (Thread. (fn [] (chat-service/await-termination! service) (close-store!))
                              "iris-retired-store-close")]
          (.setDaemon worker true)
          (.start worker))
        (close-store!)))))

(defn close-system! [system]
  (if-let [system-ref (:system-ref system)]
    (when-let [active (locking system-ref (first (reset-vals! system-ref nil)))]
      (close-generation! active))
    (close-generation! system)))

(defn- full-reload-now! [system opts]
  (let [old-system (current-system system)
        system-ref (:system-ref old-system)
        reload-state (:reload-state old-system)
        health-registry (:health-registry old-system)
        old-cfg (:config old-system)
        api-running? (some? (:api-server old-system))
        _ (health/bump-restart! health-registry :runtime)
        ;; Build the replacement against the live refs so component health
        ;; marks land on the real registry and the tool registry captures the
        ;; real control — no post-hoc rebuild needed.
        new-system-ready (try
                           (components/create-system-components
                            (:config-path old-system)
                            system-ref
                            reload-state
                            health-registry
                            (:system-control old-system))
                           (catch Exception e
                             (health/mark-error! health-registry :runtime e)
                             (throw e)))
        result (reload-result :full old-cfg (:config new-system-ready) :reloaded)]
    ;; Keep the old queue alive until the replacement starts successfully.
    ;; A stopped chat executor cannot be restarted during rollback.
    (stop-runtime-edges! (assoc old-system :chat-service nil))
    (let [new-system
          (try
            (tool-service/start-mcp! (:tool-registry new-system-ready))
            (if api-running? (start-api! new-system-ready) new-system-ready)
            (catch Throwable error
              (close-generation! new-system-ready)
              (reset! system-ref old-system)
              (try
                (logging/start! (:logging old-cfg))
                (when api-running?
                  (reset! system-ref (start-api! (dissoc old-system :api-server))))
                (catch Throwable recovery-error
                  (.addSuppressed error recovery-error)
                  ;; No live replacement remains. Do not leak the old resources.
                  (reset! system-ref nil)
                  (close-generation! old-system)))
              (health/mark-error! health-registry :runtime error)
              (throw error)))]
      (reset! system-ref new-system)
      (close-generation! (assoc old-system :telegram-service nil :api-server nil
                                 :cron-service nil :memory-idle-service nil
                                 :memory-magi-review-service nil))
      (health/mark-ok! health-registry :runtime)
      (reset! reload-state
              (assoc result :source (:source opts) :reloaded-at (util/now-str)))
      ((:event-sink new-system)
       {:event-type :system.config.reloaded :entity-type :system
        :entity-id "runtime" :payload result})
      result)))

(defn- record-reload-failure! [system mode source error]
  (health/mark-error! (:health-registry system) :runtime error)
  (reset! (:reload-state system)
          {:mode mode :status :failed :source source
           :message (.getMessage ^Throwable error) :failed-at (util/now-str)}))

(defn- schedule-full-reload! [system opts]
  (let [{:keys [system-ref reload-state chat-service]} system
        validation (config/validate-effective-config (:config-path system))
        drain-timeout-ms (or (:drain-timeout-ms opts) (get-in system [:config :chat :reload-drain-timeout-ms]) 30000)
        scheduled {:mode :full :status :scheduled :source (:source opts)
                   :validation validation :scheduled-at (util/now-str)}]
    (when-not (and (integer? drain-timeout-ms) (pos? drain-timeout-ms))
      (throw (ex-info "Reload drain timeout must be a positive integer" {:type :validation-failed})))
    (chat-service/set-admission! chat-service false)
    (reset! reload-state scheduled)
    (future
      (try
        (let [drained? (chat-service/await-drained! chat-service drain-timeout-ms)]
          (locking system-ref
            (when @system-ref
              (when-not drained?
                (throw (ex-info "Chat requests did not settle before the reload deadline"
                                {:type :reload-drain-timeout :timeout-ms drain-timeout-ms})))
              (full-reload-now! @system-ref opts))))
        (catch Throwable error
          (locking system-ref
            (when (identical? chat-service (:chat-service @system-ref))
              (chat-service/set-admission! chat-service true))
            (record-reload-failure! system :full (:source opts) error))
          (logging/log-error! :agent.system.lifecycle/full-reload-failed error {}))))
    scheduled))

(defn reload!
  ([system] (reload! system {}))
  ([system {:keys [mode] :or {mode :soft} :as opts}]
   (let [system-ref (:system-ref system)]
     (locking system-ref
       (let [active (or @system-ref (throw (ex-info "Iris runtime is closed" {:type :runtime-closed})))]
         (when (= :scheduled (:status @(:reload-state active)))
           (throw (ex-info "Full runtime reload is already scheduled" {:type :reload-in-progress})))
         (try
           (case mode
             :soft (soft-reload! active opts)
             :full (schedule-full-reload! active opts)
             (throw (ex-info "Unsupported reload mode" {:type :validation-failed :mode mode})))
           (catch Exception error
             (record-reload-failure! active mode (:source opts) error)
             (logging/log-error! :agent.system.lifecycle/reload-failed error {:mode mode})
             (throw error))))))))

(defn start-api!
  [system]
  (resources/with-rollback
   (fn [own!]
     (let [registry (:health-registry system)
           system-ref (:system-ref system)
           previous (some-> system-ref deref)
           _ (when system-ref (own! previous #(reset! system-ref %)))
           server (own! (system-health/with-component-health registry :api
                          #(api/start-server! system (:api (:config system))))
                        api/stop-server!)
           telegram (own! (:telegram-service system)
                          #(when % (channel-adapters/stop-adapter! %)))
           started-telegram (system-health/with-component-health registry :channel-adapters
                              #(some-> telegram channel-adapters/start-adapter!))
           started (assoc system :api-server server :telegram-service started-telegram)]
       (when system-ref (reset! system-ref started))
       (start-background! started {:idle true :review true :cron true} own!)
       (restart-handoff/dispatch-pending! started)
       (board-worker/start! started)
       started))))
