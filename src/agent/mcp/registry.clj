(ns agent.mcp.registry
  "Own MCP clients and publish complete catalogs into a tool registry."
  (:require [agent.logging :as logging]
            [agent.mcp.core :as mcp]
            [agent.tools.core :as tools]
            [clojure.string :as str])
  (:import [java.util.concurrent ScheduledThreadPoolExecutor ThreadFactory TimeUnit]))

(defn- prefix [server-name]
  (str (str/replace (str server-name) #"[^a-zA-Z0-9_-]" "_") "__"))

(defn- server-label [server]
  (let [label (str (:name server))]
    (if (re-matches #"[A-Za-z0-9_.:-]{1,64}" label) label "mcp")))

(defn- error-type [error]
  (or (:type (ex-data error)) :mcp-catalog-failed))

(defn- publish-catalog [state builtin-names id snapshot]
  (let [old-tools (get-in state [:servers id :snapshot :tools])
        retained (apply dissoc (:tools state) (keys old-tools))
        updated (:tools snapshot)
        owners (:owners state)]
    (if (or (some builtin-names (keys updated))
            (some #(not= id (get owners % id)) (keys updated)))
      (throw (tools/tool-error :mcp-tool-name-collision "MCP catalog name conflicts with another tool"))
      (-> state
          (assoc :tools (into retained updated))
          (update :owners into (map (fn [name] [name id]) (keys updated)))
          (assoc-in [:servers id] {:snapshot snapshot})))))

(defn- failed! [{:keys [state event-sink]} {:keys [id label]} error]
  (let [type (error-type error)]
    (when (not= type (get-in @state [:servers id :error-type]))
      (try
        (logging/log! :agent.tools/mcp-server-skipped {:mcp/server label :error/type type})
        (when event-sink
          (event-sink {:event-type :mcp-server-skipped
                       :entity-type :tool :entity-id label
                       :payload {:server label :error-type type}}))
        (catch Exception _ nil)))
    (swap! state assoc-in [:servers id :error-type] type)))

(defn- refresh! [{:keys [state builtin-names closed?] :as manager}
                 {:keys [client prefix tool-policy id] :as server}]
  (let [previous (get-in @state [:servers id :snapshot])]
    (when (and client (not @closed?) (not (.isInterrupted (Thread/currentThread)))
               (or (get-in @state [:servers id :error-type])
                   (not (mcp/catalog-current? client (:revision previous)))))
      (try
        (let [snapshot (mcp/remote-tool-catalog! client :name-prefix prefix
                                                 :tool-policy tool-policy :previous previous)]
          (when-not @closed?
            (swap! state publish-catalog builtin-names id snapshot)))
        (catch Exception error
          (when-not @closed? (failed! manager server error)))))))

(defn- health [{:keys [state servers]}]
  (mapv (fn [{:keys [client id label]}]
          (let [{:keys [error-type snapshot]} (get-in @state [:servers id])]
            (cond-> (assoc (if client (mcp/client-status client) {:status :invalid})
                           :server label :tool-count (count (:tools snapshot)))
              error-type (assoc :healthy false :error-type error-type))))
        servers))

(defn attach [registry mcp-config event-sink telemetry]
  (let [manager {:config mcp-config
                 :state (atom {:tools {} :owners {} :servers {}})
                 :closed? (atom false)
                 :executor (atom nil)
                 :builtin-names (set (keys (:tools registry)))
                 :event-sink event-sink}
        servers (mapv (fn [id {:keys [url name tool-policy] :as server}]
                        (let [entry {:id id :label (server-label server)
                                     :prefix (prefix name) :tool-policy tool-policy}]
                          (try
                            (assoc entry :client
                                   (mcp/create-http-client
                                    (merge (select-keys server [:headers :protocol-version :timeout-ms
                                                                :catalog-ttl-ms :max-response-bytes])
                                           {:name (:label entry) :endpoint-url url :telemetry telemetry})))
                            (catch Exception error
                              (failed! manager entry error)
                              entry))))
                      (range) (:servers mcp-config))
        manager (assoc manager :servers servers)]
    (doseq [server servers] (refresh! manager server))
    (assoc registry :mcp-manager manager
                    :external-tools (:state manager)
                    :external-health #(health manager))))

(defn reuse [registry previous mcp-config]
  (let [manager (:mcp-manager previous)]
    (when (and manager
               (= mcp-config (:config manager))
               (= (:builtin-names manager) (set (keys (:tools registry))))
               (not @(:closed? manager)))
      (merge registry (select-keys previous [:mcp-manager :external-tools :external-health])))))

(defn start! [registry]
  (when-let [{:keys [executor servers closed?] :as manager} (:mcp-manager registry)]
    (locking executor
      (when (and (not @closed?) (nil? @executor))
        (let [pool (ScheduledThreadPoolExecutor.
                    (int (max 1 (min 4 (count servers))))
                    (reify ThreadFactory
                      (newThread [_ runnable]
                        (doto (Thread. runnable "iris-mcp-catalog") (.setDaemon true)))))]
          (reset! executor pool)
          (doseq [server servers :when (:client server)]
            (.scheduleWithFixedDelay pool ^Runnable #(refresh! manager server)
                                     2 2 TimeUnit/SECONDS))))))
  registry)

(defn close! [registry]
  (when-let [{:keys [executor servers closed?]} (:mcp-manager registry)]
    (when (compare-and-set! closed? false true)
      (locking executor
        (when-let [^ScheduledThreadPoolExecutor pool @executor]
          (.shutdownNow pool)))
      (doseq [{:keys [client]} servers :when client]
        (mcp/close-client! client))))
  nil)
