(ns agent.mcp.wire
  "Bounded MCP Streamable HTTP requests and JSON-RPC decoding."
  (:require
   [agent.runtime.cancel :as cancel]
   [agent.telemetry :as telemetry]
   [agent.tools.core :as tools]
   [cheshire.core :as json]
   [clj-http.client :as http]
   [clj-http.conn-mgr :as conn]
   [clojure.string :as str])
  (:import
   (com.fasterxml.jackson.core JsonProcessingException)
   (java.io BufferedReader ByteArrayInputStream InputStream InputStreamReader Reader StringReader)
   (java.nio.charset CharacterCodingException StandardCharsets)
   (java.util UUID)))

(defn json-rpc-request
  ([method params] (json-rpc-request method params (str (UUID/randomUUID))))
  ([method params id]
   (cond-> {:jsonrpc "2.0" :id id :method method}
     (some? params) (assoc :params params))))

(defn json-rpc-notification [method params]
  (cond-> {:jsonrpc "2.0" :method method}
    (some? params) (assoc :params params)))

(defn deadline [timeout-ms]
  (+ (System/nanoTime) (* 1000000 (long timeout-ms))))

(defn- timeout-error []
  (tools/tool-error :mcp-timeout "MCP request exceeded its deadline"))

(defn check-live! [{:keys [deadline-ns cancellation-token closed?]}]
  (cancel/throw-if-cancelled! cancellation-token)
  (when (and closed? (closed?))
    (throw (tools/tool-error :mcp-client-closed "MCP client is closed")))
  (when-not (pos? (- deadline-ns (System/nanoTime)))
    (throw (timeout-error))))

(defn remaining-ms [{:keys [deadline-ns] :as scope}]
  (check-live! scope)
  (max 1 (quot (+ (- deadline-ns (System/nanoTime)) 999999) 1000000)))

(defn- header-key [key]
  (str/lower-case (name key)))

(defn header-value [response field]
  (some (fn [[key value]] (when (= (header-key field) (header-key key)) value))
        (:headers response)))

