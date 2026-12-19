(ns agent.runtime.compaction
  "Plan and commit branch-scoped session compactions."
  (:require
   [agent.persistence.sqlite.sessions.entries :as entries]
   [agent.runtime.compaction-plan :as plan]
   [agent.runtime.tokens :as tokens]))

(def ^:private default-thresholds
  {:max-context-tokens 8192
   :reserve-output-tokens 1024
   :keep-recent-tokens 2048})

(defn- file-history [path]
  (reduce (fn [acc entry]
            (let [details (or (get-in entry [:payload :details])
                              (get-in entry [:payload :metadata])
                              (:payload entry))]
              (-> acc
                  (update :files-read into (or (:files-read details) (:read-files details) []))
                  (update :files-touched into (or (:files-touched details) (:touched-files details) [])))))
          {:files-read [] :files-touched []}
          path))

(defn- merge-file-history [prior path]
  (merge-with (fn [a b] (into [] (distinct) (concat a b)))
              (get-in prior [:details :file-history])
              (file-history path)))

(defn commit-compaction! [store session-id candidate]
  (entries/commit-compaction! store session-id candidate))

(defn- compaction-item [entry]
  (or (entries/entry->llm-message entry true)
      (when (= :custom (:type entry))
        {:role "data" :content (get-in entry [:payload :content])
         :compaction-hidden? true})))

(defn- recent-start [sizes minimum]
  (loop [idx (dec (count sizes)) size 0]
    (if (neg? idx)
      0
      (let [next-size (+ size (nth sizes idx))]
        (if (> next-size minimum)
          (inc idx)
          (recur (dec idx) next-size))))))

(defn- compact-path! [store session-id path branch-state opts]
  (let [{prior-entry :entry start :cut-index} (entries/active-compaction path)
        prior (:payload prior-entry)
        raw (subvec path start)
        messages (into [] (keep compaction-item) raw)
        sizes (mapv tokens/estimate messages)
        totals (vec (reductions + 0 sizes))
        limit (- (:max-context-tokens opts) (:reserve-output-tokens opts))
        previous-message (when prior (plan/summary-message prior))
        tokens-before (+ (peek totals) (if prior (tokens/estimate previous-message) 0))]
    (if (<= tokens-before limit)
      {:compacted? false}
      (let [latest-user (last (keep-indexed #(when (plan/user-turn? %2) %1) messages))
            last-keepable (or latest-user (dec (count messages)))
            max-cut (min last-keepable (recent-start sizes (:keep-recent-tokens opts)))
            cut (plan/choose-cut messages 1 max-cut
                                 #(<= (+ (- (peek totals) (nth totals %))
                                         (min 150 (quot (nth totals %) 2)))
                                      limit))]
        (if-not cut
          {:compacted? false :reason :no-progress}
          (let [prefix (subvec messages 0 cut)
                first-kept (:id (nth messages cut))
                file-path (take-while #(not= first-kept (:id %)) raw)
                result-references (plan/result-references (cond-> prefix prior (conj previous-message)))
                summary (plan/summarize-prefix prefix (:summary prior) (assoc opts :config opts))]
            ;; An explicit offline compaction can intentionally use an extract.
            ;; Never persist an emergency substitute for a failed model call.
            (if (or (nil? summary)
                    (and (:degraded? summary)
                         (or (:summarizer-fn opts) (= :threshold (:reason opts)))))
              {:compacted? false :reason :summary-unavailable}
              (let [candidate (merge summary
                                     {:branch-state branch-state
                                      :reason (or (:reason opts) :manual)
                                      :first-kept-entry-id first-kept
                                      :previous-first-kept-entry-id (:first-kept-entry-id prior)
                                      :source-range (plan/source-range prefix)
                                      :result-references result-references
                                      :inherited-result-references (plan/inherited-references
                                                                    (cond-> prefix prior (conj previous-message)))
                                      :tokens-before tokens-before
                                      :details {:file-history (merge-file-history prior file-path)}})
                    tokens-after (+ (- (peek totals) (nth totals cut))
                                    (tokens/estimate (plan/summary-message candidate)))
                    result (commit-compaction! store session-id
                                               (assoc candidate :tokens-after tokens-after))]
                (cond-> result
                  (:compacted? result) (assoc :plan (dissoc candidate :branch-state :summary)))))))))))

(defn compact-session!
  ([store session-id] (compact-session! store session-id {}))
  ([store session-id thresholds]
   (let [state (entries/branch-state store session-id)
         path (entries/branch-path store session-id (:leaf-id state))]
     (compact-path! store session-id path state (merge default-thresholds thresholds)))))

(defn- common-ancestor-count [old-path new-path]
  (count (take-while (fn [[old new]] (= (:id old) (:id new)))
                     (map vector old-path new-path))))

(defn- branch-summary [old-path new-path]
  (let [shared (common-ancestor-count old-path new-path)
        departed (subvec old-path shared)
        messages (into [] (keep #(entries/entry->llm-message % true)) departed)
        {:keys [text coverage]} (plan/sample-prefix messages 720)]
    (when (seq messages)
      {:from-id (when (pos? shared) (:id (nth old-path (dec shared))))
       :source-leaf-id (:id (peek old-path))
       :target-leaf-id (:id (peek new-path))
       :source-range (plan/source-range messages)
       :summary (str "Departed branch " (:id (peek old-path)) " contained:\n"
                     text)
       :result-references (plan/result-references messages)
       :inherited-result-references (plan/inherited-references messages)
       :details {:coverage coverage
                 :old-file-history (file-history departed)}})))

(defn select-branch-with-summary! [store session-id target-id]
  (entries/select-branch-with-summary! store session-id nil target-id branch-summary))

(defn store-branch-summary! [store session-id old-leaf-id new-leaf-id]
  (:branch-summary
   (entries/select-branch-with-summary! store session-id old-leaf-id new-leaf-id branch-summary)))

(defn auto-compact! [store session-id cfg]
  (compact-session! store session-id (assoc (:compaction cfg) :reason :threshold)))
