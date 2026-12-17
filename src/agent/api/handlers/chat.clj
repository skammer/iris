(ns agent.api.handlers.chat
  (:require
   [agent.api.errors :as errors]
   [agent.api.helpers :as h]
   [agent.api.responses :as responses]
   [agent.api.serializers :as ser]
   [agent.api.streaming :as streaming]
   [agent.board.store :as board]
   [agent.broker.core :as broker]
   [agent.chat :as chat]
   [agent.config :as config]
   [agent.defaults :as defaults]
   [agent.persistence.sqlite.invocations :as invocations]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.user-answer-waits :as waits]
   [agent.runtime.user-answer :as user-answer]
   [agent.security :as security]
   [clojure.core.async :as async]
   [clojure.string :as str]))

(defn- chat-stream-progress-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (contains? #{"agent-start"
                    "turn-start"
                    "turn-end"
                    "message-start"
                    "message-end"
                    "session-state-changed"
                    "turn-queued"
                    "turn-steered"
                    "tool-execution-start"
                    "tool-execution-update"
                    "tool-execution-end"}
                  (:event-type event))))

(defn- chat-stream-delta-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= "message-update" (:event-type event))
       (string? (get-in event [:payload :delta]))))

(defn- chat-stream-terminal-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= "agent-end" (:event-type event))))

(defn- openai-style-usage [usage]
  (when (map? usage)
    (let [prompt (long (or (:prompt-tokens usage) 0))
          completion (long (or (:completion-tokens usage) 0))]
      {:prompt_tokens prompt
       :completion_tokens completion
       :total_tokens (long (or (:tokens usage) (+ prompt completion)))
       :prompt_tokens_details {:cached_tokens (long (or (:cached-tokens usage) 0))}})))

(defn- openai-style-completion [system session-id request-id content usage]
  (let [llm (config/active-provider-config (get-in system [:config :llm]))]
    (cond-> {:id (str "chatcmpl-" (System/currentTimeMillis))
             :object "chat.completion"
             :session_id session-id
             :provider (name (:provider llm))
             :model (:model llm)
             :choices [{:index 0
                        :finish_reason "stop"
                        :message {:role "assistant"
                                  :content content}}]}
      request-id (assoc :request_id request-id)
      (map? usage) (assoc :usage (openai-style-usage usage)))))

(defn- with-answer-wait [response result]
  (if-let [wait (:user-answer-wait result)]
    (assoc response :user_answer_wait wait :stop_reason "user-answer-required")
    response))