(def ^:private transport-headers
  #{"accept" "content-type" "mcp-session-id" "mcp-protocol-version" "mcp-method" "mcp-name"})

(defn application-headers [headers]
  (into {} (remove #(contains? transport-headers (header-key (key %)))) headers))

(defn- request-headers [client session request]
  (let [request-name (or (get-in request [:params :name])
                         (get-in request [:params :uri]))]
    (cond-> (assoc (:headers client) "Accept" "application/json, text/event-stream")
      request (assoc "Content-Type" "application/json" "Mcp-Method" (:method request))
      request-name (assoc "Mcp-Name" (str request-name))
      (:id session) (assoc "Mcp-Session-Id" (:id session))
      (:version session) (assoc "Mcp-Protocol-Version" (:version session)))))

(defn- oversized! [limit]
  (throw (tools/tool-error :mcp-response-too-large "MCP response exceeded its size limit"
                           {:max-response-bytes limit})))

(defn- count-read! [remaining limit read]
  (when (and (pos? read) (neg? (vswap! remaining - read)))
    (oversized! limit))
  read)

(defn- bounded-stream [^InputStream stream limit]
  (let [remaining (volatile! limit)]
    (proxy [InputStream] []
      (read
        ([] (let [byte (.read stream)]
              (when (not= -1 byte) (count-read! remaining limit 1))
              byte))
        ([buffer] (.read ^InputStream this buffer 0 (alength ^bytes buffer)))
        ([buffer start length]
         (count-read! remaining limit
                      (.read stream buffer start (int (min length (inc @remaining))))))))))

(defn- bounded-reader ^BufferedReader [body limit]
  (cond
    (string? body)
    (bounded-reader (ByteArrayInputStream. (.getBytes ^String body StandardCharsets/UTF_8)) limit)

    (instance? InputStream body)
    (BufferedReader. (InputStreamReader. (bounded-stream body limit)
                                         (.newDecoder StandardCharsets/UTF_8)))

    (instance? Reader body)
    (let [remaining (volatile! limit)]
      (BufferedReader.
       (proxy [Reader] []
         (read [buffer start length]
           (count-read! remaining limit
                        (.read ^Reader body buffer start (int (min length (inc @remaining))))))
         (close [] nil))))))

(defn- invalid! [method reason]
  (throw (tools/tool-error :mcp-invalid-response reason {:method method})))

(defn- read-json [method ^Reader reader]
  (try
    (let [values (json/parsed-seq reader true)
          value (first values)]
      (when-not (and (map? value) (nil? (next values)))
        (invalid! method "MCP message must be a single JSON object"))
      value)
    (catch JsonProcessingException _
      (invalid! method "MCP response contains invalid JSON"))
    (catch CharacterCodingException _
      (invalid! method "MCP response contains invalid UTF-8"))))

(defn- response-id? [request message]
  (and (not (contains? message :method))
       (contains? message :id)
       (= (:id request) (:id message))))

(defn- read-sse [scope request ^BufferedReader reader notify!]
  (let [method (:method request)]
    (loop [data []]
      (check-live! scope)
      (let [line (.readLine reader)]
        (cond
          (or (nil? line) (empty? line))
          (let [payload (str/join "\n" data)
                message (when-not (str/blank? payload)
                          (read-json method (StringReader. payload)))]
            (when message (notify! message))
            (if (and message (response-id? request message))
              message
              (when (some? line) (recur []))))

          (str/starts-with? line "data:")
          (recur (conj data (str/replace-first (subs line 5) #"^ " "")))

          :else (recur data))))))

(defn- rpc-value [request message]
  (let [method (:method request)]
    (when-not (response-id? request message)
      (invalid! method "MCP response ID does not match the request"))
    (when-not (and (= "2.0" (:jsonrpc message))
                   (not= (contains? message :result) (contains? message :error)))
      (invalid! method "MCP response must contain one result or error"))
    (if (contains? message :error)
      (let [{:keys [code message] :as error} (:error message)]
        (when-not (and (map? error) (integer? code) (string? message))
          (invalid! method "MCP response has an invalid JSON-RPC error"))
        (throw (tools/tool-error :mcp-json-rpc-error "MCP server returned a JSON-RPC error"
                                 {:method method :code code})))
      (:result message))))

(defn- decode-response [scope max-bytes request response notify!]
  (let [method (:method request)
        status (:status response 0)]
    (when-not (<= 200 status 299)
      (throw (tools/tool-error :mcp-http-error "MCP HTTP request failed"
                               {:status status :method method})))
    (if (contains? request :id)
      (let [content-type (some-> (header-value response "Content-Type") str/lower-case
                                 (str/split #";" 2) first str/trim)
            reader (bounded-reader (:body response) max-bytes)]
        (when-not reader
          (invalid! method "MCP response has no message body"))
        (rpc-value request
                   (case content-type
                     "application/json" (read-json method reader)
                     "text/event-stream" (try
                                           (read-sse scope request reader notify!)
                                           (catch CharacterCodingException _
                                             (invalid! method "MCP response contains invalid UTF-8")))
                     (invalid! method "MCP response has an unsupported Content-Type"))))
      (do
        (when-not (= 202 status)
          (invalid! method "MCP notification requires HTTP 202 Accepted"))
        (when-let [reader (bounded-reader (:body response) max-bytes)]
          (when (not= -1 (.read reader))
            (invalid! method "MCP notification response must have an empty body")))))))

(defn- report! [client method started result error]
  (try
    (telemetry/record-mcp-call!
     (:telemetry client)
     {:server-name (:server-name client)
      :method method
      :duration-ms (/ (double (- (System/nanoTime) started)) 1000000)
      :success? (and (nil? error)
                     (not (and (= "tools/call" method) (true? (:isError result)))))
      :error-type (when error (:type (ex-data error)))})
    (catch Exception _ nil)))

(defn- close-stream! [body]
  (when (instance? java.io.Closeable body)
    (try (.close ^java.io.Closeable body)
         (catch Exception _ nil))))

(defn- await-response! [scope outcome]
  (loop []
    (let [wait-ms (min 20 (remaining-ms scope))]
      (if-let [{:keys [result error]} (deref outcome wait-ms nil)]
        (do (check-live! scope)
            (if error (throw error) result))
        (recur)))))

(defn- with-request! [client scope session request consume!]
  (let [timeout (remaining-ms scope)
        manager (conn/make-reusable-conn-manager {:threads 1})
        abort! #(try (conn/shutdown-manager manager) (catch Exception _ nil))
        active (:active-requests client)
        options {:headers (request-headers client session request)
                 :socket-timeout timeout
                 :connection-timeout timeout
                 :connection-manager manager
                 :redirect-strategy :none
                 :retry-handler (fn [_ _ _] false)
                 :throw-exceptions false
                 :as :stream}
        outcome (promise)
        worker (volatile! nil)]
    (swap! active conj abort!)
    (try
      (vreset!
       worker
       (future
         (try
           (let [url (:endpoint-url client)
                 options* (cond-> options request (assoc :body (json/generate-string request)))]
             (check-live! scope)
             (when-let [on-dispatch! (:on-dispatch! scope)]
               (on-dispatch!))
             (let [{:keys [body] :as response} (if request
                                                (http/post url options*)
                                                (http/delete url options*))]
               (deliver outcome
                        {:result (try (consume! response)
                                      (finally
                                        ;; Close the connection first so an incomplete entity does not drain its stream.
                                        (abort!)
                                        (close-stream! body)))})))
           (catch Throwable error (deliver outcome {:error error})))))
      (await-response! scope outcome)
      (catch Exception error
        (check-live! scope)
        (cond
          (instance? java.net.SocketTimeoutException error) (throw (timeout-error))
          (ex-data error) (if (contains? #{:mcp-invalid-response :mcp-response-too-large
                                           :mcp-json-rpc-error :mcp-http-error
                                           :mcp-unsupported-protocol :mcp-client-closed
                                           :mcp-timeout :chat-cancelled}
                                         (:type (ex-data error)))
                            (throw error)
                            (throw (tools/tool-error :mcp-transport-error "MCP transport request failed")))
          (instance? InterruptedException error) (throw error)
          :else (throw (tools/tool-error :mcp-transport-error "MCP transport request failed"))))
      (finally
        (abort!)
        (when @worker (future-cancel @worker))
        (swap! active disj abort!)))))

(defn- observed [client method f]
  (let [started (System/nanoTime)]
    (try
      (let [[_ result :as value] (f)]
        (report! client method started result nil)
        value)
      (catch Exception error
        (report! client method started nil error)
        (throw error)))))

(defn exchange! [client scope session request notify! validate!]
  (observed client (:method request)
    #(with-request! client scope session request
       (fn [response]
         (let [result (decode-response scope (:max-response-bytes client) request response notify!)]
           [response (validate! result)])))))

(defn close-session! [client scope session]
  (observed client "session/close"
    #(with-request! client scope session nil
       (fn [{:keys [status]}]
         (when-not (or (<= 200 status 299) (#{404 405} status))
           (throw (tools/tool-error :mcp-http-error "MCP session close failed" {:status status})))
         nil))))
