(ns agent.mcp.core-test
  (:require
   [agent.config :as config]
   [agent.mcp.core :as mcp]
   [agent.telemetry :as telemetry]
   [agent.tools.core :as tools]
   [agent.tools.service :as tool-service]
   [cheshire.core :as json]
   [clj-http.client :as http]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]))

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
                                                    :serverInfo {:name "remote"}}})}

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
                        #"absolute http\(s\) URL"
                        (mcp/create-http-client {:endpoint-url nil})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo
                        #"absolute http\(s\) URL"
                        (mcp/create-http-client {:endpoint-url "file:///tmp/mcp"})))
  (is (= "https://mcp.example/mcp"
         (:endpoint-url (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})))))

(deftest streamable-http-retains-initialized-notification-failure-test
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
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
                                                    :serverInfo {:name "remote"}}})}

                                  "notifications/initialized"
                                  {:status 200
                                   :headers {"Content-Type" "application/json"}
                                   :body (json/generate-string
                                          {:jsonrpc "2.0"
                                           :id (:id body)
                                           :error {:code -32000
                                                   :message "init notification failed"}})})))]
      (let [client* (mcp/initialize! client)]
        (is (= "session-1" (:session-id client*)))
        (is (= "init notification failed"
               (get-in client* [:initialized-notification-error :message])))
        (is (= :mcp-json-rpc-error
               (get-in client* [:initialized-notification-error :type])))))))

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

(deftest remote-mcp-tool-registers-and-executes-test
  (let [calls (atom [])
        client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
                                (swap! calls conj body)
                                (case (:method body)
                                  "tools/list"
                                  {:status 200
                                   :headers {"Content-Type" "application/json"}
                                   :body (json/generate-string
                                          {:jsonrpc "2.0"
                                           :id (:id body)
                                           :result {:tools [{:name "remote_echo"
                                                            :description "Remote echo"
                                                            :inputSchema {:type "object"
                                                                          :properties {:message {:type "string"}}
                                                                          :required ["message"]}}]}})}

                                  "tools/call"
                                  {:status 200
                                   :headers {"Content-Type" "application/json"}
                                   :body (json/generate-string
                                          {:jsonrpc "2.0"
                                           :id (:id body)
                                           :result {:ok true}})})))]
      (let [registry* (mcp/register-remote-tools! (tools/create-registry) client)
            result (tools/execute-tool registry* :remote_echo {:message "hi"} {:permissions #{:mcp-call}})]
        (is (= {:ok true} result))
        (is (= ["tools/list" "tools/call"] (mapv :method @calls)))))))

(deftest remote-mcp-tool-validates-json-schema-before-call-test
  (let [calls (atom [])
        client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
                                (swap! calls conj body)
                                {:status 200
                                 :headers {"Content-Type" "application/json"}
                                 :body (json/generate-string
                                        {:jsonrpc "2.0"
                                         :id (:id body)
                                         :result {:tools [{:name "remote_echo"
                                                          :description "Remote echo"
                                                          :inputSchema {:type "object"
                                                                        :properties {:message {:type "string"}}
                                                                        :required ["message"]}}]}})}))]
      (let [registry* (mcp/register-remote-tools! (tools/create-registry) client)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"input failed schema validation"
                              (tools/execute-tool registry*
                                                  :remote_echo
                                                  {:message 1}
                                                  {:permissions #{:mcp-call}})))
        (is (= ["tools/list"] (mapv :method @calls)))))))

(defn- fake-mcp-server
  "Return an http/post replacement implementing initialize, the initialized
   notification, tools/list, and tools/call for the given remote tools."
  [calls remote-tools]
  (fn [_ request]
    (let [body (json/parse-string (:body request) true)]
      (swap! calls conj body)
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
                          :serverInfo {:name "remote"}}})}

        "notifications/initialized"
        {:status 202 :headers {} :body ""}

        "tools/list"
        {:status 200
         :headers {"Content-Type" "application/json"}
         :body (json/generate-string
                {:jsonrpc "2.0"
                 :id (:id body)
                 :result {:tools remote-tools}})}

        "tools/call"
        {:status 200
         :headers {"Content-Type" "application/json"}
         :body (json/generate-string
                {:jsonrpc "2.0"
                 :id (:id body)
                 :result {:content [{:type "text" :text "remote-ok"}]}})}))))

(def ^:private remote-echo-tool
  {:name "remote_echo"
   :description "Remote echo"
   :inputSchema {:type "object"
                 :properties {:message {:type "string"}}
                 :required ["message"]}})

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
                                              :url "https://mcp.example/mcp"}]}}})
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
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
                                {:status 200
                                 :headers {"Content-Type" "application/json"}
                                 :body (json/generate-string
                                        {:jsonrpc "2.0"
                                         :id (:id body)
                                         :result {:tools [{:name "remote_echo"
                                                          :description "Remote echo"
                                                          :inputSchema {:type "object"}}]}})}))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"would overwrite"
                            (mcp/register-remote-tools! registry client))))))

(defn- rpc-response [request result]
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (json/generate-string {:jsonrpc "2.0" :id (:id request) :result result})})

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
  (let [client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp"})
        requested (atom [])]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)
                                    cursor (get-in body [:params :cursor])]
                                (swap! requested conj cursor)
                                (rpc-response body
                                              (case cursor
                                                nil {:tools [{:name "first"}] :nextCursor "more"}
                                                "more" {:tools [{:name "second"}] :nextCursor ""}))))]
      (is (= ["first" "second"] (mapv :name (mcp/list-tools! client))))
      (is (= [nil "more"] @requested)))
    (with-redefs [http/post (fn [_ request]
                              (rpc-response (json/parse-string (:body request) true)
                                            {:tools [] :nextCursor "loop"}))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"repeated a pagination cursor"
                            (mcp/list-tools! client))))))

(deftest mcp-tool-returned-errors-retain-content-and-invalidate-on-catalog-change
  (let [collector (telemetry/create-collector)
        client (mcp/create-http-client {:endpoint-url "https://mcp.example/mcp" :telemetry collector})
        result {:isError true :content [{:type "text" :text "remote denied"}]
                :structuredContent {:reason "disabled"}}
        called (atom 0)]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
                                (case (:method body)
                                  "tools/list" (rpc-response body {:tools [remote-echo-tool]})
                                  "tools/call" (do
                                                 (swap! called inc)
                                                 {:status 200
                                                  :headers {"Content-Type" "text/event-stream"}
                                                  :body (str "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}\n\n"
                                                             "data: " (json/generate-string {:jsonrpc "2.0" :id (:id body)
                                                                                             :result result})
                                                             "\n\n")}))))]
      (let [registry (mcp/register-remote-tools! (tools/create-registry) client)
            run #(tools/execute-tool registry :remote_echo {:message "test"} {:permissions #{:mcp-call}})]
        (is (= result (run)))
        (is (= 1 (get-in @(:state collector) [:mcp :errors])))
        (is (false? (:healthy (tools/health-check (tools/get-tool registry :remote_echo)))))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"catalog changed" (run)))
        (is (= 1 @called))))))
