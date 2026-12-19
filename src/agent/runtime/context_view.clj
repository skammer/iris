(ns agent.runtime.context-view
  "Turn-local view of the last accepted prompt. No history or session lookups."
  (:require [agent.llm.messages :as messages]
            [agent.runtime.compaction-plan :as plan]
            [agent.runtime.context-pack :as pack]
            [agent.tools.core :as tools]
            [clojure.string :as str]))

(defn- check! [ok message]
  (when-not ok (throw (tools/validation-error message {}))))

(defn accept! [view {:keys [messages message-costs]} edit]
  (when view
    (let [task (first (filter plan/user-turn? (rseq messages)))]
      (swap! view (fn [state]
                    (cond-> (assoc state :messages messages :costs message-costs)
                      task (update :tasks (fnil conj #{}) task)
                      (= :applied (:status edit)) (assoc :edited? true)))))))

(defn- protected? [m]
  (or (contains? #{"system" "developer"} (:role m))
      (get-in m [:metadata :context/advisory?])))

(defn- snapshot [{:keys [messages costs tasks]}]
  ;; The instruction prefix is implicit. Each later ref owns a whole
  ;; assistant call batch and all its results, or one ordinary message.
  (let [start (count (take-while protected? messages))
        costs (or costs (mapv pack/message-tokens messages))
        cuts (plan/legal-cut-indices (conj messages {:role "user"}))]
    (loop [i start ends (drop-while #(<= % start) cuts) blocks []]
      (if (= i (count messages))
        {:messages messages :start start :blocks blocks}
        (let [end (or (first ends) (count messages))
              m (nth messages i)
              calls (messages/message-tool-calls m)
              pinned (or (nil? (first ends)) (protected? m) (contains? tasks m))
              block (cond-> {:ref (inc (count blocks)) :role (:role m)
                             :tokens (reduce + (subvec costs i end))}
                      pinned (assoc :pinned true)
                      (seq calls) (assoc :tools (mapv :name calls))
                      (get-in m [:metadata :runtime/context-note]) (assoc :note true))]
          (recur end (next ends) (conj blocks {:info block :group (subvec messages i end)})))))))

(defn- current? [{:keys [messages] :as snap} current]
  ;; A read and the following replace add their own tool protocol. Keep
  ;; those new groups, but never apply old instructions across user input.
  (let [n (count messages)]
    (and snap (<= n (count current)) (= messages (subvec current 0 n))
         (every? #(contains? #{"assistant" "tool"} (:role %)) (subvec current n)))))

(def ^:private stale "Context changed. Call context read again and use its revision.")

(defn read! [view {:keys [revision offset] :or {offset 0}}]
  (check! (and view (:messages @view)) "Context read requires an active prompt.")
  (check! (not (:pending @view)) "A replacement is already queued.")
  (check! (and (nat-int? offset) (or revision (zero? offset))) "Page with revision and next_offset.")
  (let [state (if revision @view
                  (swap! view #(assoc % :snapshot (snapshot %) :revision (inc (:revision % 0)))))
        snap (:snapshot state)
        blocks (:blocks snap)
        end (min (count blocks) (+ (min offset (count blocks)) 50))]
    (check! (and (or (nil? revision) (= revision (:revision state)))
                 (current? snap (:messages state))) stale)
    (check! (<= offset end) "Offset exceeds the block count.")
    (cond-> {:revision (:revision state) :total (count blocks)
             :blocks (mapv :info (subvec blocks offset end))}
      (< end (count blocks)) (assoc :next_offset end))))

(defn- note-message [text]
  (messages/message->internal
   {:role "assistant" :metadata {:runtime/context-note true}
    :content (str "[Working note]\n" text)}))

(defn- replacement [{:keys [blocks messages start]} items revision]
  (let [refs (keep :ref items)
        kept (set refs)
        ids (mapv #(get-in % [:info :ref]) blocks)
        pinned (filterv #(get-in blocks [(dec %) :info :pinned]) ids)]
    (check! (and (every? #(and (pos-int? %) (<= % (count blocks))) refs)
                 (= (count refs) (count kept))) "Use each ref from this revision at most once.")
    ;; Reordering is allowed within each interval between pinned messages.
    (doseq [id pinned]
      (check! (and (kept id) (= (set (take-while #(not= id %) refs)) (set (filter #(< % id) refs))))
              (str "Keep pinned ref " id " and leave other refs on their original side of it.")))
    (let [projected (reduce (fn [acc {:keys [ref note] :as item}]
                              (check! (and (= 1 (count item)) (or ref (not (str/blank? note))))
                                      "Each block needs exactly one ref or nonblank note.")
                              (if ref (into acc (:group (nth blocks (dec ref))))
                                  (conj acc (note-message note))))
                            (vec (take start messages)) items)
          removed (filterv (complement kept) ids)
          before (reduce + (map #(get-in % [:info :tokens]) blocks))
          freed (reduce + (map #(get-in blocks [(dec %) :info :tokens]) removed))
          added (reduce + (map (comp pack/message-tokens note-message) (keep :note items)))]
      {:messages projected
       :edit {:revision revision :status :applied :removed removed :order (mapv :ref items)
              :tokens-before before :tokens-after (+ (- before freed) added) :saved-tokens (- freed added)}})))

(defn queue! [view {:keys [revision blocks]}]
  (check! (and view (pos-int? revision) (vector? blocks)) "Replace requires revision and blocks.")
  (let [{:keys [snapshot messages pending] :as state} @view]
    (check! (not pending) "A replacement is already queued.")
    (check! (and (= revision (:revision state)) (current? snapshot messages)) stale)
    (let [proposal (replacement snapshot blocks revision)]
      (check! (compare-and-set! view state (assoc state :pending proposal)) stale)
      {:requested true :revision revision :saved-tokens (get-in proposal [:edit :saved-tokens])})))

(defn consume! [view current]
  (when-let [{:keys [messages edit]} (when view (:pending @view))]
    (let [snap (:snapshot @view)]
      (swap! view dissoc :pending :snapshot)
      (if (current? snap current)
        {:messages (into messages (subvec current (count (:messages snap)))) :edit edit}
        {:edit {:status :stale :revision (:revision edit)}}))))
