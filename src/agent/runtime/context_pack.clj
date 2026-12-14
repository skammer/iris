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
   :max-summary-input-tokens 8192
   :summarizer-input-cap 8192
   :summary-max-tokens 512
   :tool-result-truncate-chars 2000
   :budgets {:system 1200
             :memory 1200
             :recent-conversation 4096
             :tool-schema 1600
             :pending-tool-result 800
             :referenced-file 2400
             :output-reserve 1024}})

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

(defn- message-tokens [message]
  (+ 5 (transduce (map block-tokens) + 0 (:content message))))

(defn- messages-tokens [messages]
  (transduce (map message-tokens) + 0 messages))

(defn- tools-tokens [tools]
  (tokens/estimate (or tools [])))

(defn- measure-context [project fixed-tokens messages]
  (let [projected (project messages)
        costs (mapv message-tokens projected)]
    {:messages messages :projected projected :costs costs
     :total (reduce + fixed-tokens costs)}))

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

(defn- active-turn-indices [messages]
  (if-let [start (latest-user-index messages)]
    (set (range start (count messages)))
    #{}))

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

(defn- tool-result-token-count [messages]
  (messages-tokens (filter tool-result-message? messages)))

(defn- budget-report [cfg {:keys [projected costs]} system-cost tool-cost]
  (let [budgets (:budgets cfg)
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
    {:system {:used (:system used)
              :limit (:system budgets)}
     :memory {:used (:memory used)
              :limit (:memory budgets)}
     :recent-conversation {:used (:recent-conversation used)
                           :limit (:recent-conversation budgets)}
     :tool-schema {:used tool-cost
                   :limit (:tool-schema budgets)}
     :pending-tool-result {:used (:pending used)
                           :limit (:pending-tool-result budgets)}
     :referenced-file {:used file-tokens
                       :limit (:referenced-file budgets)}
     :output-reserve {:used (:reserve-output-tokens cfg)
                      :limit (:output-reserve budgets)}}))

(defn- truncate [text max-chars]
  (util/truncate text max-chars
                 #(str "\n\n[context-pack truncated " % " chars]")))

(defn- compact-tool-result-message [message max-chars compact?]
  (let [blocks (runtime-schema/normalize-content (:content message))
        blocks* (mapv (fn [block]
                        (if (= :tool-result (:type block))
                          (assoc block :content
                                 (if-let [reference (:output-ref block)]
                                   (runtime-messages/output-reference-text reference)
                                   (if compact?
                                     (str "[compacted tool result omitted; tool-call-id="
                                          (:tool-call-id block)
                                          "]")
                                     (truncate (:content block) max-chars))))
                          block))
                      blocks)]
    (assoc message :content blocks*)))

(defn- compacted-tool-result? [message]
  (str/includes? (llm-messages/content-text message)
                 "[compacted tool result omitted;"))

(defn- truncate-tool-results [messages eligible? action cfg]
  (reduce-kv (fn [acc idx message]
               (if (and (tool-result-message? message)
                        (eligible? idx)
                        (some #(> (count (str (:content %))) (:tool-result-truncate-chars cfg))
                              (compaction-plan/tool-results message)))
                 (-> acc
                     (update :messages assoc idx
                             (compact-tool-result-message message
                                                          (:tool-result-truncate-chars cfg)
                                                          false))
                     (update :decisions conj {:action action
                                              :index idx}))
                 acc))
             {:messages (vec messages) :decisions []}
             (vec messages)))

(defn- truncate-old-tool-results [messages protected cfg]
  (truncate-tool-results messages #(not (contains? protected %))
                         :truncate-tool-result cfg))

(defn- truncate-active-tool-results [messages active-turn protected cfg]
  (truncate-tool-results messages #(and (contains? active-turn %)
                                        (not (contains? protected %)))
                         :truncate-active-tool-result cfg))

(defn- compact-excess-tool-results [messages protected cfg]
  (let [limit (get-in cfg [:budgets :pending-tool-result])
        initial-tokens (when limit (tool-result-token-count messages))]
    (if (or (nil? limit)
            (<= initial-tokens limit))
      {:messages (vec messages) :decisions []}
      (loop [messages* (vec messages)
             candidates (filterv (fn [idx]
                                   (and (tool-result-message? (nth messages idx))
                                        (not (contains? protected idx))
                                        (not (compacted-tool-result? (nth messages idx)))))
                                 (range (count messages)))
             remaining-tokens initial-tokens
             decisions []]
        (if (or (empty? candidates)
                (<= remaining-tokens limit))
          {:messages messages* :decisions decisions}
          (let [idx (first candidates)
                before (nth messages* idx)
                after (compact-tool-result-message before 0 true)]
            (recur (assoc messages* idx after)
                   (subvec candidates 1)
                   (+ (- remaining-tokens (message-tokens before))
                      (message-tokens after))
                   (conj decisions {:action :compact-tool-result-budget
                                    :index idx}))))))))

(defn- compact-old-tool-results [messages protected]
  (reduce-kv (fn [acc idx message]
               (if (and (tool-result-message? message)
                        (not (contains? protected idx)))
                 (-> acc
                     (update :messages assoc idx
                             (compact-tool-result-message message 0 true))
                     (update :decisions conj {:action :compact-tool-result
                                              :index idx}))
                 acc))
             {:messages (vec messages) :decisions []}
             (vec messages)))

(defn- prefix-summary-cut
  [{:keys [messages system-prompt tools]} cfg start]
  (let [protected (protected-indices messages)
        limit (threshold-tokens (:max-context-tokens cfg) (:destructive-threshold cfg))
        upper (reduce min (dec (count messages)) (filter #(>= % start) protected))
        prefix-tokens (vec (reductions + 0 (map message-tokens messages)))
        fixed-tokens (+ (tokens/estimate system-prompt)
                        (tools-tokens tools)
                        (long (or (:reserve-output-tokens cfg) 0))
                        (nth prefix-tokens (leading-context-count messages)))]
    (compaction-plan/choose-cut messages (inc start) upper
                                #(<= (+ fixed-tokens
                                        (- (peek prefix-tokens) (nth prefix-tokens %))
                                        (min 150 (quot (- (nth prefix-tokens %)
                                                          (nth prefix-tokens start)) 2)))
                                     limit))))

(defn- pack-by-prefix-summary
  [{:keys [messages branch-state] :as ctx} cfg decisions]
  (let [context-count (leading-context-count messages)
        maybe-prior (get messages context-count)
        prior-data (compaction-plan/summary-context maybe-prior)
        prior (when (= "compaction" (:kind prior-data)) maybe-prior)
        start (if prior (inc context-count) context-count)
        cut (prefix-summary-cut ctx cfg start)
        dropped (when cut (subvec messages start cut))
        prior-summary (some-> prior compaction-plan/summary-text)
        minimum-summary-tokens (+ 24 (message-tokens
                                       (llm-messages/message->internal
                                        (compaction-plan/summary-message {:summary prior-summary}))))
        summary (when (and (seq dropped) (> (messages-tokens dropped) minimum-summary-tokens))
                  (compaction-plan/summarize-prefix dropped
                                                   prior-summary
                                                   (assoc ctx :config cfg)))]
    (if summary
      (let [first-kept-id (:id (nth messages cut))
            durable? (and branch-state first-kept-id (every? :id dropped))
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
            kept (into (conj (subvec messages 0 context-count) summary-message)
                       (subvec messages cut))]
        (if (< (message-tokens summary-message)
               (messages-tokens (if prior (into [prior] dropped) dropped)))
          {:messages kept
           :decisions (conj decisions {:action :summarize-prefix
                                       :dropped-count (count dropped)
                                       :first-kept-entry-id first-kept-id})
           :ephemeral-compaction? (not durable?)
           :compaction (when durable? payload)}
          {:messages messages :decisions decisions}))
      {:messages messages :decisions decisions})))

(defn- shrink-tools [state measure cfg warning? destructive-at]
  (let [custom-budget? (not= (get-in cfg [:budgets :pending-tool-result])
                             (get-in default-config [:budgets :pending-tool-result]))
        destructive? (>= (:total state) destructive-at)]
    (if (or warning? custom-budget? destructive?)
      (let [protected (protected-indices (:messages state))
            active (active-turn-indices (:messages state))
            keep-tools (into protected active)
            budgeted (cond-> state
                       warning? (apply-stage measure truncate-old-tool-results keep-tools cfg)
                       (or warning? custom-budget?) (apply-stage measure compact-excess-tool-results keep-tools cfg))
            over? #(and destructive? (> (:total %) destructive-at))
            truncated (if (over? budgeted)
                        (apply-stage budgeted measure truncate-active-tool-results active protected cfg)
                        budgeted)]
        (if (over? truncated)
          (apply-stage truncated measure compact-old-tool-results keep-tools)
          truncated))
      state)))

(defn pack-context
  "Return a ContextPack map. Input keys: :messages, :system-prompt, :tools,
   :config, :summarizer-fn."
  [{:keys [messages system-prompt tools config hard-context-tokens project-for-budget]
    :or {project-for-budget identity}
    :as ctx}]
  (let [cfg (merge default-config config)
        hard-limit (or hard-context-tokens (:max-context-tokens cfg))
        cfg (update cfg :max-context-tokens min hard-limit)
        cfg (assoc cfg :budgets (merge (:budgets default-config)
                                       (:budgets config)))
        system-cost (tokens/estimate system-prompt)
        tool-cost (tools-tokens tools)
        fixed (+ system-cost tool-cost (long (or (:reserve-output-tokens cfg) 0)))
        measure (partial measure-context project-for-budget fixed)
        normalized (drop-stale-nudges (normalize-messages messages))
        initial (assoc (measure normalized) :decisions [])
        tokens-before (:total initial)
        max-context (:max-context-tokens cfg)
        warning-at (threshold-tokens max-context (:warning-threshold cfg))
        destructive-at (threshold-tokens max-context (:destructive-threshold cfg))
        recalled-memory? #(= :memory (get-in % [:metadata :prompt-section :source]))
        memory-tokens (reduce-kv (fn [total i message]
                                   (if (recalled-memory? message)
                                     (+ total (nth (:costs initial) i))
                                     total))
                                 0 (:projected initial))
        omit-memory? (and (pos? memory-tokens)
                          (or (>= tokens-before warning-at)
                              (> memory-tokens (get-in cfg [:budgets :memory]))))
        after-memory (if omit-memory?
                       (assoc (measure (filterv (complement recalled-memory?) normalized))
                              :decisions [{:action :drop-recalled-memory :tokens memory-tokens}])
                       initial)
        warnings (cond-> []
                   (>= tokens-before warning-at)
                   (conj {:level :warning
                          :tokens tokens-before
                          :threshold warning-at})
                   (>= tokens-before destructive-at)
                   (conj {:level :destructive
                          :tokens tokens-before
                          :threshold destructive-at}))
        after-tools (shrink-tools after-memory measure cfg (>= (:total after-memory) warning-at)
                                  destructive-at)
        packed (if (and (>= (:total after-memory) destructive-at)
                        (> (:total after-tools) destructive-at))
                 (apply-stage after-tools measure
                              #(pack-by-prefix-summary (assoc ctx :messages % :tokens-before tokens-before)
                                                       cfg []))
                 after-tools)
        tokens-after (:total packed)]
    {:messages (:messages packed)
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