(defn- stream-response
  [system request {:keys [messages session-id request-id journal-id steer?]}]
  (let [stream-id (str "chatcmpl-" (System/currentTimeMillis))
        final-fallback-ms 1000
        llm (config/active-provider-config (get-in system [:config :llm]))
        provider (name (:provider llm))
        model (:model llm)
        broker-instance (or (:event-bus system) (:broker system))
        saw-delta? (volatile! false)
        send-delta! (fn [channel delta]
                      (vreset! saw-delta? true)
                      (streaming/send-sse-chunk! channel
                                                 {:id stream-id
                                                  :object "chat.completion.chunk"
                                                  :session_id session-id
                                                  :provider provider
                                                  :model model
                                                  :choices [{:index 0
                                                             :delta {:content delta}
                                                             :finish_reason nil}]}))
        send-event! (fn [channel event]
                      (cond
                        (chat-stream-delta-event? event session-id)
                        (send-delta! channel (get-in event [:payload :delta]))

                        (chat-stream-progress-event? event session-id)
                        (streaming/send-sse-chunk! channel
                                                   {:id stream-id
                                                    :object "chat.progress"
                                                    :session_id session-id
                                                    :event (ser/event->response event)})))
        finish! (fn [ctx result-value]
                  (let [{:keys [content error? user-answer-wait]} (:result result-value)]
                    (when (and (not (str/blank? content)) (or error? user-answer-wait (not @saw-delta?)))
                      (send-delta! ctx content)))
                  (streaming/send-sse-chunk!
                   ctx
                   (with-answer-wait
                     (cond-> {:id stream-id
                            :object "chat.completion.chunk"
                            :session_id session-id
                            :provider provider
                            :model model
                            :choices [{:index 0
                                       :delta {}
                                       :finish_reason "stop"}]}
                     (map? (get-in result-value [:result :usage]))
                       (assoc :usage (openai-style-usage (get-in result-value [:result :usage]))))
                     (:result result-value)))
                  (streaming/send-sse-done! ctx))]
    (streaming/managed-response
	     request
	     {:name :chat-completions-stream
          :metrics (:sse-metrics system)
	      :on-error (fn [ctx _error]
                  (streaming/send-sse-error! ctx "stream_error" "Stream failed")
                  (streaming/send-sse-done! ctx))}
     (fn [ctx]
       (let [subscription (streaming/subscribe! ctx
                                               broker-instance
                                               (broker/session-events-subject session-id)
                                                {:buffer-size defaults/event-stream-buffer-size
                                                 :buffer-strategy :sliding
                                                 :slow-client :drop-new})
             events-ch (:channel subscription)
             result-ch (streaming/run-task!
                        ctx
                        #(chat/run! system
                                    {:messages messages
                                     :session-id session-id
                                     :request-id journal-id
                                     :submission-scope :web
                                     :steer? steer?
                                     :stream? true}))]
         (streaming/send-sse-chunk! ctx
                                    (cond-> {:id stream-id
                                     :object "chat.completion.chunk"
                                     :session_id session-id
                                     :provider provider
                                     :model model
                                     :choices [{:index 0
                                                :delta {:role "assistant"}
                                                :finish_reason nil}]}
                                      request-id (assoc :request_id request-id)))
         (loop [result-value nil
                result-ch* result-ch
                terminal? false
                fallback-ch nil]
           (when (streaming/open? ctx)
             (let [ports (cond-> [events-ch]
                           result-ch* (conj result-ch*)
                           fallback-ch (conj fallback-ch))
                   [value port] (async/alts!! ports)]
               (cond
                 (= port result-ch*)
                 (if-let [error (:error value)]
                   (let [api-error (errors/domain-error->api-error error)
                         code (:error (ex-data api-error))]
                     (streaming/send-sse-error! ctx (or code "stream_error")
                                                (if code (.getMessage ^Throwable api-error) "Stream failed"))
                     (streaming/send-sse-done! ctx))
                   (if terminal?
                     (finish! ctx value)
                     (recur value nil terminal? (async/timeout final-fallback-ms))))

                 (= port fallback-ch)
                 (finish! ctx result-value)

                 (= port events-ch)
                 (if-let [event (:payload (streaming/check-message! value))]
                   (if (and journal-id (not= journal-id (:request-id event)))
                     (recur result-value result-ch* terminal? fallback-ch)
                     (do
                     (send-event! ctx event)
                     (let [terminal?* (or terminal?
                                          (chat-stream-terminal-event? event session-id))]
                       (if (and result-value terminal?*)
                         (finish! ctx result-value)
                         (recur result-value result-ch* terminal?* fallback-ch)))))
                   (when result-value
                     (finish! ctx result-value))))))))))))

(defn- web-journal-id [session-id request-id]
  (str "web:" (security/sha256-hex (security/canonical-json [session-id request-id]))))

(defn- normalize-chat-request [body]
  (let [messages (:messages body)
        prompt (:prompt body)
        session-id (:session_id body)
        request-id (:request_id body)
        opts {:session-id session-id
              :request-id request-id
              :journal-id (when request-id (web-journal-id session-id request-id))
              :steer? (true? (:steer body))
              :stream? (true? (:stream body))}]
    (when (and request-id (or (str/blank? request-id) (str/blank? session-id)))
      (throw (errors/api-error 400 "bad_request" "A non-blank request_id requires session_id")))
    (when (and (:steer? opts) (nil? request-id))
      (throw (errors/api-error 400 "bad_request" "Steering requires request_id and session_id")))
    (when (and messages prompt)
      (throw (errors/api-error 400 "bad_request" "Provide either messages or prompt, not both")))
    (cond
      (some? messages)
      (assoc opts :messages messages)

      (some? prompt)
      (do
        (when (str/blank? prompt)
          (throw (errors/api-error 400 "bad_request" "prompt must not be blank")))
        (assoc opts :messages [{:role "user" :content prompt}]))

      :else
      (throw (errors/api-error 400 "bad_request" "Expected messages vector or prompt string")))))

