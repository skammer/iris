(ns agent.memory.recall
  "Unified memory recall records. SQLite search stays an implementation detail."
  (:require
   [agent.memory.core :as memory]
   [agent.runtime.cancel :as cancel]
   [cheshire.core :as json]))

(defn- event-text [event]
  (json/generate-string (:payload event)))

(defn- result-text [surface item]
  (case surface
    :message (:content item)
    :event (event-text item)
    :vault_chunk (:text item)
    ""))

(defn- result-id [surface item]
  (or (:id item)
      (case surface
        :message (:message-id item)
        :event (:event-id item)
        :vault_chunk (:chunk-id item)
        nil)))

(defn- result-type [surface item]
  (case surface
    :message (:role item)
    :event (:event-type item)
    :vault_chunk (:type item)
    surface))

(defn- result-scope [surface item]
  (case surface
    :message {:type :session :id (:session-id item)}
    :event (if (= :session (:entity-type item))
             {:type :session :id (:entity-id item)}
             {:type (or (:entity-type item) :event)
              :id (:entity-id item)})
    :vault_chunk {:type (:iris-scope item)}
    nil))

(defn- result-source [surface item]
  (case surface
    :message {:message-id (:id item)
              :session-id (:session-id item)}
    :event {:event-id (:id item)
            :entity-type (:entity-type item)
            :entity-id (:entity-id item)}
    :vault_chunk {:note-id (:note-id item)
                  :path (:path item)
                  :chunk-id (:chunk-id item)
                  :heading (:heading item)
                  :block-id (:block-id item)
                  :origins (:origins item)}
    {}))

(defn- recall-reason [{:keys [score-breakdown]}]
  (let [{:keys [exact lexical confidence]} score-breakdown]
    (cond
      (= 1.0 exact) :exact-match
      (pos? (double (or lexical 0.0))) :lexical-overlap
      (pos? (double (or confidence 0.0))) :confidence
      :else :ranked-search)))

(defn- why [reason score score-breakdown extra]
  (cond-> {:reason reason
           :score score}
    (seq score-breakdown) (assoc :score-breakdown score-breakdown)
    (seq extra) (merge extra)))

(defn- ranked->result [{:keys [surface item score] :as ranked}]
  (let [reason (recall-reason ranked)]
    {:surface surface
     :type (result-type surface item)
     :id (result-id surface item)
     :scope (result-scope surface item)
     :status :current
     :text (result-text surface item)
     :score score
     :source (result-source surface item)
     :reason reason
     :why (why reason score (:score-breakdown ranked) {})
     :tags []}))

(defn- vault->result [item]
  (let [score (or (:score item) 1.0)
        reason (or (:reason item) :fts-match)]
    {:surface :vault_chunk
     :type (result-type :vault_chunk item)
     :id (:chunk-id item)
     :scope (result-scope :vault_chunk item)
     :status (keyword (or (:iris-status item) "approved"))
     :text (:text item)
     :score score
     :source (result-source :vault_chunk item)
     :reason reason
     :why (why reason
               score
               (:score-breakdown item)
               {:retrieval-score (:retrieval-score item)})
     :tags (:tags item)}))

(def ^:private max-result-text-chars 1200)
(def ^:private max-chunks-per-note 2)

(defn- bounded-text [result]
  (update result :text
          (fn [value]
            (let [value* (or value "")]
              (if (> (count value*) max-result-text-chars)
                (str (subs value* 0 max-result-text-chars) "\n[truncated]")
                value*)))))

(defn- diverse-top-results [results limit]
  (second
   (reduce (fn [[note-counts kept] result]
             (let [note-id (when (= :vault_chunk (:surface result))
                             (get-in result [:source :note-id]))
                   allowed? (or (nil? note-id)
                                (< (get note-counts note-id 0) max-chunks-per-note))]
               (if (or (not allowed?) (>= (count kept) limit))
                 [note-counts kept]
                 [(cond-> note-counts note-id (update note-id (fnil inc 0)))
                  (conj kept (bounded-text result))])))
           [{} []]
           (sort-by :score > results))))

(defn recall
  "Return compact normalized recall records for chat/API/tool callers."
  ([memory-service query] (recall memory-service query {}))
  ([memory-service query opts]
   (let [_ (cancel/throw-if-cancelled! opts)
         started (System/nanoTime)
         search (memory/search-memory memory-service query opts)
         _ (cancel/throw-if-cancelled! opts)
         vault (memory/search-vault memory-service query opts)
         _ (cancel/throw-if-cancelled! opts)
         limit (max 1 (long (or (:limit opts) 10)))
         ranked (if-let [id (:exclude-message-id opts)]
                  (remove #(and (= :message (:surface %)) (= id (get-in % [:item :id]))) (:ranked search))
                  (:ranked search))
         results (diverse-top-results
                  (concat (map ranked->result ranked)
                          (map vault->result vault))
                  limit)
         latency-ms (long (/ (- (System/nanoTime) started) 1000000))]
     (memory/record-recall-latency! memory-service latency-ms)
     {:query query
      :limit limit
      :latency-ms latency-ms
      :results results
      :surface-counts {:messages (count (:messages search))
                       :events (count (:events search))
                       :vault-chunks (count vault)}})))
