(ns agent.mcp.transport
  "MCP session lifecycle and bounded tool catalog discovery."
  (:require
   [agent.mcp.wire :as wire]
   [agent.runtime.cancel :as cancel]
   [agent.tools.core :as tools]
   [clojure.string :as str])
  (:import
   (java.net URI)))

(def default-protocol-version "2025-06-18")
(def supported-protocol-versions #{"2025-06-18" "2025-03-26"})
(def json-rpc-request wire/json-rpc-request)
(def json-rpc-notification wire/json-rpc-notification)

(def ^:private max-catalog-pages 100)
(def ^:private max-catalog-tools 2048)

(defn- valid-http-uri? [endpoint-url]
  (try
    (let [uri (URI. endpoint-url)]
      (and (#{"http" "https"} (some-> (.getScheme uri) str/lower-case))
           (some? (.getHost uri))
           (nil? (.getUserInfo uri))
           (nil? (.getFragment uri))))
    (catch Exception _ false)))

(defn create-http-client
  [{:keys [endpoint-url name headers protocol-version client-info capabilities
           timeout-ms catalog-ttl-ms max-response-bytes telemetry]
    :or {protocol-version default-protocol-version
         client-info {:name "iris" :version "0.1.0"}
         capabilities {}
         timeout-ms 30000
         catalog-ttl-ms 60000
         max-response-bytes (* 4 1024 1024)}}]
  (when-not (and (string? endpoint-url) (valid-http-uri? endpoint-url))
    (throw (tools/tool-error :invalid-mcp-endpoint "MCP endpoint must be an absolute HTTP(S) URL without user info or a fragment")))
  (when-not (contains? supported-protocol-versions protocol-version)
    (throw (tools/tool-error :mcp-unsupported-protocol "Iris does not support the configured MCP protocol version")))
  (doseq [[option value maximum] [[:timeout-ms timeout-ms Integer/MAX_VALUE]
                                  [:catalog-ttl-ms catalog-ttl-ms Integer/MAX_VALUE]
                                  [:max-response-bytes max-response-bytes (* 64 1024 1024)]]]
    (when-not (and (integer? value) (<= 1 value maximum))
      (throw (tools/tool-error :invalid-mcp-client-option "MCP client option is out of range" {:option option}))))
  {:transport :streamable-http
   :endpoint-url endpoint-url
   :server-name (if (and (string? name) (re-matches #"[A-Za-z0-9_.-]{1,64}" name))
                  name
                  "mcp")
   :headers (wire/application-headers headers)
   :protocol-version protocol-version
   :client-info client-info
   :capabilities (select-keys capabilities [:experimental])
   :timeout-ms timeout-ms
   :catalog-ttl-ms catalog-ttl-ms
   :max-response-bytes max-response-bytes
   :telemetry telemetry
   :active-requests (atom #{})
   :state (atom {:status :new :generation 0 :revision 0 :notice 0})})

(defn- closed-error []
  (tools/tool-error :mcp-client-closed "MCP client is closed"))

(defn- request-scope [client context]
  {:deadline-ns (wire/deadline (:timeout-ms client))
   :cancellation-token (cancel/cancellation-token context)
   :closed? #(= :closed (:status @(:state client)))})

(defn- catalog-fresh? [state]
  (and (= :ready (:status state))
       (:catalog state)
       (= (:notice state) (:checked-notice state))
       (pos? (- (:catalog-deadline state) (System/nanoTime)))))

(defn catalog-revision [client]
  (:revision @(:state client)))

(defn catalog-current? [client expected-revision]
  (let [state @(:state client)]
    (boolean (and (catalog-fresh? state) (= expected-revision (:revision state))))))

(defn client-status [client]
  (let [{:keys [status session revision last-error] :as state} @(:state client)
        fresh? (catalog-fresh? state)]
    (cond-> {:healthy (boolean (and fresh? (nil? last-error)))
             :status status
             :catalog-status (cond
                               fresh? :fresh
                               (:catalog state) :stale
                               :else :undiscovered)
             :catalog-revision revision}
      (:version session) (assoc :protocol-version (:version session))
      last-error (assoc :error-type last-error))))

(defn- wait-for-flight! [flight scope]
  (loop []
    (if-let [value (deref flight (min 20 (wire/remaining-ms scope)) nil)]
      value
      (recur))))

(defn- single-flight! [client scope flight-key current work!]
  (let [state (:state client)]
    (loop []
      (wire/check-live! scope)
      (let [[action value]
            (locking state
              (let [snapshot @state
                    current-value (current snapshot)]
                (cond
                  (= :closed (:status snapshot)) (throw (closed-error))
                  current-value [:result current-value]
                  (flight-key snapshot) [:wait (flight-key snapshot)]
                  :else (let [flight (promise)]
                          (swap! state assoc flight-key flight)
                          [:start flight]))))]
        (case action
          :result value
          :wait (let [{:keys [error]} (wait-for-flight! value scope)]
                  (if (and error (not (#{:chat-cancelled :mcp-timeout} (:type (ex-data error)))))
                    (throw error)
                    (recur)))
          :start (let [outcome (try
                                 {:result (work!)}
                                 (catch Throwable error {:error error}))]
                   (locking state
                     (swap! state dissoc flight-key)
                     (deliver value outcome))
                   (if-let [error (:error outcome)]
                     (throw error)
                     (:result outcome))))))))

(defn- validate-initialization! [{:keys [protocolVersion capabilities serverInfo] :as result}]
  (when-not (contains? supported-protocol-versions protocolVersion)
    (throw (tools/tool-error :mcp-unsupported-protocol "MCP server negotiated an unsupported protocol version")))
  (when-not (and (map? capabilities)
                 (or (not (contains? capabilities :tools))
                     (and (map? (:tools capabilities))
                          (or (not (contains? (:tools capabilities) :listChanged))
                              (boolean? (get-in capabilities [:tools :listChanged])))))
                 (map? serverInfo)
                 (string? (:name serverInfo))
                 (not (str/blank? (:name serverInfo)))
                 (string? (:version serverInfo))
                 (not (str/blank? (:version serverInfo))))
    (throw (tools/tool-error :mcp-invalid-response "MCP initialize returned invalid server information or capabilities")))
  result)

(defn- ready-session [state]
  (when (= :ready (:status state)) (:session state)))

(defn- ignore-notification! [_] nil)

(defn- negotiate! [client scope]
  (let [request (wire/json-rpc-request "initialize"
                                      {:protocolVersion (:protocol-version client)
                                       :capabilities (:capabilities client)
                                       :clientInfo (:client-info client)})
        [response result] (wire/exchange! client scope nil request ignore-notification! validate-initialization!)
        id (wire/header-value response "Mcp-Session-Id")
        session {:id id
                 :version (:protocolVersion result)
                 :capabilities (:capabilities result)
                 :server-info (:serverInfo result)}]
    (when (and (some? id) (not (and (string? id) (re-matches #"[!-~]{1,1024}" id))))
      (throw (tools/tool-error :mcp-invalid-response "MCP server returned an invalid session ID")))
    (try
      (wire/exchange! client scope session (wire/json-rpc-notification "notifications/initialized" nil)
                      ignore-notification! identity)
      session
      (catch Exception error
        (when id
          (try (wire/close-session! client scope session) (catch Exception _ nil)))
        (throw error)))))

(defn- ensure-session! [client scope]
  (let [state (:state client)]
    (single-flight!
     client scope :session-flight ready-session
     (fn []
       (try
         (let [session (negotiate! client scope)]
           (locking state
             (when (= :closed (:status @state))
               (throw (closed-error)))
             (let [generation (inc (:generation @state))
                   session* (assoc session :generation generation)]
               (swap! state assoc :status :ready :session session* :generation generation
                      :catalog-deadline 0 :last-error nil)
               session*)))
         (catch Exception error
           (swap! state #(if (= :closed (:status %)) %
                             (assoc % :status :failed :last-error (:type (ex-data error)))))
           (throw error)))))))

(defn initialize!
  "Negotiate the session once. The client map exposes the original handshake for legacy callers."
  [client]
  (let [{:keys [id version capabilities server-info]} (ensure-session! client (request-scope client nil))]
    (assoc client :session-id id :negotiated-protocol-version version
           :server-capabilities capabilities :server-info server-info)))

(defn- notify! [client session message]
  (when (and (true? (get-in session [:capabilities :tools :listChanged]))
             (= "2.0" (:jsonrpc message))
             (= "notifications/tools/list_changed" (:method message))
             (not (contains? message :id)))
    (swap! (:state client)
           #(if (and (= :ready (:status %))
                     (= (:generation session) (:generation %)))
              (update % :notice inc)
              %))))

(defn- expired? [session error]
  (and (:id session) (= :mcp-http-error (:type (ex-data error))) (= 404 (:status (ex-data error)))))

(defn- mark-expired! [client session]
  (swap! (:state client)
         #(if (and (= :ready (:status %))
                   (= (:generation session) (:generation %)))
            (assoc % :status :expired :session nil :catalog-deadline 0
                   :last-error :mcp-session-expired)
            %)))

(defn- exchange! [client scope session request validate!]
  (try
    (let [[_ result] (wire/exchange! client scope session request #(notify! client session %) validate!)]
      (when session
        (swap! (:state client)
               #(if (and (= :ready (:status %)) (= (:generation session) (:generation %)))
                  (assoc % :last-error nil)
                  %)))
      result)
    (catch Exception error
      (if (expired? session error)
        (do (mark-expired! client session)
            (throw (tools/tool-error :mcp-session-expired "MCP session expired" {:status 404})))
        (do (when (and session (not= :chat-cancelled (:type (ex-data error))))
              (swap! (:state client)
                     #(if (and (= :ready (:status %)) (= (:generation session) (:generation %)))
                        (assoc % :last-error (:type (ex-data error)))
                        %)))
            (throw error))))))

(defn rpc! [client request]
  (let [scope (request-scope client nil)
        session (if (= "ping" (:method request))
                  (ready-session @(:state client))
                  (ensure-session! client scope))]
    (exchange! client scope session request identity)))

(defn- ensure-tool-capability! [session]
  (when-not (contains? (:capabilities session) :tools)
    (throw (tools/tool-error :mcp-tools-unavailable "MCP server does not advertise the tools capability"))))

(defn- valid-tool-name? [tool-name]
  (and (string? tool-name) (boolean (re-matches #"[\x21-\x7e]{1,128}" tool-name))))

(defn- catalog-page! [{page :tools next-cursor :nextCursor :as result}]
  (when-not (and (map? result)
                 (vector? page)
                 (every? #(and (map? %) (valid-tool-name? (:name %))) page))
    (throw (tools/tool-error :mcp-invalid-response "MCP tools/list returned invalid entries")))
  (when-not (or (nil? next-cursor) (string? next-cursor))
    (throw (tools/tool-error :mcp-invalid-response "MCP tools/list returned an invalid cursor")))
  result)

(defn- fetch-pages! [client scope session]
  (ensure-tool-capability! session)
  (loop [cursor nil seen #{} catalog [] pages 0]
    (when (>= pages max-catalog-pages)
      (throw (tools/tool-error :mcp-catalog-limit "MCP tool catalog exceeds the page limit"
                               {:max-pages max-catalog-pages})))
    (let [request (wire/json-rpc-request "tools/list" (cond-> {} cursor (assoc :cursor cursor)))
          {page :tools next-cursor :nextCursor} (exchange! client scope session request catalog-page!)]
      (when (> (+ (count catalog) (count page)) max-catalog-tools)
        (throw (tools/tool-error :mcp-catalog-limit "MCP tool catalog exceeds the entry limit"
                                 {:max-tools max-catalog-tools})))
      (when (contains? seen next-cursor)
        (throw (tools/tool-error :mcp-invalid-response "MCP tools/list repeated a pagination cursor")))
      (let [catalog* (into catalog page)]
        (if (seq next-cursor)
          (recur next-cursor (conj seen next-cursor) catalog* (inc pages))
          catalog*)))))

(defn- fetch-catalog! [client scope]
  (loop [retry-expired? true]
    (let [session (ensure-session! client scope)
          notice (:notice @(:state client))
          result (try
                   {:tools (fetch-pages! client scope session)}
                   (catch clojure.lang.ExceptionInfo error
                     (if (and retry-expired? (= :mcp-session-expired (:type (ex-data error))))
                       {:retry? true}
                       (throw error))))]
      (if (:retry? result)
        (recur false)
        (assoc result :generation (:generation session) :notice notice)))))

(defn- catalog-snapshot [state]
  {:tools (:catalog state)
   :revision (:revision state)
   :generation (:generation state)
   :notice (:notice state)})

(defn- fresh-catalog [state]
  (when (catalog-fresh? state)
    (catalog-snapshot state)))

(defn- store-catalog! [client {:keys [tools generation notice]}]
  (let [deadline (wire/deadline (:catalog-ttl-ms client))
        sorted-tools (sort-by :name tools)
        snapshot (swap! (:state client)
                        (fn [current]
                          (if (and (= :ready (:status current))
                                   (= generation (:generation current))
                                   (= notice (:notice current)))
                            (cond-> (assoc current :catalog tools
                                           :checked-notice notice
                                           :catalog-deadline deadline)
                              (not= (sort-by :name (:catalog current)) sorted-tools)
                              (update :revision inc))
                            current)))]
    (when (= deadline (:catalog-deadline snapshot))
      (catalog-snapshot snapshot))))

(defn- ensure-catalog! [client scope]
  (single-flight! client scope :catalog-flight fresh-catalog
                  (fn []
                    (loop []
                      (wire/check-live! scope)
                      (if-let [catalog (store-catalog! client (fetch-catalog! client scope))]
                        catalog
                        (recur))))))

(defn tool-catalog!
  "Return a fresh tool catalog and the revision of that exact snapshot."
  [client]
  (select-keys (ensure-catalog! client (request-scope client nil)) [:tools :revision]))

(defn list-tools! [client]
  (:tools (tool-catalog! client)))

(defn- validate-tool-result! [result]
  (when-not (and (map? result) (vector? (:content result))
                 (every? #(and (map? %) (string? (:type %))) (:content result))
                 (or (not (contains? result :structuredContent)) (map? (:structuredContent result)))
                 (or (not (contains? result :isError)) (boolean? (:isError result)))
                 (or (not (contains? result :_meta)) (map? (:_meta result))))
    (throw (tools/tool-error :mcp-invalid-response "MCP tools/call returned an invalid tool result")))
  (select-keys result [:content :structuredContent :isError :_meta]))

(defn- cancel-remote-call! [client session request error]
  (let [session-ended? #(let [snapshot @(:state client)]
                          (or (not (ready-session snapshot))
                              (not= (:generation session) (:generation snapshot))))
        type (:type (ex-data error))
        scope {:deadline-ns (wire/deadline (min 500 (:timeout-ms client)))
               :closed? session-ended?}
        notification (wire/json-rpc-notification
                      "notifications/cancelled"
                      {:requestId (:id request)
                       :reason (if (= :mcp-timeout type) "Request deadline exceeded" "Caller cancelled")})]
    (try
      (future
        (try
          (wire/exchange! client scope session notification ignore-notification! identity)
          (catch Exception _ nil)))
      (catch Exception _ nil))))

(defn call-tool!
  ([client tool-name arguments] (call-tool! client tool-name arguments {}))
  ([client tool-name arguments context]
   (let [tool-name (if (keyword? tool-name) (name tool-name) (str tool-name))
         _ (when-not (valid-tool-name? tool-name)
             (throw (tools/validation-error "Invalid MCP tool name" {})))
         scope (request-scope client context)
         expected-revision (:catalog-revision context)
         session (if (some? expected-revision)
                   (loop []
                     (let [{:keys [revision generation notice]} (ensure-catalog! client scope)
                           snapshot @(:state client)]
                       (cond
                         (not= expected-revision revision)
                         (throw (tools/tool-error :mcp-catalog-stale "MCP tool catalog changed. Reload the catalog before calling this tool."))

                         (and (ready-session snapshot)
                              (= generation (:generation snapshot))
                              (= notice (:notice snapshot)))
                         (:session snapshot)

                         :else (recur))))
                   (ensure-session! client scope))
         request (wire/json-rpc-request
                  "tools/call" {:name tool-name
                                :arguments (or arguments {})})
         dispatched? (atom false)]
     (ensure-tool-capability! session)
     (try
       (exchange! client (assoc scope :on-dispatch! #(reset! dispatched? true)) session request validate-tool-result!)
       (catch Exception error
         (when (and @dispatched? (#{:chat-cancelled :mcp-timeout} (:type (ex-data error))))
           (cancel-remote-call! client session request error))
         (throw (if (and @dispatched? (not= :mcp-session-expired (:type (ex-data error))))
                  (ex-info (.getMessage error) (assoc (ex-data error) :effect-outcome :unknown) error)
                  error)))))))

(defn close-client!
  "Close this client and abort active I/O. Graceful close also attempts session DELETE."
  ([client] (close-client! client true))
  ([client graceful?]
   (let [state (:state client)
         old-state (locking state
                     (let [snapshot @state]
                       (swap! state assoc :status :closed :session nil)
                       snapshot))]
     (when-not (= :closed (:status old-state))
       (doseq [abort! @(:active-requests client)]
         (try (abort!) (catch Exception _ nil)))
       (when-let [session (and graceful? (get old-state :session))]
         (when (:id session)
           (try
             (wire/close-session! client {:deadline-ns (wire/deadline (min 1000 (:timeout-ms client)))} session)
             (catch Exception _ nil)))))
     nil)))
