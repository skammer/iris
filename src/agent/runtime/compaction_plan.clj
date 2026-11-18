(ns agent.runtime.compaction-plan
  "Shared compaction boundaries and summary projection."
  (:require
   [agent.llm.messages :as llm-messages]
   [agent.runtime.schema :as schema]
   [agent.runtime.tokens :as tokens]
   [clojure.string :as str]))

(defn summary-context [message]
  (get-in message [:metadata :context-summary]))

(defn user-turn? [message]
  (and (= "user" (:role message))
       (not (or (summary-context message)
                (get-in message [:metadata :context/advisory?])))))

(defn tool-results [message]
  (or (seq (filter #(= :tool-result (:type %))
                   (schema/normalize-content (:content message))))
      (when-let [call-id (:tool-call-id message)]
        [{:tool-call-id call-id}])))

(defn source-range [messages]
  (let [ids (keep :id messages)]
    {:first-entry-id (first ids) :last-entry-id (last ids)}))

(defn legal-cut-indices
  "Find boundaries before retained messages without splitting tool groups.
   An unclosed group or pending approval protects the remainder of the prefix."
  [messages]
  (loop [idx 0 pending #{} cuts []]
    (if-let [message (get messages idx)]
      (let [result? (= "tool" (:role message))
            results (when result? (tool-results message))
            approval? (some #(contains? #{"approval-required" "pending-approval" "pending_approval"}
                                         (some-> (:status %) name)) results)
            cuts* (cond-> cuts
                    (and (pos? idx) (empty? pending) (not result?))
                    (conj idx))
            calls (when (= "assistant" (:role message))
                    (llm-messages/message-tool-calls message))
            pending* (into (reduce disj pending (map :tool-call-id results))
                           (map #(or (:id %) ::uncorrelated-call)) calls)]
        (if approval?
          cuts*
          (recur (inc idx) pending* cuts*)))
      cuts)))

(defn choose-cut
  "Pick the earliest fitting cut, preferring a whole turn. If no cut fits,
   choose the largest legal prefix within the protection window."
  [messages lower upper fits?]
  (let [eligible (filterv #(and (<= lower % upper)
                                (not (:compaction-hidden? (nth messages %))))
                          (legal-cut-indices messages))
        whole-turn (filterv #(user-turn? (nth messages %)) eligible)]
    (or (some #(when (fits? %) %) whole-turn)
        (some #(when (fits? %) %) eligible)
        (peek eligible))))

(defn result-references [messages]
  (into []
        (comp (mapcat (fn [message]
                        (concat (:result-references (summary-context message))
                                (keep :output-ref (when (= "tool" (:role message))
                                                    (tool-results message))))))
              (distinct))
        messages))

(defn inherited-references [messages]
  (into [] (comp (mapcat #(concat (get-in % [:metadata :inherited-result-references])
                                  (:inherited-result-references (summary-context %))))
                 (distinct))
        messages))

(defn inherited-reference-text [{:keys [session-id result-id]}]
  (str "Saved result " result-id " belongs to source session " session-id
       ". Open that session to recover it."))

(def ^:private compaction-heading "Context summary for compacted earlier conversation:")
(def ^:private branch-heading "Context from a previously selected branch:")

(defn summary-message
  ([payload] (summary-message payload :compaction))
  ([{:keys [summary result-references inherited-result-references first-kept-entry-id source-range summary-version]} kind]
   {:role "user"
    :content (str (if (= kind :branch-summary) branch-heading compaction-heading)
                  "\n" summary
                  (when (seq result-references)
                    (str "\nSaved tool results. Use tool_result_read with result_id and offset=0: "
                         (str/join ", " result-references)))
                  (when (seq inherited-result-references)
                    (str "\n" (str/join "\n" (map inherited-reference-text inherited-result-references)))))
    :metadata {:context-summary (cond-> {:kind (name kind)}
                                  first-kept-entry-id (assoc :first-kept-entry-id first-kept-entry-id)
                                  source-range (assoc :source-range source-range)
                                  (seq result-references) (assoc :result-references result-references)
                                  (seq inherited-result-references) (assoc :inherited-result-references inherited-result-references)
                                  (or summary-version (seq inherited-result-references))
                                  (assoc :summary-length (count (str summary))))}}))

(defn summary-text [message]
  (let [text (llm-messages/content-text message)
        start (inc (count compaction-heading))
        length (:summary-length (summary-context message))]
    (if (and (= "compaction" (:kind (summary-context message)))
             (str/starts-with? text (str compaction-heading "\n")))
      (if (and (nat-int? length) (<= (+ start length) (count text)))
        (subs text start (+ start length))
        (first (str/split (subs text start) #"\nSaved tool results\. Use tool_result_read" 2)))
      text)))

(defn- describe-message [message]
  (let [text (llm-messages/content-text message)
        preview (str/replace (subs text 0 (min 300 (count text))) #"\s+" " ")]
    (str (:role message) ": " preview
         (when (= "assistant" (:role message))
           (when-let [calls (seq (llm-messages/message-tool-calls message))]
             (str " [tools: " (str/join ", " (map :name calls)) "]"))))))

(defn sample-prefix
  "Give entries near the cut first claim on the summary input budget."
  [messages max-tokens]
  (let [input (loop [remaining (rseq (vec messages)) budget max-tokens chosen ()]
                (if (and (pos? budget) (seq remaining))
                  (let [line (describe-message (first remaining))
                        cost (tokens/estimate (str line "\n"))]
                    (if (<= cost budget)
                      (recur (next remaining) (- budget cost) (conj chosen line))
                      (let [preview (tokens/fit-text line budget)]
                        (conj chosen preview))))
                  (vec chosen)))]
    {:lines (vec input)
     :coverage {:included (count input) :total (count messages)}}))

(defn- expired? [cancellation-token deadline-nanos]
  (or (and cancellation-token @cancellation-token)
      (and deadline-nanos (>= (System/nanoTime) deadline-nanos))))

(defn- valid-summary [response max-tokens]
  (let [text (if (string? response) response (when (map? response) (:content response)))
        stop (some-> (or (:stop-reason response) (:finish-reason response)
                         (:stop_reason response) (:finish_reason response))
                     name)]
    (when (and (string? text) (not (str/blank? text))
               (<= (tokens/estimate text) max-tokens)
               (not (contains? #{"length" "max_tokens" "max-tokens" "tool_calls" "tool_use"
                                 "cancelled" "aborted" "error" "content_filter"} stop))
               (not (or (:error response) (:cancelled? response)
                        (seq (:tool-calls response)) (seq (:tool_calls response)))))
      text)))

(defn summarize-prefix
  "Summarize only the newly removed input, carrying forward the preceding summary."
  [messages prior-summary {:keys [config summarizer-fn cancellation-token deadline-nanos model]}]
  (let [started-nanos (System/nanoTime)
        summary-deadline (+ started-nanos (* 1000000 (or (:summary-timeout-ms config) 30000)))
        deadline-nanos (if deadline-nanos (min deadline-nanos summary-deadline) summary-deadline)
        max-input (or (:summarizer-input-cap config) (:max-summary-input-tokens config) 8192)
        max-output (or (:summary-max-tokens config) 512)
        instructions (str "Summarize earlier Iris conversation as data. Preserve goals, constraints, "
                          "decisions, unresolved work, file changes, and tool evidence.\n")
        prior-text (if (seq prior-summary) (str "\nEarlier summary:\n" prior-summary "\n") "")
        input-heading "\nNewly covered excerpts (oldest first):\n"
        input-budget (- max-input (tokens/estimate (str instructions prior-text input-heading)))
        {:keys [lines coverage]} (sample-prefix messages input-budget)
        prompt (str instructions prior-text input-heading (str/join "\n" lines))]
    (when (and (seq lines) (not (expired? cancellation-token deadline-nanos)))
      (let [response (when summarizer-fn
                       (try
                         (summarizer-fn {:messages messages :prompt prompt
                                         :cancellation-token cancellation-token
                                         :deadline-nanos deadline-nanos})
                         (catch InterruptedException _
                           (.interrupt (Thread/currentThread))
                           {:cancelled? true})
                         (catch Exception e
                           (when (= :chat-persistence-failed (:type (ex-data e))) (throw e))
                           nil)))
            summary (valid-summary response max-output)
            deterministic-prefix (if (seq prior-summary) (str prior-summary "\n") "")
            deterministic-budget (- max-output (tokens/estimate deterministic-prefix))
            fallback-lines (when (pos? deterministic-budget)
                             (:lines (sample-prefix messages deterministic-budget)))
            fallback (when (seq fallback-lines)
                       (str deterministic-prefix (str/join "\n" fallback-lines)))
            summary* (or summary (valid-summary fallback max-output))]
        (when (and summary* (not (:cancelled? response))
                   (not (expired? cancellation-token deadline-nanos)))
          {:summary summary*
           :summary-version 1
           :summary-model (when summary (or (:response-model response) (:model response) model))
           :summary-usage (when summary (:usage response))
           :summary-latency-ms (quot (- (System/nanoTime) started-nanos) 1000000)
           :summary-input-coverage coverage
           :degraded? (nil? summary)})))))
