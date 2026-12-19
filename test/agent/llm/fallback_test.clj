(ns agent.llm.fallback-test
  (:require [clojure.test :refer [deftest is]]
            [agent.llm.core :as llm]
            [agent.config.validation :as validation]
            [agent.llm.fallback :as fallback]
            [agent.llm.service :as service]
            [agent.llm.providers.common :as common]
            [agent.llm.providers.openai-compatible :as openai]
            [cheshire.core :as json]
            [clj-http.client :as http]))

(defn client [f]
  (reify llm/ILLMProviderInvoke
    (invoke [_ request] (f request))
    (generate [this messages opts] (llm/invoke this (assoc opts :messages messages)))))

(deftest transport-retries
  (doseq [error [(java.net.ConnectException. "refused")
                 (ex-info "wrapped" {} (java.net.SocketTimeoutException. "timeout"))
                 (ex-info "gateway" {:status 502})]]
    (let [calls (atom 0)]
      (is (= :ok (llm/retry-with-backoff
                  #(if (< (swap! calls inc) 3) (throw error) :ok)
                  :initial-delay 0 :max-delay 0)))
      (is (= 3 @calls))))
  (doseq [error [(ex-info "bad request" {:status 400})
                 (ex-info "unauthorized" {:status 401})
                 (InterruptedException. "cancel")
                 (javax.net.ssl.SSLException. "certificate")]]
    (let [calls (atom 0)]
      (is (thrown? Exception (llm/retry-with-backoff
                              #(do (swap! calls inc) (throw error))
                              :initial-delay 0)))
      (is (= 1 @calls))))
  (let [calls (atom 0)]
    (is (thrown? java.net.ConnectException
                 (llm/retry-with-backoff
                  #(do (swap! calls inc) (throw (java.net.ConnectException.)))
                  :max-retries 2 :initial-delay 0)))
    (is (= 3 @calls))))

