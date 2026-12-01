(ns agent.mcp.core-test
  (:require
   [agent.config :as config]
   [agent.llm.messages :as llm-messages]
   [agent.mcp.core :as mcp]
   [agent.runtime.messages :as messages]
   [agent.runtime.tools :as runtime-tools]
   [agent.telemetry :as telemetry]
   [agent.tools.core :as tools]
   [agent.tools.service :as tool-service]
   [cheshire.core :as json]
   [clj-http.client :as http]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]])
  (:import
   (java.io ByteArrayInputStream)
   (java.net InetSocketAddress)
   (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)))

(deftest streamable-http-initialize-and-call-tool-test
  (let [calls (atom [])
        client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
                                (swap! calls conj {:headers (:headers request)
                                                   :body body})
                                (case (:method body)
                                  "initialize"
                                  {:status 200
                                   :headers {"Content-Type" "application/json"
                                             "Mcp-Session-Id" "session-1"}
                                   :body (json/generate-string
                                          {:jsonrpc "2.0"
                                           :id (:id body)
                                           :result {:protocolVersion mcp/default-protocol-version
                                                    :capabilities {:tools {}}
                                                    :serverInfo {:name "remote" :version "1"}}})}

                                  "notifications/initialized"
                                  {:status 202 :headers {} :body ""}

                                  "tools/call"
                                  {:status 200
                                   :headers {"Content-Type" "application/json"}
                                   :body (json/generate-string
                                          {:jsonrpc "2.0"
                                           :id (:id body)
                                           :result {:content [{:type "text" :text "ok"}]}})})))]
      (let [client* (mcp/initialize! client)
            result (mcp/call-tool! client* "echo" {:message "hi"})]
        (is (= "session-1" (:session-id client*)))
        (is (= {:content [{:type "text" :text "ok"}]} result))
        (is (= "tools/call" (get-in (last @calls) [:headers "Mcp-Method"])))
        (is (= "echo" (get-in (last @calls) [:headers "Mcp-Name"])))
        (is (= "session-1" (get-in (last @calls) [:headers "Mcp-Session-Id"])))))))

(deftest create-http-client-validates-endpoint-url-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                        #"absolute HTTP\(S\) URL"
                        (mcp/create-http-client {:endpoint-url nil})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                        #"absolute HTTP\(S\) URL"
                        (mcp/create-http-client {:endpoint-url "file:///tmp/mcp"})))
  (is (= "https://mcp.example/mcp"
         (:endpoint-url (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})))))

(defn- error-data [operation]
  (try (operation)
       (catch clojure.lang.ExceptionInfo e (ex-data e))))

(defn- rpc-response [request result]
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (json/generate-string {:jsonrpc "2.0" :id (:id request) :result result})})

(defn- initialization-response
  ([request] (initialization-response request mcp/default-protocol-version {:tools {}} "session-1"))
  ([request version capabilities session]
   (cond-> (rpc-response request {:protocolVersion version
                                  :capabilities capabilities
                                  :serverInfo {:name "remote" :version "1"}})
     session (assoc-in [:headers "Mcp-Session-Id"] session))))

(defn- request-body [request]
  (json/parse-string (:body request) true))

(defn- answer [request handlers]
  (let [body (request-body request)]
    (case (:method body)
      "initialize" (if-let [f (get handlers "initialize")]
                     (f body)
                     (initialization-response body))
      "notifications/initialized" (if-let [f (get handlers "notifications/initialized")]
                                    (f body)
                                    {:status 202 :headers {} :body ""})
      ((get handlers (:method body)) body))))

