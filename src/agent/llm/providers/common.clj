(ns agent.llm.providers.common
  "Shared HTTP/stream helpers for LLM providers."
  (:require
   [agent.llm.core :as llm-core]
   [agent.runtime.cancel :as cancel]
   [cheshire.core :as json]
   [clj-http.client :as http]
   [clj-http.conn-mgr :as conn]
   [clojure.string :as str])
  (:import [java.io InputStream]
           [java.nio.charset StandardCharsets]))

(defn trim-trailing-slash [value]
  (str/replace (or value "") #"/+$" ""))

(defn endpoint [base-url path]
  (str (trim-trailing-slash base-url) path))

(defn stream-structured-output? [config opts]
  (and (:structured-output opts)
       (not (false? (if (contains? opts :stream-structured-output?)
                      (:stream-structured-output? opts)
                      (:stream-structured-output? config true))))))

(defn close-response-body! [response]
  (when-let [body (:body response)]
    (when (instance? java.io.Closeable body)
      (.close ^java.io.Closeable body))))

(defn- header-value [headers header-name]
  (let [target (str/lower-case header-name)]
    (some (fn [[k v]]
            (when (= target (str/lower-case (name k))) v))
          headers)))

(def ^:private context-overflow-codes
  #{"context_length_exceeded" "context_window_exceeded" "context_overflow"})

(defn reported-error [default-type message error details]
  (let [code (some context-overflow-codes [(:code error) (:type error)])]
    (llm-core/llm-error (if code :context-overflow default-type)
                        message
                        (cond-> details code (assoc :provider-error-code code)))))

(defn- error-body [body content-type]
  (if (map? body)
    body
    (when (str/includes? (str/lower-case (or content-type "")) "json")
      (try
        (let [text (cond
                     (string? body) body
                     (instance? InputStream body)
                     (let [bytes (.readNBytes ^InputStream body 8193)]
                       (when (<= (alength bytes) 8192)
                         (String. bytes StandardCharsets/UTF_8))))]
          (when (and text (<= (count text) 8192))
            (json/parse-string text true)))
        (catch Exception _ nil)))))

(defn http-error [message {:keys [status headers body]}]
  (let [content-type (header-value headers "Content-Type")
        data (when (#{400 413 422} status) (error-body body content-type))]
    (reported-error :http-error message (:error data)
                    {:status status
                     :retry-after (header-value headers "Retry-After")
                     :content-type content-type})))

(def ^:private transport-option-keys
  [:timeout-ms :connect-timeout-ms :max-retries :initial-delay :max-delay :cancellation-token])

(defn with-transport-options
  [request config opts]
  (merge request
         (select-keys config transport-option-keys)
         (select-keys opts transport-option-keys)))

(defn http-request-options [request]
  (cond-> (assoc (apply dissoc request transport-option-keys)
                 :connection-timeout (or (:connect-timeout-ms request)
                                         (:timeout-ms request) 10000)
                 :retry-handler (fn [_ _ _] false))
    (:timeout-ms request) (assoc :socket-timeout (:timeout-ms request))))

(defn- retry-args [request]
  (mapcat (fn [k]
            (when-let [value (get request k)]
              [k value]))
          [:max-retries :initial-delay :max-delay :cancellation-token]))

(defn checked-response [response error-fn]
  (if (<= 200 (:status response 0) 299)
    response
    (let [error (error-fn response)]
      (close-response-body! response)
      (throw error))))

(defn cancellable-delta [opts key]
  (when-let [callback (get opts key)]
    (fn [delta]
      (cancel/throw-if-cancelled! opts)
      (callback delta))))

(defn- with-request-scope [request run!]
  (let [opts (http-request-options request)]
    (if-let [token (:cancellation-token request)]
      ;; Closing a chunked response body can drain a silent stream. Shut down the
      ;; request's own connections so blocked reads and response headers wake up.
      (let [manager (conn/make-reusable-conn-manager (assoc opts :threads 1))
            abort! #(conn/shutdown-manager manager)]
        (try
          (cancel/with-cancel-action token abort! #(run! (assoc opts :connection-manager manager)))
          (finally (abort!))))
      (run! opts))))

(defn- post! [url request opts error-fn]
  (apply llm-core/retry-with-backoff
         #(checked-response (http/post url (assoc opts :throw-exceptions false)) error-fn)
         (retry-args request)))

(defn post-json
  [url request error-fn]
  (with-request-scope request #(post! url request % error-fn)))

(defn post-stream
  [url request error-fn consume!]
  (with-request-scope request
    (fn [opts]
      (let [response (post! url request (assoc opts :as :stream) error-fn)]
        (consume! (:body response))))))
