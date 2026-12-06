(ns agent.runtime.tools
  "Runtime tool batch execution. Validates planner tool calls, applies routing
   and approval policy, runs tools sequentially or in parallel, and returns
   receipts/events the loop can feed back to the model."
  (:require
   [agent.mcp.result :as mcp-result]
   [agent.runtime.calls :as calls]
   [agent.runtime.cancel :as cancel]
   [agent.runtime.events :as runtime-events]
   [agent.runtime.messages :as messages]
   [agent.tools.core :as tools]
   [agent.tools.outcome :as outcome]
   [agent.util :as util]
   [clojure.set :as set])
  (:import
   (java.util.concurrent Callable ExecutionException ExecutorCompletionService Executors TimeUnit)))

(def ^:private default-mode :policy)
(def ^:private default-max-parallelism 6)

(defn- now-ns [] (System/nanoTime))

(defn- normalize-tool-name [value]
  (cond
    (keyword? value) value
    (string? value) (keyword value)
    :else value))

(def ^:private cancelled? cancel/cancelled?)

(def ^:private event! runtime-events/emit!)

(defn- error-result [preflight ex]
  (let [data (ex-data ex)
        message (.getMessage ex)]
    (cond-> {:source-index (:source-index preflight)
             :tool-call-id (:tool-call-id preflight)
             :tool-name (:tool-name preflight)
             :status :error
             :error-type (:type data)
             :error message
             :error-data (dissoc data :preflight)
             :input (:input preflight)
             :terminate? false}
      (:result data) (assoc :result (:result data))
      (and (= :approval-required (:type data)) (get-in preflight [:description :mcp-contract]))
      (vary-meta assoc :mcp-contract (get-in preflight [:description :mcp-contract]))
      (get-in data [:result :output-ref]) (assoc :output-ref (get-in data [:result :output-ref]))
      (or (:reason data) message)
      (assoc :reason (or (:reason data) message)))))

(defn- event-base [preflight]
  (let [context (:context preflight)]
    (if-let [session-id (:session-id context)]
      {:entity-type :session
       :entity-id session-id
       :request-id (:request-id context)}
      {:entity-type :tool
       :entity-id (some-> (:tool-name preflight) name)
       :request-id (:request-id context)})))

(defn- receipt-payload [result status]
  ;; The execution context contains process-local callbacks and authorization.
  (let [result (cond-> result (:call result) (update :call dissoc :context))]
    (cond-> {:tool-name (name (or (:tool-name result) :unknown))
             :tool-call-id (:tool-call-id result)
             :status status
             :tool-call (:call result)
             :receipt result}
      (:duration-ms result) (assoc :duration-ms (:duration-ms result))
      (:error result) (assoc :error (:error result))
      (:error-type result) (assoc :error-type (:error-type result))
      (:reason result) (assoc :reason (:reason result)))))

(defn- error-event-status [result]
  (if (contains? #{:tool-blocked :permission-denied :path-not-allowed :cron-action-not-authorized}
                 (:error-type result))
    "denied"
    "error"))

(defn- tool-result-message [result]
  {:role "tool"
   :tool-call-id (:tool-call-id result)
   :name (some-> (:tool-name result) name)
   :content (cond
              (mcp-result/receipt? result) (messages/tool-output-content result)

              (= :ok (:status result))
              (or (:result-text result)
                  (get-in result [:result :result-text])
                  (util/result-content (:result result)))

              :else
              (or (get-in result [:result :result-text])
                  (util/result-content
                   (cond-> {:error (:error result)
                            :type (some-> (:error-type result) name)}
                     (:reason result) (assoc :reason (:reason result))
                     (contains? result :result) (assoc :result (:result result))))))})

(defn- allowed-tool? [context tool-name]
  (let [allowed (set (map normalize-tool-name (:allowed-tools context)))]
    (or (not (contains? context :allowed-tools))
        (contains? allowed tool-name)
        (contains? allowed :*))))

