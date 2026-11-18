(ns agent.mcp.core
  "MCP Streamable HTTP integration. Creates JSON-RPC clients, lists remote MCP
   tools, adapts their schemas into Iris tools, executes calls, and records
   telemetry for remote tool latency/failures."
  (:require
   [agent.telemetry :as telemetry]
   [agent.tools.core :as tools]
   [cheshire.core :as json]
   [clj-http.client :as http]
   [clojure.string :as str])
  (:import
   (java.io BufferedReader InputStream InputStreamReader Reader StringReader)
   (java.net URI)
   (java.nio.charset StandardCharsets)
   (java.util UUID)))

(def default-protocol-version "2025-06-18")
(def ^:private max-catalog-pages 100)
(def ^:private max-catalog-tools 2048)

(defn- random-id [] (str (UUID/randomUUID)))

(defn- valid-http-uri? [endpoint-url]
  (try
    (let [uri (URI. endpoint-url)
          scheme (some-> (.getScheme uri) str/lower-case)]
      (and (#{"http" "https"} scheme)
           (some? (.getHost uri))))
    (catch Exception _
      false)))

(defn- validate-endpoint-url! [endpoint-url]
  (when-not (and (string? endpoint-url)
                 (not (str/blank? endpoint-url))
                 (valid-http-uri? endpoint-url))
    (throw (ex-info "MCP endpoint-url must be an absolute http(s) URL"
                    {:type :invalid-mcp-endpoint
                     :endpoint-url endpoint-url}))))

(defn create-http-client
  [{:keys [endpoint-url headers protocol-version client-info capabilities timeout-ms telemetry]
    :or {protocol-version default-protocol-version
         client-info {:name "iris" :version "0.1.0"}
         capabilities {}
         timeout-ms 30000}}]
  (validate-endpoint-url! endpoint-url)
  {:transport :streamable-http
   :endpoint-url endpoint-url
   :headers (or headers {})
   :protocol-version protocol-version
   :client-info client-info
   :capabilities capabilities
   :timeout-ms timeout-ms
   :session-id nil
   :catalog-revision (atom 0)
   :telemetry telemetry})

(defn- header-value [response header-name]
  (let [target (str/lower-case header-name)]
    (some (fn [[k v]]
            (when (= target (str/lower-case (name k))) v))
          (:headers response))))

(defn- mcp-name [request]
  (or (get-in request [:params :name])
      (get-in request [:params :uri])))

(defn- request-headers [client request]
  (cond-> (merge {"Content-Type" "application/json"
                  "Accept" "application/json, text/event-stream"
                  "Mcp-Method" (:method request)}
                 (:headers client))
    (:session-id client) (assoc "Mcp-Session-Id" (:session-id client))
    (:negotiated-protocol-version client) (assoc "Mcp-Protocol-Version" (:negotiated-protocol-version client))
    (mcp-name request) (assoc "Mcp-Name" (str (mcp-name request)))))

(defn json-rpc-request
  ([method params] (json-rpc-request method params (random-id)))
  ([method params id]
   (cond-> {:jsonrpc "2.0"
            :id id
            :method method}
     (some? params) (assoc :params params))))

(defn json-rpc-notification
  [method params]
  (cond-> {:jsonrpc "2.0"
           :method method}
    (some? params) (assoc :params params)))

(defn- invalid-response! [request reason details]
  (throw (tools/tool-error :mcp-invalid-response reason
                           (assoc details :method (:method request) :request-id (:id request)))))

(defn- response-reader ^BufferedReader [body]
  (cond
    (instance? BufferedReader body) body
    (instance? Reader body) (BufferedReader. body)
    (instance? InputStream body) (BufferedReader. (InputStreamReader. body StandardCharsets/UTF_8))
    (string? body) (BufferedReader. (StringReader. body))))

(defn- catalog-notification! [client body]
  (when (and (= "2.0" (:jsonrpc body))
             (= "notifications/tools/list_changed" (:method body))
             (not (contains? body :id)))
    (when-let [revision (:catalog-revision client)]
      (swap! revision inc))))

(defn- response-id? [request body]
  (and (map? body) (not (contains? body :method))
       (= (:id request) (:id body))
       (or (contains? body :id) (not (contains? request :id)))))

(defn- parse-sse-response [client request ^BufferedReader reader]
  (loop [data []]
    (let [line (.readLine reader)]
      (cond
        (or (nil? line) (empty? line))
        (let [body (when (seq data) (json/parse-string (str/join "\n" data) true))]
          (catalog-notification! client body)
          (if (response-id? request body)
            body
            (when (some? line) (recur []))))

        (str/starts-with? line "data:")
        (recur (conj data (str/replace-first (subs line 5) #"^ " "")))

        :else (recur data)))))

(defn- parse-response-body [client request response reader]
  (let [content-type (or (header-value response "Content-Type") "")]
    (try
      (cond
        (and reader (str/includes? (str/lower-case content-type) "text/event-stream"))
        (parse-sse-response client request reader)

        reader (json/parse-stream reader true)

        (map? (:body response)) (:body response))
      (catch com.fasterxml.jackson.core.JsonProcessingException e
        (invalid-response! request "MCP response contains invalid JSON" {:cause (.getMessage e)})))))

(defn- response->result! [client request response]
  (with-open [reader (response-reader (:body response))]
    (when-not (<= 200 (:status response 0) 299)
      (let [prefix (char-array 8192)
            n (if reader (.read reader prefix) -1)]
        (throw (tools/tool-error :mcp-http-error "MCP HTTP request failed"
                                 {:status (:status response)
                                  :method (:method request)
                                  :body (when (pos? n) (String. prefix 0 n))}))))
    (let [body (when-not (= 202 (:status response)) (parse-response-body client request response reader))]
      (when (or body (contains? request :id))
        (when-not (response-id? request body)
          (invalid-response! request "MCP response ID does not match the request" {:response-id (:id body)}))
        (when-not (and (= "2.0" (:jsonrpc body))
                       (not= (contains? body :result) (contains? body :error)))
          (invalid-response! request "MCP response must contain one result or error" {}))
        (when-let [error (:error body)]
          (throw (tools/tool-error :mcp-json-rpc-error (or (:message error) "MCP JSON-RPC error")
                                   {:method (:method request) :error error})))
        (:result body)))))

(defn- post-request! [client request]
  (http/post (:endpoint-url client)
             {:headers (request-headers client request)
              :body (json/generate-string request)
              :socket-timeout (:timeout-ms client)
              :connection-timeout (:timeout-ms client)
              :throw-exceptions false
              :as :stream}))

(defn- with-mcp-telemetry [client request f]
  (let [start-ns (System/nanoTime)
        record! (fn [attrs]
                  (telemetry/record-mcp-call!
                   (:telemetry client)
                   (merge {:server-url (:endpoint-url client)
                           :method (:method request)
                           :duration-ms (/ (double (- (System/nanoTime) start-ns)) 1000000.0)}
                          attrs)))]
    (try
      (let [result (f)]
        (record! {:success? (not (and (= "tools/call" (:method request)) (true? (:isError result))))})
        result)
      (catch Exception e
        (record! {:success? false :error e})
        (throw e)))))

(defn rpc!
  [client request]
  (with-mcp-telemetry client request
    #(response->result! client request (post-request! client request))))

(defn initialize!
  [client]
  (let [request (json-rpc-request
                 "initialize"
                 {:protocolVersion (:protocol-version client)
                  :capabilities (:capabilities client)
                  :clientInfo (:client-info client)})
        [response result] (with-mcp-telemetry client request
                            (fn []
                              (let [response (post-request! client request)]
                                [response (response->result! client request response)])))
        client* (assoc client
                       :server-info (:serverInfo result)
                       :server-capabilities (:capabilities result)
                       :negotiated-protocol-version (:protocolVersion result)
                       :session-id (header-value response "Mcp-Session-Id"))]
    (try
      (rpc! client* (json-rpc-notification "notifications/initialized" nil))
      client*
      (catch Exception e
        (assoc client* :initialized-notification-error
               (cond-> {:message (.getMessage e)}
                 (ex-data e) (merge (ex-data e))))))))

(defn list-tools!
  [client]
  (loop [cursor nil seen #{} catalog [] pages 0]
    (let [request (json-rpc-request "tools/list" (cond-> {} cursor (assoc :cursor cursor)))]
      (when (>= pages max-catalog-pages)
        (throw (tools/tool-error :mcp-catalog-limit "MCP tool catalog exceeds the page limit"
                                 {:max-pages max-catalog-pages})))
      (let [{page :tools next-cursor :nextCursor} (rpc! client request)]
        (when-not (and (vector? page)
                       (every? #(and (map? %) (string? (:name %)) (not (str/blank? (:name %)))) page))
          (invalid-response! request "MCP tools/list returned invalid entries" {}))
        (when (> (+ (count catalog) (count page)) max-catalog-tools)
          (throw (tools/tool-error :mcp-catalog-limit "MCP tool catalog exceeds the entry limit"
                                   {:max-tools max-catalog-tools})))
        (when-not (or (nil? next-cursor) (string? next-cursor))
          (invalid-response! request "MCP tools/list returned an invalid cursor" {}))
        (when (contains? seen next-cursor)
          (invalid-response! request "MCP tools/list repeated a pagination cursor" {}))
        (let [catalog* (into catalog page)]
          (if (seq next-cursor)
            (recur next-cursor (conj seen next-cursor) catalog* (inc pages))
            catalog*))))))

(defn call-tool!
  [client tool-name arguments]
  (rpc! client (json-rpc-request "tools/call"
                                 {:name (if (keyword? tool-name) (name tool-name) (str tool-name))
                                  :arguments (or arguments {})})))

(defn tool-description->mcp
  [description]
  {:name (name (:name description))
   :description (:description description)
   :inputSchema (:input-schema description)})

(declare json-schema->malli)

(defn- nullable-type? [type]
  (and (coll? type) (some #{"null"} type)))

(defn- type-name [type]
  (if (keyword? type) (name type) type))

(defn- non-null-types [type]
  (if (coll? type)
    (remove #{"null"} (map type-name type))
    [(type-name type)]))

(defn- json-schema-type [schema]
  (let [type (:type schema)]
    (if (coll? type)
      (map type-name type)
      (or (type-name type)
          (cond
            (:properties schema) "object"
            (:items schema) "array"
            (:enum schema) "string"
            :else nil)))))

(defn- json-schema-object->malli [schema]
  (let [required (set (map name (:required schema)))
        properties (:properties schema)
        entries (mapv (fn [[property child-schema]]
                        (let [property-name (name property)
                              property-key (keyword property-name)
                              optional? (not (contains? required property-name))]
                          (if optional?
                            [property-key {:optional true} (json-schema->malli child-schema)]
                            [property-key (json-schema->malli child-schema)])))
                      properties)
        props (cond-> {}
                (false? (:additionalProperties schema))
                (assoc :closed true))]
    (if (seq entries)
      (into [:map props] entries)
      (if (:closed props)
        [:map props]
        [:map-of :any :any]))))

(defn- json-schema-array->malli [schema]
  [:vector (json-schema->malli (or (:items schema) {}))])

(defn- json-schema-type->malli [schema type]
  (case type
    "null" :nil
    "string" :string
    "integer" :int
    "number" number?
    "boolean" :boolean
    "array" (json-schema-array->malli schema)
    "object" (json-schema-object->malli schema)
    :any))

(defn- json-schema-union->malli [schema types]
  (let [schemas (mapv #(json-schema-type->malli schema %) types)]
    (case (count schemas)
      0 :any
      1 (first schemas)
      (into [:or] schemas))))

(defn- json-schema->malli [schema]
  (let [schema (or schema {})
        type (json-schema-type schema)
        malli-schema (cond
                       (contains? schema :const) [:= (:const schema)]
                       (contains? schema :enum) (into [:enum] (:enum schema))
                       (seq (:anyOf schema)) (into [:or] (map json-schema->malli (:anyOf schema)))
                       (seq (:oneOf schema)) (into [:or] (map json-schema->malli (:oneOf schema)))
                       (coll? type) (json-schema-union->malli schema (non-null-types type))
                       :else (json-schema-type->malli schema type))]
    (if (nullable-type? type)
      [:maybe malli-schema]
      malli-schema)))

(defn mcp-tool->description
  [mcp-tool & {:keys [name-prefix required-permissions]}]
  (let [input-schema (or (:inputSchema mcp-tool)
                         (:input_schema mcp-tool))
        malli-schema (if input-schema
                       (json-schema->malli input-schema)
                       [:map-of :any :any])]
    (tools/create-tool-description
     (keyword (str (or name-prefix "") (:name mcp-tool)))
     (:description mcp-tool)
     :category :mcp
     :input-schema malli-schema
     :required-permissions (or required-permissions #{:mcp-call})
     :source :mcp
     :source-details {:remote-name (:name mcp-tool)
                      :input-schema input-schema})))

(defn create-remote-tool
  [client mcp-tool & opts]
  (let [description (apply mcp-tool->description mcp-tool opts)
        remote-name (:name mcp-tool)
        revision (:catalog-revision client)
        expected-revision (or (:catalog-snapshot client) (some-> revision deref))
        current? #(= expected-revision (some-> revision deref))]
    (tools/create-tool
     {:description description
      :execute-fn (fn [input _context]
                    (when-not (current?)
                      (throw (tools/tool-error :mcp-catalog-stale "MCP tool catalog changed. Reload the catalog before calling this tool."
                                               {:remote-name remote-name})))
                    (call-tool! client remote-name input))
      :health-fn (fn [] {:healthy (current?)
                         :details {:transport (:transport client)
                                   :endpoint-url (:endpoint-url client)
                                   :remote-name remote-name}})})))

(defn register-remote-tools!
  [registry client & opts]
  (let [revision (some-> (:catalog-revision client) deref)
        catalog (list-tools! client)
        _ (when (not= revision (some-> (:catalog-revision client) deref))
            (throw (tools/tool-error :mcp-catalog-stale "MCP tool catalog changed during discovery" {})))
        client* (assoc client :catalog-snapshot revision)
        remote-tools (mapv #(apply create-remote-tool client* % opts) catalog)
        names (mapv (comp :name tools/describe) remote-tools)
        duplicate-name (first (keep (fn [[tool-name count]]
                                      (when (> count 1) tool-name))
                                    (frequencies names)))
        existing-name (first (filter #(tools/get-tool registry %) names))]
    (when duplicate-name
      (throw (ex-info "MCP server returned duplicate tool names"
                      {:type :mcp-tool-name-collision
                       :tool-name duplicate-name})))
    (when existing-name
      (throw (ex-info "MCP remote tool would overwrite an existing tool"
                      {:type :mcp-tool-name-collision
                       :tool-name existing-name})))
    (reduce tools/register-tool registry remote-tools)))

(defn agent-envelope
  [{:keys [id from-address to-address message-type content metadata]}]
  {:jsonrpc "2.0"
   :id (or id (random-id))
   :method "agents/message"
   :params {:from from-address
            :to to-address
            :messageType (or message-type "request")
            :content content
            :metadata (or metadata {})}})
