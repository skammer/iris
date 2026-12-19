(ns agent.runtime.context-pack
  "Per-call LLM context shrinking."
  (:require
   [agent.llm.messages :as llm-messages]
   [agent.runtime.compaction-plan :as compaction-plan]
   [agent.runtime.schema :as runtime-schema]
   [agent.runtime.messages :as runtime-messages]
   [agent.runtime.tokens :as tokens]
   [agent.util :as util]
   [clojure.string :as str]))

(def ^:private default-config
  {:max-context-tokens 8192
   :reserve-output-tokens 1024
   :warning-threshold 0.8
   :destructive-threshold 1.0
   :tool-result-truncate-chars 2000})

(defn- role [message]
  (cond
    (keyword? (:role message)) (name (:role message))
    (string? (:role message)) (:role message)
    :else (str (:role message))))

(defn- block-tokens [{:keys [type detail source] :as block}]
  (case type
    :image (+ (if (= "low" (some-> detail name)) 128 1024)
              (tokens/estimate (:filename block)))
    (:audio :video :file) (+ (if (= :base64 (:type source)) 2048 512)
                             (tokens/estimate (:filename block)))
    :thinking 0
    (tokens/estimate (dissoc block :raw :annotations :output-ref :status))))

(defn message-tokens [message]
  (+ 5 (transduce (map block-tokens) + 0 (:content message))))

(defn- messages-tokens [messages]
  (transduce (map message-tokens) + 0 messages))

(defn- tools-tokens [tools]
  (tokens/estimate (or tools [])))

(defn- meter-note [{:keys [step step-limit usage elapsed-ms compaction edit] :as data} total window reserve]
  (let [{:keys [prompt-tokens cached-tokens completion-tokens cost-usd]} usage]
    (llm-messages/message->internal
     {:role "user"
      :metadata {:context/advisory? true :runtime/meter data}
      :content (str "[iris] step " (inc step) (when step-limit (str "/" step-limit))
                    " | context ~" (- total reserve) "/" window " tokens"
                    " | remaining ~" (max 0 (- window total)) " after " reserve " output reserve"
                    (when compaction
                      (str " | compact " (name (:status compaction)) ", ~" (:saved-tokens compaction) " tokens freed"))
                    (when edit
                      (if (= :stale (:status edit))
                        " | replace skipped (context changed, read again)"
                        (let [n (:saved-tokens edit)]
                          (str " | replace applied, ~" (abs n) " tokens " (if (neg? n) "added" "freed")))))
                    (when prompt-tokens (str " | total in " prompt-tokens))
                    (when cached-tokens (str " (cached " cached-tokens ")"))
                    (when completion-tokens (str " | out " completion-tokens))
                    (when cost-usd (str " | $" cost-usd))
                    " | elapsed " (quot elapsed-ms 1000) "s")})))

(defn request-messages [{:keys [messages meter-message]}]
  (cond-> messages meter-message (conj meter-message)))

(defn usage-baseline
  "Calibrate the next request only from the main model's accepted prompt.
   The previous meter is already included in the raw prompt estimate."
  [{:keys [messages raw-prompt-tokens]} response model system-prompt tools]
  (let [actual (get-in response [:usage :prompt-tokens])]
    (when (and (pos-int? actual) raw-prompt-tokens
               (not (next (:llm-attempts response)))
               (= model (or (:model response) model)))
      {:model model :system-prompt system-prompt :tools tools :messages messages
       :correction (- actual raw-prompt-tokens)})))

(defn- prompt-correction [{:keys [previous-request model system-prompt tools]} messages]
  (let [prefix (:messages previous-request)]
    (when (and previous-request
               (= model (:model previous-request))
               (= tools (:tools previous-request))
               (= system-prompt (:system-prompt previous-request))
               (<= (count prefix) (count messages))
               (= prefix (subvec messages 0 (count prefix))))
      (:correction previous-request))))

(defn- with-meter [cfg ctx {:keys [base correction] :as state}]
  (let [meter (when-let [data (:meter ctx)]
                (if-let [usage (:current-usage ctx)]
                  (assoc data :usage (select-keys (usage) [:tokens :prompt-tokens :completion-tokens
                                                          :cached-tokens :cost-usd]))
                  data))
        note #(meter-note meter % (:max-context-tokens cfg) (:reserve-output-tokens cfg))
        ;; Account for the wire-only note without re-projecting the conversation.
        suffix (when meter (note (+ base (message-tokens (note base)))))
        total (+ base (if suffix (message-tokens suffix) 0))]
    (assoc state :meter-message suffix :total total :calibrated? (some? correction)
           :raw-prompt-tokens (- total (or correction 0) (:reserve-output-tokens cfg)))))