(defn completions-response
  "Ring-style handler for POST /v1/chat/completions."
  [system request]
  (let [{:keys [messages session-id request-id journal-id stream? steer?] :as opts}
        (normalize-chat-request (h/read-json-body request))]
    (h/ensure-session-exists! system session-id)
    (if stream?
      (stream-response system request opts)
      (let [result (chat/run! system {:messages messages :session-id session-id :request-id journal-id
                                      :submission-scope :web :steer? steer?})]
        (responses/json-response 200
                                 (with-answer-wait (openai-style-completion system session-id request-id
                                                                           (:content result) (:usage result))
                                                   result))))))

(defn current-answer-wait-response [system _request session-id]
  (h/ensure-session-exists! system session-id)
  (responses/json-response 200 {:data (some-> (waits/selected-wait (:store system) session-id user-answer/web-scope)
                                             user-answer/public-state)}))

(defn answer-wait-response [system _request session-id wait-id]
  (h/ensure-session-exists! system session-id)
  (responses/json-response
   200 {:data (-> (waits/get-wait (:store system) wait-id)
                  (waits/require-scoped! session-id user-answer/web-scope wait-id)
                  user-answer/public-state)}))

(defn settle-answer-wait-response [system request session-id wait-id]
  (h/ensure-session-exists! system session-id)
  (let [opts (user-answer/answer-options system session-id user-answer/web-scope wait-id (h/read-json-body request))
        {:keys [request-id content usage] :as result} (chat/run! system opts)]
    (responses/json-response 200 (with-answer-wait (openai-style-completion system session-id request-id content usage)
                                                   result))))

(defn cancel-answer-wait-response [system _request session-id wait-id]
  (h/ensure-session-exists! system session-id)
  (responses/json-response 200 {:data (user-answer/public-state
                                       (user-answer/cancel! system session-id user-answer/web-scope wait-id))}))

(defn stop-response
  [system request]
  (let [body (h/read-json-body request)
        session-id (:session_id body)]
    (h/ensure-session-exists! system session-id)
    (board/cancel-team! (:store system) session-id)
    (responses/json-response 200
                             {:data (chat/cancel-session! system session-id)})))

(defn request-response [system request session-id request-id]
  (h/ensure-session-exists! system session-id)
  (let [store (:store system)
        direct (requests/get-request store request-id)
        found (if (= session-id (:session-id direct)) direct
                  (requests/get-request store (web-journal-id session-id request-id)))]
    (when-not (= session-id (:session-id found))
      (throw (errors/api-error 404 "request_not_found" "Chat request not found")))
    (let [query (get-in request [:parameters :query])
          {:keys [invocations next-after]} (invocations/page store session-id (:request-id found) query)
          wait (waits/for-request store session-id (:request-id found))
          live (chat/session-state system session-id)
          state (cond-> (select-keys found [:request-id :session-id :phase :attempt-id :branch-leaf-id
                                           :created-at :started-at :settled-at])
                  (and (= :active (:phase found)) (= (:request-id found) (:active-request-id live))
                       (:stop-requested? live)) (assoc :stop-requested? true))]
      (responses/json-response
       200 (cond-> (assoc (invocations/wait-phases store session-id (:request-id found))
                           :data (assoc state :stop-reason (get-in found [:result :stop-reason]))
                           :invocations invocations)
             (waits/scope-matches? wait user-answer/web-scope) (assoc :user-answer-wait (user-answer/public-state wait))
             next-after (assoc :next-after next-after))))))
