(ns agent.llm.fallback
  "Ordered fallback for generation only; embeddings retain their original space."
  (:require
   [agent.llm.attachments :as attachments]
   [agent.llm.core :as llm]
   [agent.runtime.cancel :as cancel]
   [agent.runtime.context-pack :as context-pack]))

(defn- positive-limit [limit]
  (when (and (number? limit) (pos? limit)) (long limit)))

(defn- prepare-fallback-request [client request]
  (if-not (satisfies? llm/ILLMProvider client)
    request
    (let [{:keys [model max-tokens tools cancellation-token]} (llm/request->completion-opts request)
          capabilities (llm/get-capabilities client model)
          context-window (positive-limit (:context-window capabilities))
          output-limit (positive-limit (:max-output-tokens capabilities))
          requested-output (positive-limit max-tokens)
          output-cap (when (or requested-output output-limit context-window)
                       (apply min (remove nil?
                                          [(or requested-output output-limit 1024)
                                           output-limit
                                           (when context-window (max 1 (quot context-window 2)))])))
          meter (get-in (last (:messages request)) [:metadata :runtime/meter])
          request* (cond-> request
                     meter (update :messages #(pop (vec %)))
                     output-cap (assoc :max-tokens output-cap))]
      (if context-window
        (let [packed (context-pack/pack-context
                      {:messages (:messages request*)
                       :meter meter
                       :project-for-budget #(attachments/budget-messages % capabilities)
                       :tools tools
                       :hard-context-tokens context-window
                       :cancellation-token cancellation-token
                       :config {:max-context-tokens context-window
                                :reserve-output-tokens output-cap
                                :summary-max-tokens (min 256 (max 16 (quot context-window 16)))}})]
          (when (:over-budget? packed)
            (throw (llm/llm-error :context-overflow "Request exceeds the fallback model context window"
                                  {:source :fallback-budget :model model
                                   :context-window context-window :tokens (:tokens-after packed)})))
          (assoc request* :messages (context-pack/request-messages packed)))
        request*))))

(defn- invoke-chain [candidates request]
  (loop [[candidate & remaining] candidates
         attempts []]
    (let [token (:cancellation-token (llm/request->completion-opts request))
          _ (cancel/throw-if-cancelled! token)
          {:keys [provider model client]} candidate
          emitted? (atom false)
          request* (if (seq attempts)
                     (-> request
                         (dissoc :api :extra-body :cache-control :cache_control)
                         (assoc :model model)
                         (update :opts #(-> %
                                            (dissoc :api :extra-body :cache-control :cache_control)
                                            (assoc :model model))))
                     request)
          guard (fn [callback]
                  (fn [delta]
                    (cancel/throw-if-cancelled! token)
                    (reset! emitted? true)
                    (callback delta)))
          request* (reduce
                    (fn [r k]
                      (if-let [callback (or (get r k) (get-in r [:opts k]))]
                        (-> r (assoc k (guard callback))
                            (assoc-in [:opts k] (guard callback)))
                        r))
                    request* [:on-content-delta :on-thinking-delta])
          result (try
                   (let [candidate-request (if (seq attempts) (prepare-fallback-request client request*) request*)
                         _ (when-let [record! (and (seq attempts) (:on-fallback-attempt request*))]
                             (record! {:provider provider :model model
                                       :provider-type (get-in client [:config :type])
                                       :messages (:messages candidate-request)}))
                         _ (cancel/throw-if-cancelled! token)
                         turn (llm/invoke client (dissoc candidate-request :on-fallback-attempt))]
                     (cancel/throw-if-cancelled! token)
                     {:turn turn})
                   (catch Exception e {:error e}))
          attempt {:provider provider
                   :model (if (seq attempts) model (or (:model request) model))}
          attempts* (conj attempts (cond-> attempt
                                   (:error result)
                                   (assoc :status :failed
                                          :error-type (or (:type (ex-data (:error result)))
                                                          (.getName (class (:error result)))))))]
      (if-let [error (:error result)]
        (if (and (seq remaining) (not @emitted?) (not (cancel/cancelled? token))
                 (or (= :fallback-budget (:source (ex-data error))) (llm/retryable-exception? error)))
          (recur remaining attempts*)
          (throw (ex-info (.getMessage error)
                          (assoc (ex-data error) :llm-attempts attempts*) error)))
        (assoc (:turn result)
               :provider provider :model (:model attempt)
               :llm-attempts (conj attempts (assoc attempt :status :succeeded)))))))

(defrecord FallbackProvider [candidates]
  llm/ILLMProvider
  (complete [this messages opts] (llm/complete-via-invoke this messages opts))
  (stream [this messages opts] (llm/stream-via-invoke this messages opts))
  (embed [_ text opts] (llm/embed (:client (first candidates)) text opts))
  (list-models [_] (llm/list-models (:client (first candidates))))
  (get-capabilities [_ model] (llm/get-capabilities (:client (first candidates)) model))
  (estimate-cost [_ messages model]
    (llm/estimate-cost (:client (first candidates)) messages model))
  llm/ILLMProviderInvoke
  (invoke [_ request] (invoke-chain candidates request))
  (generate [this messages opts] (llm/invoke this (assoc opts :messages messages)))
  llm/ILLMProviderWithHealth
  (health-check [_] (llm/health-check (:client (first candidates)))))