(defn- measure-context [project fixed-tokens cfg ctx messages]
  (let [projected (project messages)
        costs (mapv message-tokens projected)
        correction (prompt-correction ctx messages)
        raw (reduce + fixed-tokens costs)]
    (with-meter cfg ctx {:messages messages :projected projected :costs costs
                         :correction correction :raw-base raw :base (+ raw (or correction 0))})))

(defn- apply-stage
  "Reuse the measurement until a stage changes the immutable message vector."
  [state measure stage & args]
  (let [{:keys [messages decisions] :as result} (apply stage (:messages state) args)]
    (cond-> (merge state result {:decisions (into (:decisions state) decisions)})
      (not (identical? messages (:messages state))) (merge (measure messages)))))

(defn- threshold-tokens [limit threshold]
  (let [threshold* (or threshold 1.0)]
    (if (> threshold* 1)
      (long threshold*)
      (long (Math/floor (* limit threshold*))))))

(defn- normalize-messages [messages]
  (llm-messages/messages->internal (or messages [])))

(defn- leading-context-count [messages]
  (count (take-while #(or (= "system" (role %))
                         (get-in % [:metadata :context/advisory?]))
                     messages)))

(defn- latest-user-index [messages]
  (last (keep-indexed #(when (compaction-plan/user-turn? %2) %1) messages)))

(defn- tool-call-blocks [message]
  (filterv #(= :tool-call (:type %))
           (runtime-schema/normalize-content (:content message))))

(defn- tool-call-message? [message]
  (and (= "assistant" (role message))
       (seq (tool-call-blocks message))))

(defn- tool-result-message? [message]
  (= "tool" (role message)))

(defn- last-tool-loop-start [messages]
  (last (keep-indexed #(when (tool-call-message? %2) %1) messages)))

(defn- tool-loop-indices [messages start]
  (when start
    (loop [idx (inc start)
           acc #{start}]
      (if (and (< idx (count messages))
               (tool-result-message? (nth messages idx)))
        (recur (inc idx) (conj acc idx))
        acc))))

(defn- protected-indices [messages]
  (let [leading (set (range (leading-context-count messages)))
        latest-user (latest-user-index messages)
        loop-start (last-tool-loop-start messages)
        recent-loop (or (tool-loop-indices messages loop-start) #{})]
    (cond-> (into leading recent-loop)
      latest-user (conj latest-user))))

(defn- memory-message? [message]
  (or (= :memory (get-in message [:metadata :prompt-section :source]))
      (and (= "system" (role message))
           (str/starts-with? (llm-messages/content-text message) "Relevant memory JSON:"))))

(defn- nudge-message? [message]
  (and (= "system" (role message))
       (or (= true (get-in message [:metadata :runtime/nudge?]))
           (str/starts-with? (llm-messages/content-text message) "NUDGE "))))

(defn- drop-stale-nudges [messages]
  (let [last-idx (dec (count messages))]
    (vec (keep-indexed (fn [idx message]
                         (when (or (not (nudge-message? message))
                                   (= idx last-idx))
                           message))
                       messages))))

(defn- budget-report [cfg {:keys [projected costs meter-message]} system-cost tool-cost]
  (let [meter-cost (if meter-message (message-tokens meter-message) 0)
        active-start (or (latest-user-index projected) (count projected))
        file-block? #(contains? #{:file :image :audio :video} (:type %))
        file-tokens (transduce (comp (mapcat :content) (filter file-block?) (map block-tokens))
                               + 0 projected)
        used (reduce-kv (fn [acc i message]
                          (let [n (nth costs i)
                                category (if (= "system" (role message))
                                           :system :recent-conversation)]
                            (cond-> (update acc category + n)
                              (memory-message? message) (update :memory + n)
                              (and (>= i active-start) (tool-result-message? message))
                              (update :pending + n))))
                        {:system system-cost :recent-conversation 0 :memory 0 :pending 0}
                        projected)]
    {:system {:used (:system used)}
     :memory {:used (:memory used)}
     :recent-conversation {:used (+ meter-cost (:recent-conversation used))}
     :tool-schema {:used tool-cost}
     :pending-tool-result {:used (:pending used)}
     :referenced-file {:used file-tokens}
     :output-reserve {:used (:reserve-output-tokens cfg)}}))

(defn- truncate [text max-chars]
  (util/truncate text max-chars
                 #(str "\n\n[context-pack truncated " % " chars]")))

(defn- emergency-trim [messages cfg]
  ;; A single active turn can fill the window without a legal summary boundary.
  ;; Keep the last tool group intact and preserve every saved-result handle.
  (let [protected (protected-indices messages)
        limit (:tool-result-truncate-chars cfg)
        trim (fn [block]
               (if (and (= :tool-result (:type block)) (> (count (str (:content block))) limit))
                 (assoc block :content (if-let [ref (:output-ref block)]
                                         (runtime-messages/output-reference-text ref)
                                         (truncate (:content block) limit)))
                 block))]
    (reduce-kv (fn [acc i message]
                 (if (and (tool-result-message? message) (not (protected i)))
                   (let [shorter (update message :content #(mapv trim %))]
                     (if (= message shorter) acc
                         (-> acc (assoc-in [:messages i] shorter)
                             (update :decisions conj {:action :truncate-active-tool-result :index i}))))
                   acc))
               {:messages messages :decisions []} messages)))

(defn- prefix-summary-cut
  [{:keys [messages costs total]} cfg context-count start task]
  (let [protected (disj (protected-indices messages) task)
        limit (threshold-tokens (:max-context-tokens cfg) (:destructive-threshold cfg))
        upper (reduce min (dec (count messages)) (filter #(>= % start) protected))
        prefix-tokens (vec (reductions + 0 costs))
        ;; Leave room for the summary and subsequent work, avoiding repeated
        ;; compactions at the very next tool call.
        target (min limit (quot (* 3 (:max-context-tokens cfg)) 4))
        fixed (+ (- total (peek prefix-tokens)) (nth prefix-tokens context-count)
                 (:summary-reserve cfg))]
    (compaction-plan/choose-cut messages (inc start) upper
                                #(<= (+ fixed
                                        (- (peek prefix-tokens) (nth prefix-tokens %))
                                        (if (and task (<= start task) (< task %)) (nth costs task) 0))
                                     target))))

(defn- pack-by-prefix-summary
  [{:keys [messages branch-state requested-summary summarizer-fn] :as ctx} cfg]
  (let [leading (leading-context-count messages)
        latest (latest-user-index messages)
        ;; Let a single summary cover history and completed work when the
        ;; current turn alone is too large. Pin the task outside that summary.
        task (when (and (or requested-summary summarizer-fn) latest
                        (> (or (last-tool-loop-start messages) -1) (inc latest)))
               latest)
        context-count (if (= leading task) (inc leading) leading)
        maybe-prior (get messages context-count)
        prior-data (compaction-plan/summary-context maybe-prior)
        prior (when (= "compaction" (:kind prior-data)) maybe-prior)
        start (if prior (inc context-count) context-count)
        cut (prefix-summary-cut ctx cfg context-count start task)
        active? (and task cut (< task cut))
        pin? (and active? (<= start task))
        dropped (when cut
                  (if pin?
                    (into (subvec messages start task) (subvec messages (inc task) cut))
                    (subvec messages start cut)))
        prior-summary (some-> prior compaction-plan/summary-text)
        minimum-summary-tokens (+ 24 (message-tokens
                                       (llm-messages/message->internal
                                        (compaction-plan/summary-message {:summary prior-summary}))))
        summary (when (and (seq dropped)
                           (or (:requested-summary ctx)
                               (> (messages-tokens dropped) minimum-summary-tokens)))
                  (compaction-plan/summarize-prefix dropped
                                                   prior-summary
                                                   (assoc ctx :config cfg)))]
    (if summary
      (let [first-kept-id (:id (nth messages cut))
            durable? (and (not active?) (not (:degraded? summary))
                          branch-state first-kept-id (every? :id dropped))
            payload (merge summary
                           {:branch-state branch-state
                            :reason (or (:compaction-reason ctx) :threshold)
                            :first-kept-entry-id first-kept-id
                            :previous-first-kept-entry-id (:first-kept-entry-id prior-data)
                            :source-range (compaction-plan/source-range dropped)
                            :result-references (compaction-plan/result-references
                                                (if prior (into [prior] dropped) dropped))
                            :inherited-result-references (compaction-plan/inherited-references
                                                          (if prior (into [prior] dropped) dropped))
                            :dropped-count (count dropped)
                            :tokens-before (:tokens-before ctx)})
            summary-message (llm-messages/message->internal (compaction-plan/summary-message payload))
            kept (cond-> (subvec messages 0 context-count)
                   pin? (conj (nth messages task))
                   true (conj summary-message)
                   true (into (subvec messages cut)))]
        (if (< (message-tokens summary-message)
               (messages-tokens (if prior (into [prior] dropped) dropped)))
          (cond-> {:messages kept
                   :decisions [{:action :summarize-prefix :source (:summary-source summary)
                                :dropped-count (count dropped) :first-kept-entry-id first-kept-id}]}
            durable? (assoc :compaction payload)
            (not durable?) (assoc :ephemeral-compaction? true))
          {:messages messages}))
      {:messages messages})))

(defn pack-context
  "Return a ContextPack map. Input keys: :messages, :system-prompt, :tools,
   :config, :summarizer-fn."
  [{:keys [messages system-prompt tools config hard-context-tokens project-for-budget]
    :or {project-for-budget identity}
    :as ctx}]
  (let [cfg (merge default-config (when hard-context-tokens {:max-context-tokens hard-context-tokens}) config)
        hard-limit (or hard-context-tokens (:max-context-tokens cfg))
        cfg (update cfg :max-context-tokens min hard-limit)
        cfg (assoc cfg :summary-reserve
                   (if-let [summary (:requested-summary ctx)]
                     (tokens/estimate summary)
                     (:output (compaction-plan/summary-limits cfg hard-context-tokens))))
        system-cost (tokens/estimate system-prompt)
        tool-cost (tools-tokens tools)
        fixed (+ system-cost tool-cost (long (or (:reserve-output-tokens cfg) 0)))
        measure (partial measure-context project-for-budget fixed cfg ctx)
        normalized (drop-stale-nudges (normalize-messages messages))
        initial (assoc (measure normalized) :decisions [])
        tokens-before (:total initial)
        max-context (:max-context-tokens cfg)
        warning-at (threshold-tokens max-context (:warning-threshold cfg))
        destructive-at (min max-context (threshold-tokens max-context (:destructive-threshold cfg)))
        warnings (cond-> []
                   (>= tokens-before warning-at)
                   (conj {:level :warning
                          :tokens tokens-before
                          :threshold warning-at})
                   (>= tokens-before destructive-at)
                   (conj {:level :destructive
                          :tokens tokens-before
                          :threshold destructive-at}))
        ;; A cut changes the prefix. Size the replacement and compare savings
        ;; on the same estimate, without carrying over the old calibration.
        ;; A lower provider count can move us below the threshold after the model asked to compact.
        summarized (if (or (= :requested (:compaction-reason ctx)) (> tokens-before destructive-at))
                     (apply-stage initial measure
                                  #(pack-by-prefix-summary (assoc ctx :messages % :tokens-before tokens-before
                                                                  :total (- tokens-before (or (:correction initial) 0))
                                                                  :costs (:costs initial))
                                                           cfg))
                     initial)
        ;; Report the effect of the summary alone, before any emergency trimming.
        decision (first (:decisions summarized))
        feedback (when (and (:meter ctx) (or decision (= :requested (:compaction-reason ctx))))
                   (if decision
                     {:status :applied :source (:source decision)
                      :saved-tokens (max 0 (- (:raw-base initial) (:raw-base summarized)))}
                     {:status :skipped :saved-tokens 0}))
        ctx (cond-> ctx feedback (assoc-in [:meter :compaction] feedback))
        summarized (if feedback (with-meter cfg ctx summarized) summarized)
        measure (partial measure-context project-for-budget fixed cfg ctx)
        ;; Never rewrite evidence on a warning or because a section grew.
        emergency? #(> (:total %) (if (:overflow-retry? ctx) destructive-at max-context))
        trimmed (if (emergency? summarized)
                  (apply-stage summarized measure emergency-trim cfg)
                  summarized)
        packed (if (and (emergency? trimmed)
                        (some memory-message? (:messages trimmed)))
                 (apply-stage trimmed measure
                              (fn [ms] {:messages (filterv (complement memory-message?) ms)
                                        :decisions [{:action :drop-recalled-memory}]}))
                 trimmed)
        tokens-after (:total packed)]
    {:messages (:messages packed)
     :message-costs (:costs packed)
     :meter-message (:meter-message packed)
     :raw-prompt-tokens (:raw-prompt-tokens packed)
     :calibrated? (:calibrated? packed)
     :window max-context
     :remaining-tokens (max 0 (- max-context tokens-after))
     :section-tokens (reduce-kv
                      (fn [acc i message]
                        (if-let [source (get-in message [:metadata :prompt-section :source])]
                          (let [label (if (map? source) (or (:name source) (:type source)) source)]
                            (update acc (str label) (fnil + 0) (nth (:costs packed) i)))
                          acc))
                      {} (:messages packed))
     :budgets (budget-report cfg packed system-cost tool-cost)
     :decisions (:decisions packed)
     :tokens-before tokens-before
     :tokens-after tokens-after
     :warnings warnings
     :over-budget? (> tokens-after hard-limit)
     :ephemeral-compaction? (true? (:ephemeral-compaction? packed))
     :compaction (some-> (:compaction packed)
                         (assoc :tokens-after tokens-after))}))
