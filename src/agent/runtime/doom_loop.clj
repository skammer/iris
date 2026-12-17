(ns agent.runtime.doom-loop
  "Per-run repeated tool-call guard."
  (:require
   [agent.mcp.result :as mcp-result]
   [agent.security :as security]
   [agent.tools.core :as tools]
   [agent.tools.outcome :as outcome]
   [clojure.string :as str]))

(def default-config
  {:enabled? true
   :threshold 3
   :window-size 16
   :sequence-threshold 3
   :sequence-window-size 24
   :max-sequence-length 8})

(def hit-window-ms (* 10 60 1000))

(defn register-hit! [hits session-id now]
  ;; Retain only the three timestamps needed for the rolling threshold.
  (let [cutoff (- now hit-window-ms)
        current (swap! hits
                       (fn [sessions]
                         (-> (reduce-kv (fn [m id times]
                                          (let [recent (filterv #(> % cutoff) times)]
                                            (if (seq recent) (assoc m id recent) m)))
                                        {} sessions)
                             (update session-id #(vec (take-last 3 (conj (or % []) now)))))))]
    (count (get current session-id))))

(defn normalize-config
  [config]
  (merge default-config (or config {})))

(defn enabled?
  [config]
  (true? (:enabled? (normalize-config config))))

(defn new-state []
  {:recent []
   :recent-steps []
   :last-results {}
   :outcomes {}})

(declare canonical-value)

(defn- canonical-map [m]
  [:map (->> m
             (map (fn [[k v]]
                    [(canonical-value k)
                     (canonical-value v)]))
             (sort-by pr-str)
             vec)])

(defn- canonical-set [s]
  [:set (->> s
             (map canonical-value)
             (sort-by pr-str)
             vec)])

(defn- canonical-value [value]
  (cond
    (map? value) (canonical-map value)
    (set? value) (canonical-set value)
    (sequential? value) [:seq (mapv canonical-value value)]
    (keyword? value) [:keyword (namespace value) (name value)]
    (symbol? value) [:symbol (namespace value) (name value)]
    :else value))

(defn canonical-input [input mcp?]
  (pr-str (canonical-value (tools/effect-input {:source (if mcp? :mcp :builtin)} input))))

(defn normalize-tool-name [tool-name]
  (cond
    (keyword? tool-name) (name tool-name)
    (string? tool-name) (str/trim tool-name)
    :else (str tool-name)))

(defn fingerprint
  [{:keys [tool-name input mcp?]}]
  (let [name (normalize-tool-name tool-name)]
    (security/sha256-hex (pr-str [name (canonical-input input mcp?)]))))

(defn tool-calls
  [step mcp-tool-names]
  (->> (:directives step)
       (keep (fn [directive]
               (when (= :tool-call (some-> (:type directive) keyword))
                 (let [{:keys [tool-name input]} (:payload directive)
                       mcp? (contains? mcp-tool-names (keyword tool-name))
                       call {:tool-name (normalize-tool-name tool-name) :input input :mcp? mcp?}]
                   (assoc call
                          :fingerprint (fingerprint call)
                          :canonical-input (canonical-input input mcp?))))))))

(defn record-call
  [state config call]
  (let [{:keys [threshold window-size]} (normalize-config config)
        recent (conj (vec (:recent state)) call)
        recent* (vec (take-last window-size recent))
        count* (count (filter #(= (:fingerprint call) (:fingerprint %)) recent*))
        state* (assoc state :recent recent*)]
    {:state state*
     :detected? (>= count* threshold)
     :count count*
     :detection :identical-call
     :call call
     :last-result (get-in state [:last-results (:fingerprint call)])}))

(defn- step-signature [calls]
  (->> calls
       (map :fingerprint)
       sort
       vec))

(defn- repeated-tail [steps threshold max-length]
  (let [step-count (count steps)
        max-period (min max-length (quot step-count threshold))]
    (some (fn [period]
            (let [pattern (subvec steps (- step-count period))
                  repeated (vec (mapcat identity (repeat threshold pattern)))
                  tail (subvec steps (- step-count (count repeated)))]
              (when (= repeated tail)
                {:sequence-length period
                 :sequence pattern})))
          (range 1 (inc max-period)))))

(defn- record-step [state config calls]
  (let [{:keys [sequence-threshold sequence-window-size max-sequence-length]}
        (normalize-config config)
        signature (step-signature calls)]
    (if (empty? signature)
      {:state state :detected? false}
      (let [recent (conj (vec (:recent-steps state)) signature)
            recent* (vec (take-last sequence-window-size recent))
            repeated (repeated-tail recent* sequence-threshold max-sequence-length)]
        (cond-> {:state (assoc state :recent-steps recent*)
                 :detected? (boolean repeated)
                 :detection :repeated-sequence
                 :count (when repeated sequence-threshold)}
          repeated (merge repeated
                          {:call (first calls)
                           :last-result (get-in state [:last-results (:fingerprint (first calls))])}))))))

(defn check-step
  [state config step mcp-tool-names]
  (if-not (enabled? config)
    {:state state :detected? false}
    (let [calls (tool-calls step mcp-tool-names)
          call-check (reduce (fn [{:keys [state detected?] :as acc} call]
                               (if detected?
                                 acc
                                 (record-call state config call)))
                             {:state state :detected? false}
                             calls)]
      (if (:detected? call-check)
        call-check
        (record-step (:state call-check) config calls)))))


(defn- successful-result? [receipt]
  (let [result (:result receipt)]
    (and (contains? #{:ok :completed :succeeded} (keyword (:status receipt)))
         (contains? receipt :result)
         (or (mcp-result/receipt? receipt)
             (and (not (outcome/returned-error (:tool-name receipt) result))
                  (not (and (map? result)
                            (or (:error result)
                                (and (number? (:exit result)) (not (zero? (:exit result))))
                                (and (number? (:status result)) (>= (:status result) 400))
                                (contains? #{:error :failed :denied "error" "failed" "denied"}
                                           (:status result))))))))))

(defn- outcome-value [{:keys [tool-name result] :as receipt}]
  (if (mcp-result/receipt? receipt)
    (dissoc (mcp-result/recoverable result) :isError)
    (case (normalize-tool-name tool-name)
      ("web_search" "web_extract")
      (if (map? result)
        (dissoc result :request-id :response-time)
        result)
      "http" (if (and (map? result) (contains? result :status))
               (select-keys result [:status :body])
               result)
      "bash" (if (and (map? result) (contains? result :exit))
               (select-keys result [:exit :stdout :stderr :stdout-truncated? :stderr-truncated?])
               result)
      result)))

(defn- result-summary [receipt]
  (cond-> (select-keys receipt [:status :error-type])
    (number? (get-in receipt [:result :exit])) (assoc :exit (get-in receipt [:result :exit]))
    (and (= "http" (normalize-tool-name (:tool-name receipt)))
         (number? (get-in receipt [:result :status])))
    (assoc :http-status (get-in receipt [:result :status]))))

(defn observe-results
  "Credit changed successful results as progress. Never let changing error text
   or receipt telemetry reset the guard. Kernel receipts follow directive order."
  [state step receipts mcp-tool-names]
  (let [executed (keep (fn [[directive receipt]]
                             (when (and receipt (= :tool-call (some-> (:type directive) keyword)))
                               (let [call (:payload directive)
                                     mcp? (contains? mcp-tool-names (keyword (:tool-name call)))]
                                 [(fingerprint (assoc call :mcp? mcp?)) receipt])))
                           (map vector (:directives step) receipts))
        observations (keep (fn [[key receipt]]
                             (when (successful-result? receipt)
                               [key (security/sha256-hex (pr-str (canonical-value (outcome-value receipt))))]))
                           executed)
        changed (set (keep (fn [[key value]]
                             (when (and (contains? (:outcomes state) key)
                                        (not= value (get-in state [:outcomes key])))
                               key))
                           observations))
        ;; Keep the current execution as the first sample of the new outcome.
        recent (->> (:recent state)
                    reverse
                    (reduce (fn [{:keys [seen] :as acc} call]
                              (let [key (:fingerprint call)]
                                (if (and (contains? changed key) (contains? seen key))
                                  acc
                                  (-> acc (update :seen conj key) (update :calls conj call)))))
                            {:seen #{} :calls []})
                    :calls reverse vec)
        live-keys (set (map :fingerprint recent))]
    (cond-> (assoc state :recent recent
                   :last-results (select-keys (into (:last-results state)
                                                    (map (fn [[key receipt]] [key (result-summary receipt)]))
                                                    executed)
                                               live-keys)
                   :outcomes (select-keys (into (or (:outcomes state) {}) observations) live-keys))
      (seq changed) (assoc :recent-steps []))))
