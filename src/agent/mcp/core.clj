(ns agent.mcp.core
  "MCP Streamable HTTP client and Iris tool adapter."
  (:require
   [agent.mcp.result :as result]
   [agent.mcp.schema :as schema]
   [agent.mcp.transport :as transport]
   [agent.security :as security]
   [agent.tools.core :as tools]
   [clojure.string :as str])
  (:import
   (java.util UUID)))

(def default-protocol-version transport/default-protocol-version)
(def create-http-client transport/create-http-client)
(def json-rpc-request transport/json-rpc-request)
(def json-rpc-notification transport/json-rpc-notification)
(def rpc! transport/rpc!)
(def initialize! transport/initialize!)
(def list-tools! transport/list-tools!)
(def call-tool! transport/call-tool!)
(def client-status transport/client-status)
(def close-client! transport/close-client!)
(def catalog-current? transport/catalog-current?)
(def catalog-revision transport/catalog-revision)
(def tool-catalog! transport/tool-catalog!)

(defn- random-id [] (str (UUID/randomUUID)))

(defn tool-description->mcp
  [description]
  {:name (name (:name description))
   :description (:description description)
   :inputSchema (:input-schema description)})

(defn- object-schema! [schema]
  (when-not (and (map? schema) (= "object" (:type schema)))
    (throw (tools/tool-error :mcp-invalid-schema "MCP tool schema must describe a JSON object")))
  schema)

(defn- input-schema [mcp-tool]
  (object-schema! (cond
                    (contains? mcp-tool :inputSchema) (:inputSchema mcp-tool)
                    (contains? mcp-tool :input_schema) (:input_schema mcp-tool)
                    :else {:type "object"})))

(defn- local-name [prefix remote-name]
  (let [original (str prefix remote-name)
        clean (str/replace original #"[^a-zA-Z0-9_-]" "_")]
    (keyword (if (> (count clean) 64)
               (str (subs clean 0 51) "-" (subs (security/sha256-hex original) 0 12))
               clean))))

(defn mcp-tool->description
  [mcp-tool & {:keys [name-prefix required-permissions tool-policy]}]
  (let [remote-name (:name mcp-tool)
        {:keys [operation bundles magi?]} (get tool-policy remote-name)
        read? (= :read operation)]
    (tools/create-tool-description
     (local-name name-prefix remote-name)
     (:description mcp-tool)
     :category :mcp
     :input-schema [:map-of :any :any]
     :wire-input-schema (input-schema mcp-tool)
     :required-permissions (or required-permissions #{:mcp-call})
     :operation (if read? :read :act)
     :sensitive (not read?)
     :source :mcp
     :source-details (cond-> {:remote-name remote-name}
                       (seq bundles) (assoc :bundles (set bundles))
                       (and read? (true? magi?)) (assoc :magi? true)
                       (:annotations mcp-tool) (assoc :annotations (:annotations mcp-tool))
                       (contains? mcp-tool :outputSchema)
                       (assoc :output-schema (object-schema! (:outputSchema mcp-tool)))))))

(defn- check-output! [validate value]
  (when (and validate (not (true? (:isError value)))
             (not (try
                    (and (contains? value :structuredContent)
                         (empty? (validate (:structuredContent value))))
                    (catch Exception _ false))))
    (throw (tools/tool-error :mcp-invalid-response "MCP result failed output schema validation"
                             {:effect-outcome :unknown}))))

(defn create-remote-tool
  [client mcp-tool & opts]
  (let [descriptor (apply mcp-tool->description mcp-tool opts)
        contract (security/sha256-hex
                  (security/canonical-wire-json
                   [(select-keys client [:endpoint-url :headers :protocol-version])
                    (-> (select-keys descriptor [:input-schema :operation :required-permissions])
                        (update :required-permissions sort))
                    (-> (select-keys (:source-details descriptor) [:remote-name :output-schema :bundles :magi?])
                        (update :bundles sort))]))
        description (assoc descriptor :mcp-contract contract)
        remote-name (:name mcp-tool)
        expected-revision (or (:catalog-snapshot client) (catalog-revision client))
        validate-input (schema/compile-validator (:input-schema description))
        validate-output (some-> (get-in description [:source-details :output-schema])
                                schema/compile-validator)]
    (tools/create-tool
     {:description description
      :coerce-fn identity
      :validate-fn (fn [input]
                     (let [errors (validate-input input)]
                       (when (seq errors)
                         (throw (tools/validation-error
                                 (str "input failed schema validation. " (str/join " | " (map :message errors)))
                                 {:errors errors})))
                       input))
      :execute-fn (fn [input context]
                    (try
                      (let [value (call-tool! client remote-name input
                                              (assoc context :catalog-revision expected-revision))]
                        (check-output! validate-output value)
                        (result/wrap value))
                      (catch clojure.lang.ExceptionInfo error
                        (if (and (= :act (:operation description))
                                 (= :unknown (:effect-outcome (ex-data error))))
                          (throw (ex-info (str (.getMessage error)
                                               ". Check remote state before repeating this action.")
                                          (ex-data error) error))
                          (throw error)))))
      :health-fn (fn []
                   (let [status (client-status client)]
                     (assoc status :transport (:transport client)
                                   :healthy (and (:healthy status)
                                                 (= expected-revision (:catalog-revision status))))))})))

(defn remote-tool-catalog!
  [client & {:keys [previous] :as opts}]
  (let [{:keys [revision] catalog :tools} (tool-catalog! client)]
    (if (= revision (:revision previous))
      previous
      (let [client* (assoc client :catalog-snapshot revision)
            remote-tools (mapv #(create-remote-tool client* % opts) catalog)
            by-name (into {} (map (juxt (comp :name tools/describe) identity)) remote-tools)]
        (when-not (= (count remote-tools) (count by-name))
          (throw (tools/tool-error :mcp-tool-name-collision "MCP server returned duplicate tool names")))
        {:revision revision :tools by-name}))))

(defn register-remote-tools!
  [registry client & opts]
  (let [{remote-tools :tools} (apply remote-tool-catalog! client opts)]
    (when-let [existing (first (filter #(tools/get-tool registry %) (keys remote-tools)))]
      (throw (tools/tool-error :mcp-tool-name-collision "MCP remote tool would overwrite an existing tool"
                               {:tool-name existing})))
    (reduce tools/register-tool registry (vals remote-tools))))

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