(deftest streamable-http-refuses-failed-initialized-notification
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        closed (atom [])]
    (with-redefs [http/post (fn [_ request]
                              (answer request {"notifications/initialized" (constantly {:status 400 :body "private failure"})}))
                  http/delete (fn [_ request]
                                (swap! closed conj (:headers request))
                                {:status 405})]
      (is (= {:type :mcp-http-error :status 400 :method "notifications/initialized"}
             (error-data #(mcp/initialize! client))))
      (is (= ["session-1"] (mapv #(get % "Mcp-Session-Id") @closed))))))

(deftest mcp-tool-adapter-round-trips-local-descriptor-test
  (let [description (tools/create-tool-description
                     :echo
                     "Echo"
                     :input-schema [:map [:message :string]])
        mcp-tool (mcp/tool-description->mcp description)]
    (is (= "echo" (:name mcp-tool)))
    (is (= (:input-schema description) (:inputSchema mcp-tool)))))

(deftest streamable-http-parses-sse-response-test
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
                                {:status 200
                                 :headers {"Content-Type" "text/event-stream"}
                                 :body (str "event: message\n"
                                            "data:" (json/generate-string
                                                     {:jsonrpc "2.0"
                                                      :id (:id body)
                                                      :result {:ok true}})
                                            "\n\n")}))]
      (is (= {:ok true}
             (mcp/rpc! client (mcp/json-rpc-request "ping" {})))))))

(defn- fake-mcp-server [calls remote-tools]
  (fn [_ request]
    (swap! calls conj (request-body request))
    (answer request {"tools/list" #(rpc-response % {:tools remote-tools})
                     "tools/call" #(rpc-response % {:content [{:type "text" :text "remote-ok"}]})})))

(def ^:private remote-echo-tool
  {:name "remote_echo"
   :description "Remote echo"
   :inputSchema {:type "object"
                 :properties {:message {:type "string"}}
                 :required ["message"]}})

(deftest remote-mcp-tool-registers-and-executes
  (let [calls (atom [])
        client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (with-redefs [http/post (fake-mcp-server calls [remote-echo-tool])]
      (let [registry (mcp/register-remote-tools! (tools/create-registry) client
                                                 :tool-policy {"remote_echo" {:operation :read}})
            context {:permissions #{:mcp-call}}]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"input failed schema validation"
                              (tools/execute-tool registry :remote_echo {:message 1} context)))
        (is (= {:content [{:type "text" :text "remote-ok"}]}
               (tools/execute-tool registry :remote_echo {:message "hi"} context)))
        (is (= ["initialize" "notifications/initialized" "tools/list" "tools/call"]
               (mapv :method @calls)))))))

(deftest initialize-records-telemetry-test
  (let [calls (atom [])
        collector (telemetry/create-collector)
        client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"
                                        :telemetry collector})]
    (with-redefs [http/post (fake-mcp-server calls [])]
      (mcp/initialize! client)
      ;; initialize + notifications/initialized
      (is (= 2 (get-in @(:state collector) [:mcp :calls])))
      (is (zero? (get-in @(:state collector) [:mcp :errors] 0))))))

(deftest tool-registry-registers-mcp-tools-alongside-builtins-test
  (let [calls (atom [])]
    (with-redefs [http/post (fake-mcp-server calls [remote-echo-tool])]
      (let [registry (tool-service/create-tool-registry
                      {:cfg {:mcp {:enabled true
                                   :servers [{:name "remote"
                                              :url "https://mcp.example/mcp"}]}}})
            tool-names (set (map :name (tools/list-tools registry)))]
        (is (contains? tool-names :remote__remote_echo))
        (is (contains? tool-names :http))
        (is (= ["initialize" "notifications/initialized" "tools/list"]
               (mapv :method @calls)))))))

(deftest tool-registry-mcp-tool-executes-remote-call-test
  (let [calls (atom [])]
    (with-redefs [http/post (fake-mcp-server calls [remote-echo-tool])]
      (let [registry (tool-service/create-tool-registry
                      {:cfg {:mcp {:enabled true
                                   :servers [{:name "remote"
                                              :url "https://mcp.example/mcp"
                                              :tool-policy {"remote_echo" {:operation :read}}}]}}})
            result (tools/execute-tool registry
                                       :remote__remote_echo
                                       {:message "hi"}
                                       {:permissions #{:mcp-call}})]
        (is (= {:content [{:type "text" :text "remote-ok"}]} result))
        (is (= "tools/call" (:method (last @calls))))
        (is (= {:name "remote_echo" :arguments {:message "hi"}}
               (:params (last @calls))))))))

(deftest tool-registry-skips-unreachable-mcp-server-test
  (let [events (atom [])]
    (with-redefs [http/post (fn [_ _]
                              (throw (java.net.ConnectException. "connection refused")))]
      (let [registry (tool-service/create-tool-registry
                      {:cfg {:mcp {:enabled true
                                   :servers [{:name "down"
                                              :url "https://down.example/mcp"}]}}
                       :event-sink #(swap! events conj %)})
            descriptions (tools/list-tools registry)]
        (is (contains? (set (map :name descriptions)) :http))
        (is (not-any? #(= :mcp (:source %)) descriptions))
        (is (some #(= :mcp-server-skipped (:event-type %)) @events))))))

(deftest tool-registry-continues-past-failing-mcp-server-test
  (let [calls (atom [])
        healthy (fake-mcp-server calls [remote-echo-tool])]
    (with-redefs [http/post (fn [url request]
                              (if (str/includes? (str url) "healthy")
                                (healthy url request)
                                (throw (java.net.ConnectException. "connection refused"))))]
      (let [registry (tool-service/create-tool-registry
                      {:cfg {:mcp {:enabled true
                                   :servers [{:name "down"
                                              :url "https://down.example/mcp"}
                                             {:name "healthy"
                                              :url "https://healthy.example/mcp"}]}}})
            tool-names (set (map :name (tools/list-tools registry)))]
        (is (contains? tool-names :healthy__remote_echo))
        (is (contains? tool-names :http))
        (is (not-any? #(str/starts-with? (name %) "down__") tool-names))))))

(deftest tool-registry-makes-no-mcp-calls-when-disabled-test
  (let [calls (atom 0)]
    (with-redefs [http/post (fn [& _]
                              (swap! calls inc)
                              (throw (ex-info "unexpected HTTP call" {})))]
      (let [registry (tool-service/create-tool-registry
                      {:cfg (get config/default-config :tools)})]
        (is (= {:enabled false :servers []}
               (get-in config/default-config [:tools :mcp])))
        (is (zero? @calls))
        (is (not-any? #(= :mcp (:source %)) (tools/list-tools registry)))))))

(deftest register-remote-tools-rejects-name-collisions-test
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        local-tool (tools/create-tool
                    {:description (tools/create-tool-description
                                   :remote_echo
                                   "Local echo"
                                   :input-schema [:map])
                     :execute-fn (fn [_ _] {:local true})})
        registry (tools/register-tool (tools/create-registry) local-tool)]
    (with-redefs [http/post (fake-mcp-server (atom []) [remote-echo-tool])]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"would overwrite"
                            (mcp/register-remote-tools! registry client))))))

(deftest streamable-response-id-correlation-closes-stream
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        closed? (atom false)
        request (mcp/json-rpc-request "ping" {} "current")
        response (str ": comment\n\n"
                      "data: {\"jsonrpc\":\"2.0\",\"id\":\"prior\",\"result\":{\"wrong\":true}}\n\n"
                      "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n"
                      "data: {\"jsonrpc\":\"2.0\",\n"
                      "data: \"id\":\"current\",\"result\":{\"ok\":true}}\n\n")
        body (proxy [java.io.ByteArrayInputStream] [(.getBytes response "UTF-8")]
               (close [] (reset! closed? true)))]
    (with-redefs [http/post (fn [_ _] {:status 200 :headers {"Content-Type" "text/event-stream"} :body body})]
      (is (= {:ok true} (mcp/rpc! client request)))
      (is @closed?))
    (with-redefs [http/post (fn [_ _] (rpc-response {:id "prior"} {:wrong true}))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ID does not match"
                            (mcp/rpc! client request))))))

(deftest mcp-catalog-follows-cursors-and-rejects-cycles
  (let [client #(mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        requested (atom [])]
    (with-redefs [http/post (fn [_ request]
                              (answer request
                                      {"tools/list"
                                       (fn [body]
                                         (let [cursor (get-in body [:params :cursor])]
                                           (swap! requested conj cursor)
                                           (rpc-response body
                                                         (case cursor
                                                           nil {:tools [{:name "first"}] :nextCursor "more"}
                                                           "more" {:tools [{:name "second"}] :nextCursor ""}))))}))]
      (is (= ["first" "second"] (mapv :name (mcp/list-tools! (client)))))
      (is (= [nil "more"] @requested)))
    (with-redefs [http/post #(answer %2 {"tools/list" (fn [body] (rpc-response body {:tools [] :nextCursor "loop"}))})]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"repeated a pagination cursor"
                            (mcp/list-tools! (client)))))))

(deftest mcp-tool-returned-errors-retain-content-and-invalidate-on-catalog-change
  (let [collector (telemetry/create-collector)
        client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp" :telemetry collector})
        result {:isError true :content [{:type "text" :text "remote denied"}]
                :structuredContent {:reason "disabled"}}
        called (atom 0)]
    (with-redefs [http/post
                  (fn [_ request]
                    (answer request
                            {"initialize" #(initialization-response % mcp/default-protocol-version
                                                                    {:tools {:listChanged true}} "session-1")
                             "tools/list" #(rpc-response % {:tools (if (zero? @called) [remote-echo-tool] [])})
                             "tools/call" (fn [body]
                                            (swap! called inc)
                                            {:status 200
                                             :headers {"Content-Type" "text/event-stream"}
                                             :body (str "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n"
                                                        "data: " (json/generate-string {:jsonrpc "2.0" :id (:id body) :result result})
                                                        "\n\n")})}))]
      (let [registry (mcp/register-remote-tools! (tools/create-registry) client
                                                 :tool-policy {"remote_echo" {:operation :read}})
            run #(tools/execute-tool registry :remote_echo {:message "test"} {:permissions #{:mcp-call}})]
        (is (= result (run)))
        (is (= 1 (get-in @(:state collector) [:mcp :errors])))
        (is (false? (:healthy (tools/health-check (tools/get-tool registry :remote_echo)))))
        (is (= :mcp-catalog-stale (:type (error-data run))))
        (is (= 1 @called))))))

(deftest mcp-negotiates-only-supported-protocols-and-advertised-capabilities
  (let [create-client #(mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        methods-and-versions (atom [])]
    (with-redefs [http/post
                  (fn [_ request]
                    (swap! methods-and-versions conj [(:method (request-body request))
                                                      (get-in request [:headers "Mcp-Protocol-Version"])])
                    (answer request {"initialize" #(initialization-response % "2099-01-01" {:tools {}} nil)}))]
      (is (= :mcp-unsupported-protocol (:type (error-data #(mcp/initialize! (create-client))))))
      (is (= [["initialize" nil]] @methods-and-versions)))
    (reset! methods-and-versions [])
    (with-redefs [http/post
                  (fn [_ request]
                    (swap! methods-and-versions conj [(:method (request-body request))
                                                      (get-in request [:headers "Mcp-Protocol-Version"])])
                    (answer request {"initialize" #(initialization-response % "2025-03-26" {} nil)}))]
      (is (= :mcp-tools-unavailable (:type (error-data #(mcp/list-tools! (create-client))))))
      (is (= [["initialize" nil] ["notifications/initialized" "2025-03-26"]]
             @methods-and-versions)))))

(deftest mcp-lost-session-is-reinitialized-once-without-replaying-the-failed-call
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        requests (atom [])
        sessions (atom 0)
        recovery-started (promise)
        start-recovery (promise)]
    (with-redefs [http/post
                  (fn [_ request]
                    (let [session-id (get-in request [:headers "Mcp-Session-Id"])]
                      (swap! requests conj [(:method (request-body request)) session-id])
                      (answer request
                              {"initialize" (fn [body]
                                              (let [session (swap! sessions inc)]
                                                (when (= 2 session)
                                                  (deliver recovery-started true)
                                                  (deref start-recovery 2000 nil))
                                                (initialization-response body mcp/default-protocol-version
                                                                         {:tools {}} (str "session-" session))))
                               "tools/list" #(rpc-response % {:tools [remote-echo-tool]})
                               "tools/call" #(if (= "session-1" session-id)
                                               {:status 404}
                                               (rpc-response % {:content []}))})))]
      (let [{:keys [revision]} (mcp/tool-catalog! client)
            run #(mcp/call-tool! client "remote_echo" {:message "hi"} {:catalog-revision revision})]
        (is (= :mcp-session-expired (:type (error-data run))))
        (is (= :expired (:status (mcp/client-status client))))
        (is (= 1 (count (filter #(= "tools/call" (first %)) @requests))))
        (let [calls (doall (repeatedly 4 #(future (run))))]
          (try
            (is (true? (deref recovery-started 2000 nil)))
            (finally (deliver start-recovery true)))
          (is (= (vec (repeat 4 {:content []})) (mapv #(deref % 5000 ::timed-out) calls))))
        (is (= 2 @sessions))
        (is (= 2 (count (filter #(= "tools/list" (first %)) @requests))))
        (is (= 1 (count (filter #{["tools/call" "session-1"]} @requests))))
        (is (= 4 (count (filter #{["tools/call" "session-2"]} @requests))))))))

(deftest mcp-refreshes-expired-catalog-and-keeps-only-an-unchanged-revision
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp" :catalog-ttl-ms 30})
        catalog (atom [remote-echo-tool])
        calls (atom 0)]
    (with-redefs [http/post
                  (fn [_ request]
                    (answer request {"tools/list" #(rpc-response % {:tools @catalog})
                                     "tools/call" (fn [body]
                                                    (swap! calls inc)
                                                    (rpc-response body {:content []}))}))]
      (let [{:keys [revision]} (mcp/tool-catalog! client)
            run #(mcp/call-tool! client "remote_echo" {:message "hi"} {:catalog-revision revision})]
        (Thread/sleep 45)
        (is (false? (mcp/catalog-current? client revision)))
        (is (= {:content []} (run)))
        (is (= revision (mcp/catalog-revision client)))
        (reset! catalog [(assoc remote-echo-tool :description "Changed tool")])
        (Thread/sleep 45)
        (is (= :mcp-catalog-stale (:type (error-data run))))
        (is (= 1 @calls))))))

(deftest mcp-closes-sessions-with-delete-only-on-graceful-shutdown
  (let [create-client #(mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        deletes (atom [])]
    (with-redefs [http/post (fake-mcp-server (atom []) [])
                  http/delete (fn [_ request]
                                (swap! deletes conj (:headers request))
                                {:status 405})]
      (let [client (mcp/initialize! (create-client))]
        (mcp/close-client! client)
        (mcp/close-client! client)
        (is (= :closed (:status (mcp/client-status client))))
        (is (= :mcp-client-closed (:type (error-data #(mcp/list-tools! client))))))
      (mcp/close-client! (mcp/initialize! (create-client)) false)
      (is (= ["session-1"] (mapv #(get % "Mcp-Session-Id") @deletes)))
      (is (= [mcp/default-protocol-version] (mapv #(get % "Mcp-Protocol-Version") @deletes))))))

(deftest mcp-rejects-oversized-or-invalid-response-before-delivering-result
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp" :max-response-bytes 128})
        request (mcp/json-rpc-request "ping" {} "test")
        ping #(mcp/rpc! client request)]
    (doseq [[mime body error-type]
            [["text/event-stream" (str ": " (apply str (repeat 180 "a")) "\n\n") :mcp-response-too-large]
             ["application/json" (json/generate-string
                                   {:jsonrpc "2.0" :id "test" :result (str/join (repeat 100 "å"))})
              :mcp-response-too-large]
             ["application/json" "{\"jsonrpc\":\"2.0\",\"id\":\"test\",\"result\":{}} {}" :mcp-invalid-response]
             ["application/json" "{\"jsonrpc\":\"2.0\",\"id\":\"test\",\"error\":null}" :mcp-invalid-response]]]
      (let [closed? (atom false)
            body-stream (proxy [ByteArrayInputStream] [(.getBytes ^String body "UTF-8")]
                          (close [] (reset! closed? true)))]
        (with-redefs [http/post (constantly {:status 200 :headers {"Content-Type" mime} :body body-stream})]
          (is (= error-type (:type (error-data ping))))
          (is @closed?))))))

(deftest mcp-rejects-missing-result-and-keeps-only-protocol-fields
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (with-redefs [http/post #(answer %2 {"tools/call" (fn [body] (rpc-response body nil))})]
      (is (= :mcp-invalid-response (:type (error-data #(mcp/call-tool! client "remote_echo" {}))))))
    (with-redefs [http/post #(answer %2 {"tools/call" (fn [body]
                                                       (rpc-response body {:content [] :_meta {:fixture 1}
                                                                           :fixtureExtension "value"}))})]
      (is (= {:content [] :_meta {:fixture 1}} (mcp/call-tool! client "remote_echo" {}))))))

(deftest mcp-telemetry-is-best-effort-and-contains-no-network-details
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp?token=test-secret"
                                       :name "fixture" :headers {"Authorization" "test-token"}})
        request (mcp/json-rpc-request "ping" {})
        captured (atom [])]
    (with-redefs [telemetry/record-mcp-call! (fn [_ attributes]
                                            (swap! captured conj attributes)
                                            (throw (ex-info "telemetry unavailable" {})))
                  http/post #(rpc-response (request-body %2) {:ok true})]
      (is (= {:ok true} (mcp/rpc! client request))))
    (with-redefs [telemetry/record-mcp-call! (fn [_ attributes] (swap! captured conj attributes))
                  http/post (fn [_ _] (throw (java.io.IOException. "test-secret test-token")))]
      (is (= {:type :mcp-transport-error} (error-data #(mcp/rpc! client request)))))
    (is (= [true false] (mapv :success? @captured)))
    (is (every? #(= "fixture" (:server-name %)) @captured))
    (is (not (str/includes? (pr-str @captured) "test-secret")))
    (is (not (str/includes? (pr-str @captured) "test-token")))))

(defn- send-fixture-response! [^HttpExchange exchange {:keys [status headers body]}]
  (doseq [[field value] headers]
    (.set (.getResponseHeaders exchange) field value))
  (let [payload (some-> ^String body (.getBytes "UTF-8"))]
    (.sendResponseHeaders exchange status (if (seq payload) (alength ^bytes payload) -1))
    (when (seq payload) (.write (.getResponseBody exchange) ^bytes payload))))

(deftest mcp-loopback-stream-honors-absolute-deadline-cancellation-and-hard-close
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        entered-stream (atom (promise))
        stop-stream (atom (promise))
        remote-cancelled (atom (promise))
        handler (reify HttpHandler
                  (handle [_ exchange]
                    (try
                      (let [request (json/parse-string (slurp (.getRequestBody ^HttpExchange exchange)) true)]
                        (if (#{"ping" "tools/call"} (:method request))
                          (let [output (.getResponseBody ^HttpExchange exchange)
                                entered @entered-stream
                                stop @stop-stream]
                            (.set (.getResponseHeaders ^HttpExchange exchange) "Content-Type" "text/event-stream")
                            (.sendResponseHeaders ^HttpExchange exchange 200 0)
                            (loop []
                              (.write output (.getBytes ": heartbeat\n\n" "UTF-8"))
                              (.flush output)
                              (deliver entered (:id request))
                              (when-not (deref stop 15 nil) (recur))))
                          (send-fixture-response!
                           exchange (case (:method request)
                                      "initialize" (initialization-response request)
                                      "notifications/initialized" {:status 202}
                                      "notifications/cancelled" (do
                                                                  (deliver @remote-cancelled (get-in request [:params :requestId]))
                                                                  {:status 202})))))
                      (catch java.io.IOException _ nil)
                      (finally (.close ^HttpExchange exchange)))))]
    (.createContext server "/mcp" handler)
    (.start server)
    (try
      (let [url (str "http://127.0.0.1:" (.getPort (.getAddress server)) "/mcp")]
        (testing "heartbeats do not extend the request deadline"
          (let [client (mcp/create-http-client {:endpoint-url url :timeout-ms 300})
                run (future (error-data #(mcp/rpc! client (mcp/json-rpc-request "ping" {}))))]
            (is (string? (deref @entered-stream 2000 nil)))
            (is (= :mcp-timeout (:type (deref run 1500 nil))))
            (deliver @stop-stream true)))
        (doseq [[label interrupt! timeout-ms expected remote-notification?]
                [["caller cancellation" (fn [_ token] (reset! token true)) 4000 :chat-cancelled true]
                 ["absolute tools/call deadline" (fn [_ _] nil) 450 :mcp-timeout true]
                 ["hard close" (fn [client _] (mcp/close-client! client false)) 4000 :mcp-client-closed false]]]
          (testing label
            (reset! entered-stream (promise))
            (reset! stop-stream (promise))
            (reset! remote-cancelled (promise))
            (let [client (mcp/create-http-client {:endpoint-url url :timeout-ms timeout-ms})
                  token (atom false)
                  run (future (error-data #(mcp/call-tool! client "remote_echo" {} {:cancellation-token token})))
                  request-id (deref @entered-stream 2000 nil)]
              (is (string? request-id))
              (interrupt! client token)
              (is (= expected (:type (deref run 1500 nil))))
              (deliver @stop-stream true)
              (if remote-notification?
                (is (= request-id (deref @remote-cancelled 1500 ::timed-out)))
                (is (nil? (deref @remote-cancelled 100 nil))))))))
      (finally
        (deliver @stop-stream true)
        (.stop server 0)))))

(deftest remote-schema-validates-wire-keys-and-purpose
  (let [calls (atom [])
        input-schema {:$schema "https://json-schema.org/draft/2020-12/schema"
                      :type "object"
                      :properties {:config/path {:$ref "#/$defs/path"} :purpose {:type "string"}}
                      :required ["config/path" "purpose"]
                      :additionalProperties false
                      :$defs {:path {:type "string" :minLength 3 :pattern "^[A-Z]+$"}}
                      :oneOf [{:properties {:purpose {:enum ["a" "both"]}}}
                              {:properties {:purpose {:enum ["b" "both"]}}}]}
        peer (assoc remote-echo-tool :inputSchema input-schema)]
    (with-redefs [http/post (fake-mcp-server calls [peer])]
      (let [registry (mcp/register-remote-tools!
                      (tools/create-registry)
                      (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
                      :tool-policy {"remote_echo" {:operation :read}})
            context {:permissions #{:mcp-call}}
            execute #(tools/execute-tool registry :remote_echo % context)]
        (is (= input-schema (:input-schema (tools/describe (tools/get-tool registry :remote_echo)))))
        (doseq [input [{:config/path "b" :purpose "a"}
                       {:config/path "ABC"}
                       {:config/path "ABC" :purpose "other"}
                       {:config/path "ABC" :purpose "both"}
                       {:config/path "ABC" :purpose "b" :extra true}]]
          (is (= :validation-failed (:type (error-data #(execute input))))))
        (is (not-any? #(= "tools/call" (:method %)) @calls))
        (execute {:config/path "ABC" :purpose "b"})
        (is (= {:config/path "ABC" :purpose "b"}
               (get-in (peek @calls) [:params :arguments])))))))

(deftest remote-input-errors-explain-rejected-arguments-to-model
  (let [requests (atom [])
        peer (assoc-in remote-echo-tool [:inputSchema :additionalProperties] false)]
    (with-redefs [http/post (fake-mcp-server requests [peer])]
      (let [registry (mcp/register-remote-tools!
                      (tools/create-registry)
                      (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
                      :tool-policy {"remote_echo" {:operation :read}})]
        (doseq [[args keyword path property explanation]
                [[{:message "hi" :purpose "test lookup"} "additionalProperties" "$" "purpose" #"property 'purpose' is not defined"]
                 [{} "required" "$" "message" #"required property 'message' not found"]
                 [{:message 1} "type" "$.message" nil #"integer found, string expected"]]]
          (let [call {:id "call" :name "remote_echo" :arguments args}
                {:keys [results]} (runtime-tools/execute-batch! registry [call] {:permissions #{:mcp-call}})
                [receipt] results
                [error] (get-in receipt [:error-data :errors])
                protocol (messages/tool-protocol-messages "request" "" [call] results)
                wire (llm-messages/internal->openai-compatible protocol)
                output (json/parse-string (:content (last wire)) true)]
            (is (= :validation-failed (:error-type receipt)))
            (is (= [keyword path property] ((juxt :keyword :path :property) error)))
            (is (re-find explanation (:reason output)))))
        (is (not-any? #(= "tools/call" (:method %)) @requests))))))

(deftest remote-schema-never-resolves-external-documents
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (doseq [malformed [(assoc remote-echo-tool :inputSchema
                              {:type "object" :properties {:message {:$ref "file:///untrusted/schema.json"}}})
                       (assoc remote-echo-tool :inputSchema true)
                       (assoc remote-echo-tool :inputSchema {:type "array"})
                       (assoc remote-echo-tool :outputSchema false)]]
      (is (= :mcp-invalid-schema
             (:type (error-data #(mcp/create-remote-tool client malformed))))))))

(deftest operator-policy-controls-mcp-bundle-evidence-and-writes
  (let [calls (atom [])
        context {:permissions #{:mcp-call}}
        policy {"remote_echo" {:operation :read :bundles #{:read-only :coding} :magi? true}}]
    (with-redefs [http/post (fake-mcp-server calls [remote-echo-tool (assoc remote-echo-tool :name "mutate")])]
      (let [registry (mcp/register-remote-tools!
                      (tools/create-registry)
                      (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
                      :tool-policy policy)
            run #(tools/execute-tool registry %1 {:message "hi"} (merge context %2))]
        (is (= :act (:operation (tools/describe (tools/get-tool registry :mutate)))))
        (is (= :approval-required (:type (error-data #(run :mutate {})))))
        (is (= :tool-blocked (:type (error-data #(run :mutate {:tool-bundle :read-only :yolo? true})))))
        (is (= :tool-blocked (:type (error-data #(run :mutate {:magi-evidence? true :yolo? true})))))
        (is (not-any? #(= "tools/call" (:method %)) @calls))
        (is (= "remote-ok" (get-in (run :remote_echo {:tool-bundle :read-only}) [:content 0 :text])))
        (is (= "remote-ok" (get-in (run :remote_echo {:magi-evidence? true}) [:content 0 :text])))))))

(deftest managed-catalog-replaces-adapters-without-changing-already-validated-calls
  (let [calls (atom [])
        catalog (atom [remote-echo-tool])
        config {:mcp {:enabled true
                      :servers [{:name "remote"
                                 :url "https://mcp.example/mcp?private=probe-secret"
                                 :catalog-ttl-ms 50
                                 :tool-policy {"remote_echo" {:operation :read}
                                               "after" {:operation :read}}}]}}]
    (with-redefs [http/post (fn [url request] ((fake-mcp-server calls @catalog) url request))
                  http/delete (fn [_ _] {:status 405})]
      (let [registry (tool-service/create-tool-registry {:cfg config})
            old (tools/get-tool registry :remote__remote_echo)]
        (try
          (is (some? old))
          (is (not (re-find #"probe-secret|example/mcp" (pr-str (tools/registry-health registry)))))
          (reset! catalog [(assoc remote-echo-tool :name "after")])
          (tool-service/start-mcp! registry)
          (is (loop [remaining 80]
                (if (tools/get-tool registry :remote__after) true
                    (when (pos? remaining) (Thread/sleep 50) (recur (dec remaining))))))
          (is (nil? (tools/get-tool registry :remote__remote_echo)))
          (is (= :tool-catalog-changed
                 (:type (error-data #(tools/execute-tool registry :remote__after {:message "hi"}
                                                         {:permissions #{:mcp-call}
                                                          :preflighted? true :preflight-tool old})))))
          (finally (tool-service/close-mcp! registry)))))))