(deftest ordered-fallback-preserves-history
  (let [requests (atom [])
        history [{:role "tool" :tool_call_id "already-done" :content "SUCCESS"}]
        failing (client (fn [r] (swap! requests conj r)
                          (throw (java.net.ConnectException. "timeout"))))
        working (client (fn [r] (swap! requests conj r) {:content "ok"}))
        chain (fallback/->FallbackProvider
               [{:provider :a :model "a1" :client failing}
                {:provider :b :model "b1" :client failing}
                {:provider :c :model "c1" :client working}])
        result (llm/invoke chain {:messages history :model "a2"
                                  :opts {:model "a2" :api :responses}
                                  :api :responses :extra-body {:vendor true}})]
    (is (= [:a :b :c] (mapv :provider (:llm-attempts result))))
    (is (= :c (:provider result)))
    (is (= "c1" (:model result)))
    (is (= ["a2" "b1" "c1"] (mapv :model @requests)))
    (is (every? #(= history (:messages %)) @requests))
    (is (nil? (:api (last @requests))))
    (is (= "c1" (get-in (last @requests) [:opts :model])))))

(deftest never-fallback-after-emission-or-permanent-error
  (doseq [kind [:content :thinking :unauthorized :cancel]]
    (let [fallback-calls (atom 0)
          seen (atom [])
          first-client (client
                        (fn [r]
                          (case kind
                            :content ((:on-content-delta r) "partial")
                            :thinking ((:on-thinking-delta r) "reasoning")
                            nil)
                          (throw (case kind
                                   :unauthorized (ex-info "auth" {:status 401})
                                   :cancel (InterruptedException. "cancel")
                                   (java.net.SocketException. "reset")))))
          chain (fallback/->FallbackProvider
                 [{:provider :a :model "a" :client first-client}
                  {:provider :b :model "b"
                   :client (client (fn [_] (swap! fallback-calls inc) {:content "bad"}))}])]
      (is (thrown? Exception
                   (llm/invoke chain {:opts {:on-content-delta #(swap! seen conj %)
                                            :on-thinking-delta #(swap! seen conj %)}})))
      (is (zero? @fallback-calls))
      (when (#{:content :thinking} kind) (is (= 1 (count @seen)))))))

(deftest factory-validation
  (let [cfg {:active-provider :a
             :providers {:a {:type :openai-compatible :model "a"}
                         :b {:type :openai-compatible :model "b"}}}]
    (is (instance? agent.llm.fallback.FallbackProvider
                   (service/create-llm-provider
                    (assoc cfg :fallbacks [{:provider :b :model "b"}]))))
    (doseq [chain [nil {} [:b] [{:provider :missing :model "b"}]
                  [{:provider :b}]]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (service/create-llm-provider (assoc cfg :fallbacks chain)))))))

(deftest bounded-http-transport
  (let [requests (atom [])]
    (with-redefs [http/post (fn [_ opts]
                             (swap! requests conj opts)
                             (if (= 1 (count @requests))
                               (throw (java.net.ConnectException.))
                               {:status 200 :body {}}))]
      (is (= 200 (:status (common/post-json
                          "http://fixture" {:max-retries 1 :initial-delay 0
                                            :connect-timeout-ms 25 :timeout-ms 80}
                          #(common/http-error "http" %)))))
      (is (= 2 (count @requests)))
      (is (= 25 (:connection-timeout (first @requests))))
      (is (= 80 (:socket-timeout (first @requests))))
      (is (false? ((:retry-handler (first @requests)) nil 1 nil)))))
  (is (= 10000 (:connection-timeout (common/http-request-options {})))))


(deftest config-rejects-broken-chain
  (let [cfg {:llm {:active-provider :a
                   :providers {:a {:type :ollama :model "a" :base-url "http://local"}}
                   :fallbacks [{:provider :missing :model "missing"}]}}]
    (is (some #(= [:llm :providers :missing] (:path %))
              (validation/config-validation-errors cfg)))))

(deftest transport-cancellation-interrupts-retry-delay
  (let [token (atom false)
        first-attempt (promise)
        calls (atom 0)
        pending (future
                  (try
                    (llm/retry-with-backoff
                     #(do (swap! calls inc) (deliver first-attempt true)
                          (throw (java.net.ConnectException. "retry")))
                     :max-retries 3 :initial-delay 10000 :cancellation-token token)
                    (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
    (is (= true (deref first-attempt 1000 :missing)))
    (reset! token true)
    (is (= :chat-cancelled (deref pending 1000 :timed-out)))
    (is (= 1 @calls))))

(deftest fallback-rechecks-context-and-output-budgets
  (let [requests (atom [])
        current (openai/create-openai-compatible-provider {:model "current" :max-retries 0})
        tight (openai/create-openai-compatible-provider {:model "tight" :context-window 90})
        fitting (openai/create-openai-compatible-provider
                 {:model "fitting" :models {"fitting" {:context-window 512 :max-output-tokens 16}}})
        chain (fallback/->FallbackProvider
               [{:provider :current :model "current" :client current}
                {:provider :tight :model "tight" :client tight}
                {:provider :fitting :model "fitting" :client fitting}])
        prompt (apply str (repeat 140 "hello "))]
    (with-redefs [http/post (fn [_ request]
                              (let [body (json/parse-string (:body request) true)]
                                (swap! requests conj body)
                                (if (= "current" (:model body))
                                  {:status 503}
                                  {:status 200 :body {:choices [{:message {:content "ok"}}]}})))]
      (let [result (llm/invoke chain {:messages [{:role "user" :content prompt}
                                                 {:role "user" :content "[iris] context ~200/4000"
                                                  :metadata {:runtime/meter {:step 1 :elapsed-ms 1000}}}]
                                      :max-tokens 100})]
        (is (= "ok" (:content result)))
        (is (= :context-overflow (get-in result [:llm-attempts 1 :error-type])))
        (is (= ["current" "fitting"] (mapv :model @requests)))
        (is (= 16 (:max_tokens (last @requests))))
        (is (re-find #"/512 tokens" (get-in (last @requests) [:messages 1 :content])))
        (is (= prompt (get-in (last @requests) [:messages 0 :content])))))))

(deftest only-explicit-context-overflow-errors-are-classified
  (is (= :http-error (:type (ex-data (common/http-error "provider rejected input"
                                                        {:status 400 :body {:error {:code "unsupported_input_modality"}}})))))
  (is (= {:type :context-overflow :status 400 :provider-error-code "context_length_exceeded"}
         (select-keys (ex-data (common/http-error "context overflow"
                                                  {:status 400 :body {:error {:code "context_length_exceeded"}}}))
                      [:type :status :provider-error-code])))
  (is (= :context-overflow
         (:type (ex-data (common/http-error "context overflow"
                                             {:status 400 :headers {"Content-Type" "application/json"}
                                              :body "{\"error\":{\"code\":\"context_length_exceeded\"}}"}))))))