(defn- enforce-permissions! [description context]
  (let [required (:required-permissions description #{})
        actual (set (:permissions context))]
    (when-not (set/subset? required actual)
      (throw (tools/permission-error required actual)))))

(defn- preflight-tool-call
  [registry call context opts source-index]
  (cancel/throw-if-cancelled! opts)
  (let [tool-name (normalize-tool-name (or (:tool-name call) (:name call)))
        tool (or (tools/get-tool registry tool-name)
                 (throw (tools/tool-error :tool-not-found
                                          (str "Unknown tool: " tool-name)
                                          {:tool-name tool-name})))
        description (tools/describe tool)
        input (calls/call-input call)
        context* (tools/create-execution-context (merge context (:context call)))]
    (when-not (allowed-tool? context* tool-name)
      (throw (tools/tool-error :tool-blocked
                               "Tool not allowed in this capability bundle"
                               {:tool-name tool-name
                                :allowed-tools (vec (:allowed-tools context*))})))
    (enforce-permissions! description context*)
    (let [validated-input ((:validate-fn tool) input)
          preflight {:source-index source-index
                     :tool-call-id (calls/call-id source-index call)
                     :tool-name tool-name
                     :tool tool
                     :description description
                     :input validated-input
                     :context context*
                     :sensitive? (boolean ((:sensitive-fn tool) validated-input))
                     :call call}
          hook-ctx {:tool description
                    :tool-call call
                    :input validated-input
                    :context context*}]
      (try
        ;; Approval is enforced authoritatively in tools.core/execute-tool, not
        ;; here. Running it twice through divergent code paths (allow-on-ambiguous
        ;; vs block-on-ambiguous) was the double-tool-enforcement bug.
        (when-let [decision (when-let [before (:before-tool-call opts)]
                              (before hook-ctx))]
          (when (:block decision)
            (throw (tools/tool-error :tool-blocked
                                     (or (:reason decision) "Tool execution blocked")
                                     {:tool-name tool-name}))))
        preflight
        (catch Exception e
          (throw (ex-info (.getMessage e)
                          (assoc (ex-data e) :preflight preflight)
                          e)))))))

(defn- update-fn [sink preflight]
  (fn [payload]
    (event! sink
            :tool-execution-update
            (event-base preflight)
            (merge {:tool-name (name (:tool-name preflight))
                    :tool-call-id (:tool-call-id preflight)}
                   (if (map? payload) payload {:value payload})))))

(defn- settle-tool! [opts context description intent? result]
  (let [result (if-let [preserve! (:preserve-result! opts)] (preserve! context result) result)]
    (when (and intent? (:settle-tool-intent! opts))
      (try
        ((:settle-tool-intent! opts) context description result)
        (catch Exception e
          (throw (ex-info "Required tool settlement failed"
                          {:type :chat-persistence-failed :operation :settle-tool-effect} e)))))
    result))

(defn- execute-preflight! [registry preflight opts]
  (cancel/throw-if-cancelled! opts)
  (let [sink (:event-sink opts)
        start (now-ns)
        intent? (volatile! false)
        ;; :preflighted? tells execute-tool that allow-list/permission/validation
        ;; already ran here and that this layer owns the tool-execution events
        ;; (it carries tool-call-id/source-index that chat + UI correlate on).
        ;; execute-tool still enforces approval and runs its registry hooks.
        execution (assoc (:context preflight) :tool-call-id (:tool-call-id preflight))
        context* (assoc execution
                        :preflighted? true
                        :preflight-tool (:tool preflight)
                        :record-tool-intent!
                        (when (some? (:tool-step execution))
                          (when-let [record! (:record-tool-intent! opts)]
                            (fn [description input]
                              (cancel/throw-if-cancelled! opts)
                              (try
                                (let [recorded (record! execution description input)]
                                  (vreset! intent? true)
                                  recorded)
                                (catch Exception e
                                  (if (= :effect-already-recorded (:type (ex-data e)))
                                    (throw e)
                                    (throw (ex-info "Required tool intent failed"
                                                    {:type :chat-persistence-failed :operation :record-tool-effect}
                                                    e))))))))

                        :cancellation-token (cancel/cancellation-token opts)
                        :save-tool-output! (when-let [save! (:save-tool-output! opts)]
                                             #(save! (assoc execution :tool-name (:tool-name preflight)) %))
                        :on-tool-update (update-fn sink preflight)
                        :tool-update! (update-fn sink preflight))]
    (event! sink
            :tool-execution-start
            (event-base (assoc preflight :context context*))
            {:tool-name (name (:tool-name preflight))
             :tool-call-id (:tool-call-id preflight)
             :source-index (:source-index preflight)})
    (let [result
          (try
            (let [raw-result (tools/execute-tool registry (:tool-name preflight) (:input preflight) context*)
                  result* (merge (outcome/result-fields (:tool-name preflight) raw-result)
                                 {:source-index (:source-index preflight)
                                  :tool-call-id (:tool-call-id preflight)
                                  :tool-name (:tool-name preflight)
                                  :input (:input preflight)
                                  :terminate? (and (not (mcp-result/wrapped? raw-result))
                                                   (true? (:terminate raw-result)))
                                  :duration-ms (util/duration-ms start)})
                  override (when-let [after (:after-tool-call opts)]
                             (try
                               (after (assoc preflight
                                             :context context*
                                             :result result*
                                             :duration-ms (:duration-ms result*)))
                               (catch Exception e
                                 {:diagnostics [{:code :after-tool-call-failed :message (.getMessage e)}]})))]
              (cond-> result*
                (contains? override :result) (assoc :result (:result override))
                (contains? override :status) (assoc :status (:status override))
                (contains? override :terminate?) (assoc :terminate? (:terminate? override))
                (contains? override :terminate) (assoc :terminate? (:terminate override))
                (:diagnostics override) (assoc :diagnostics (:diagnostics override))))
            (catch Exception e
              (when (= :chat-persistence-failed (:type (ex-data e))) (throw e))
              (let [error (if (and (instance? InterruptedException e) (cancelled? opts))
                            (cancel/cancelled-error)
                            e)]
                (assoc (error-result preflight error) :duration-ms (util/duration-ms start)))))
          result (settle-tool! opts context* (:description preflight) @intent? result)
          publish! (fn []
                     (try
                       (event! sink :tool-execution-end
                               (event-base (assoc result :context context*))
                               (receipt-payload (assoc result :call (:call preflight)) (name (:status result))))
                       result
                       (catch Exception e
                         (when (= :chat-persistence-failed (:type (ex-data e))) (throw e))
                         (update result :diagnostics (fnil conj [])
                                 {:code :tool-event-publication-failed :message (.getMessage e)}))))]
      (if-let [complete! (:complete-tool! opts)]
        (complete! result publish!)
        (publish!)))))

(defn- emit-preflight-error! [sink preflight result]
  (event! sink
          :tool-execution-end
          (event-base preflight)
          (receipt-payload result (error-event-status result))))

(defn- execution-mode-for [preflight opts]
  (normalize-tool-name
   (or (:execution-mode (:call preflight))
       (get-in opts [:tool-execution-modes (:tool-name preflight)])
       (:execution-mode (:description preflight))
       (:mode opts)
       default-mode)))

(defn- legacy-sequential? [preflight opts]
  (= :sequential (execution-mode-for preflight opts)))

(defn- preflight-or-error [registry call context opts idx]
  (try
    (preflight-tool-call registry call context opts idx)
    (catch Exception e
      (merge {:source-index idx
              :tool-call-id (calls/call-id idx call)
              :tool-name (normalize-tool-name (or (:tool-name call) (:name call)))
              :input (calls/call-input call)
              :context (tools/create-execution-context (merge context (:context call)))
              :call call}
             (:preflight (ex-data e))
             {:preflight-error e}))))

(defn- finalize-results [results]
  (let [ordered (sort-by :source-index results)]
    {:results (vec ordered)
     :messages (mapv tool-result-message ordered)
     :terminate? (and (seq ordered) (every? :terminate? ordered))}))

(defn- stopped-receipt [opts preflight]
  (let [result (error-result preflight (cancel/cancelled-error))]
    (emit-preflight-error! (:event-sink opts) preflight result)
    result))

(defn- execute-sequential! [registry preflights opts]
  (mapv (fn [preflight]
          (if (and (:settle-cancelled? opts) (cancelled? opts))
            (stopped-receipt opts preflight)
            (do
              (cancel/throw-if-cancelled! opts)
              (if-let [error (:preflight-error preflight)]
                (let [result (error-result preflight error)]
                  (emit-preflight-error! (:event-sink opts) preflight result)
                  result)
                (try
                  (execute-preflight! registry preflight opts)
                  (catch Exception e
                    (if (and (:settle-cancelled? opts) (= :chat-cancelled (:type (ex-data e))))
                      (stopped-receipt opts preflight)
                      (throw e))))))))
        preflights))

(defn- execute-parallel! [registry preflights opts]
  (let [errors (filterv :preflight-error preflights)
        ready (remove :preflight-error preflights)
        max-parallelism (max 1 (long (or (:max-parallelism opts)
                                         default-max-parallelism)))
        pool-size (max 1 (min (count ready) max-parallelism))
        pool (Executors/newFixedThreadPool pool-size)
        ecs (ExecutorCompletionService. pool)
        futures (atom [])
        completed (atom {})
        sealed? (volatile! false)
        lock (Object.)
        worker-opts (assoc opts
                           :event-sink (fn [event]
                                         (when-not @sealed? (util/emit! (:event-sink opts) event)))
                           :complete-tool! (fn [result publish!]
                                             (let [idx (:source-index result)
                                                   track? (locking lock
                                                            (when-not @sealed?
                                                              (swap! completed assoc idx result)
                                                              true))]
                                               (if track?
                                                 (let [published (publish!)]
                                                   (swap! completed assoc idx published)
                                                   published)
                                                 result))))]
    (try
      (doseq [preflight ready]
        (cancel/throw-if-cancelled! opts)
        (swap! futures conj
               (.submit ecs ^Callable #(execute-preflight! registry preflight worker-opts))))
      (loop [remaining (count ready)
             results (mapv (fn [preflight]
                             (let [result (error-result preflight (:preflight-error preflight))]
                               (emit-preflight-error! (:event-sink opts) preflight result)
                               result))
                           errors)]
        (if (zero? remaining)
          results
          (if-let [future (.poll ecs 100 TimeUnit/MILLISECONDS)]
            (let [_ (cancel/throw-if-cancelled! opts)
                  result (try (.get future)
                              (catch ExecutionException e (throw (.getCause e))))]
              (recur (dec remaining) (conj results result)))
            (do
              (cancel/throw-if-cancelled! opts)
              (recur remaining results)))))
      (catch Exception e
        (let [stopped? (or (= :chat-cancelled (:type (ex-data e))) (cancelled? opts))]
          (when stopped?
            (doseq [future @futures]
              (.cancel future true))
            (.shutdownNow pool))
          (if (and stopped? (:settle-cancelled? opts))
            (do
              (.awaitTermination pool 5 TimeUnit/SECONDS)
              (let [snapshot (locking lock
                               (vreset! sealed? true)
                               @completed)]
                (mapv #(or (get snapshot (:source-index %))
                           (stopped-receipt opts %))
                      preflights)))
            (throw e))))
      (finally
        (when-not (.isShutdown pool)
          (.shutdown pool)
          (.awaitTermination pool 5 TimeUnit/SECONDS))))))

(defn- approval-sensitive-call? [preflight]
  (or (:sensitive? preflight)
      (true? (get-in preflight [:description :approval-sensitive?]))))

(defn- activates-tools-call? [preflight]
  (true? (get-in preflight [:description :activates-tools?])))

(defn- batch-forces-sequential? [preflights]
  (some #(or (approval-sensitive-call? %)
             (activates-tools-call? %))
        preflights))

(defn- parallel-safe-preflight? [preflight opts]
  (and (not (:preflight-error preflight))
       (not (legacy-sequential? preflight opts))
       (not (approval-sensitive-call? preflight))
       (not (activates-tools-call? preflight))
       (tools/parallel-safe-call? (:description preflight) (:input preflight))))

(defn- sequential-batches [preflights]
  (mapv (fn [preflight] [:sequential [preflight]]) preflights))

(defn- batches [preflights opts]
  (cond
    (<= (count preflights) 1)
    (sequential-batches preflights)

    (= :sequential (normalize-tool-name (:mode opts)))
    (sequential-batches preflights)

    (batch-forces-sequential? preflights)
    (sequential-batches preflights)

    :else
    (loop [xs preflights
           acc []]
      (if (empty? xs)
        acc
        (if (parallel-safe-preflight? (first xs) opts)
          (let [[safe* rest*] (split-with #(parallel-safe-preflight? % opts) xs)
                safe* (vec safe*)]
            (recur rest*
                   (conj acc [(if (> (count safe*) 1) :parallel :sequential) safe*])))
          (recur (rest xs) (conj acc [:sequential [(first xs)]])))))))

(defn execute-batch!
  ([registry calls context] (execute-batch! registry calls context {}))
  ([registry calls context opts]
   (let [opts* (update opts :mode #(normalize-tool-name (or % default-mode)))
         _ (cancel/throw-if-cancelled! opts*)
         preflights (mapv (fn [[idx call]]
                            (preflight-or-error registry call context opts* idx))
                          (map-indexed vector calls))
         results (mapv identity
                       (mapcat (fn [[mode batch]]
                                 (case mode
                                   :sequential (execute-sequential! registry batch opts*)
                                   :parallel (execute-parallel! registry batch opts*)))
                               (batches preflights opts*)))]
     (finalize-results results))))
