(ns agent.persistence.sqlite.sessions.entries
  "Session entry trees, leaf selection and compacted LLM history."
  (:require
   [agent.persistence.sqlite.common :as common]
   [agent.util :as util]
   [agent.persistence.sqlite.sessions.queries :as queries]
   [agent.runtime.compaction-plan :as compaction-plan]
   [agent.runtime.messages :as runtime-messages]
   [clojure.string :as str]))

(def entry-types
  #{:message :model_change :thinking_level_change :compaction :branch_summary
    :custom :custom_message :label :session_info})

(defn- normalize-entry-type [value]
  (cond
    (keyword? value) (keyword (str/replace (name value) "-" "_"))
    (string? value) (keyword (str/replace value "-" "_"))
    :else value))

(defn- valid-entry-type! [type]
  (let [type* (normalize-entry-type type)]
    (when-not (contains? entry-types type*)
      (throw (ex-info (str "Unsupported session entry type: " type)
                      {:type :validation-failed
                       :entry-type type})))
    type*))

(defn ^:no-doc row->entry
  [{:keys [id session_id parent_id type payload_json created_at]}]
  {:id id
   :session-id session_id
   :parent-id parent_id
   :type (keyword type)
   :payload (common/parse-json-string payload_json)
   :created-at created_at})

(defn- content-block-preview [block]
  (let [type (keyword (or (:type block) :custom))]
    (case type
      :text (:text block)
      :thinking (:text block)
      :image (or (:alt block) "[image]")
      :audio (or (:transcript block) (:alt block) "[audio]")
      :video (or (:alt block) "[video]")
      :file (or (:alt block) (:filename block) "[file]")
      :tool-result (some-> (:content block) str)
      nil)))

(defn ^:no-doc content-preview [content]
  (cond
    (nil? content) ""
    (string? content) content
    (sequential? content) (str/join "\n" (keep content-block-preview content))
    :else (str content)))

(defn ^:no-doc result-call-id [role explicit-id content-blocks]
  (or explicit-id
      (when (= "tool" role)
        (:tool-call-id (first (filter #(= :tool-result (some-> (:type %) keyword))
                                     content-blocks))))))

(defn- payload->message [payload]
  (let [message (or (:message payload) payload)
        raw-content (or (:content message) "")
        content-blocks (or (:content-blocks message)
                           (when (sequential? raw-content)
                             (vec raw-content)))]
    {:role (or (:role message) "user")
     :content (content-preview (or content-blocks raw-content))
     :content-blocks content-blocks
     :tool-calls (:tool-calls message)
     :tool-call-id (result-call-id (:role message) (:tool-call-id message) content-blocks)
     :metadata (:metadata message)
     :excluded-from-context? (true? (:excluded-from-context? message))}))

(defn- current-branch-state [conn session-id]
  (if-let [selection (common/select-one conn
                                        (queries/get-session-leaf-selection-sqlvec {:session_id session-id})
                                        identity)]
    {:leaf-id (:leaf_entry_id selection) :selected-at (:updated_at selection)}
    {:leaf-id (:id (common/select-one conn
                                      (queries/latest-session-entry-sqlvec {:session_id session-id})
                                      identity))}))

(defn ^:no-doc current-leaf-id [conn session-id]
  (:leaf-id (current-branch-state conn session-id)))

(defn branch-state [store session-id]
  (common/with-connection store #(current-branch-state % session-id)))

(defn ^:no-doc upsert-leaf! [conn session-id leaf-id now]
  (common/execute! conn (queries/upsert-session-leaf-selection-sqlvec
                         {:session_id session-id
                          :leaf_entry_id leaf-id
                          :updated_at now})))

(defn ^:no-doc insert-entry-row! [conn {:keys [id session-id parent-id type payload created-at]}]
  (let [entry {:id (or id (common/uuid-str))
               :session_id session-id
               :parent_id parent-id
               :type (name (valid-entry-type! type))
               :payload_json (common/json-string payload)
               :created_at (or created-at (common/now-str))}]
    (common/execute! conn (queries/insert-session-entry-sqlvec entry))
    (row->entry {:id (:id entry)
                 :session_id (:session_id entry)
                 :parent_id (:parent_id entry)
                 :type (:type entry)
                 :payload_json (:payload_json entry)
                 :created_at (:created_at entry)})))

(defn- find-entry [conn session-id id]
  (common/select-one conn (queries/get-session-entry-sqlvec {:session_id session-id :id id})
                     row->entry))

(defn- require-entry! [conn session-id id]
  (or (find-entry conn session-id id)
      (throw (ex-info "Session entry not found"
                      {:type :entry-not-found :session-id session-id :entry-id id}))))

(defn- insert-message-payload! [conn session-id now payload]
  (let [{:keys [role content content-blocks tool-calls tool-call-id
                metadata excluded-from-context?]} (payload->message payload)
        message {:session_id session-id
                 :role role
                 :content content
                 :tool_calls (when (seq tool-calls) (common/json-string tool-calls))
                 :tool_call_id tool-call-id
                 :metadata_json (common/json-string metadata)
                 :excluded_from_context (if excluded-from-context? 1 0)
                 :created_at now}]
    (common/execute! conn (queries/insert-message-sqlvec message))
    (let [id (:id (common/select-one conn (queries/last-insert-row-id-sqlvec) identity))]
      (cond-> (assoc payload :message-id id :role role :content content)
        content-blocks (assoc :content-blocks content-blocks)
        tool-calls (assoc :tool-calls tool-calls)
        tool-call-id (assoc :tool-call-id tool-call-id)
        metadata (assoc :metadata metadata)
        excluded-from-context? (assoc :excluded-from-context? true)))))

(declare branch-path* compaction-placement)

(defn ^:no-doc append-entry-on-connection!
  [conn session-id {:keys [id parent-id type payload created-at select-leaf?]
                    :or {select-leaf? true}}]
  (let [type* (valid-entry-type! type)
        now (or created-at (if (= :message type*) (util/message-time) (common/now-str)))
        parent (or parent-id (current-leaf-id conn session-id))
        _ (when (some? parent-id)
            (require-entry! conn session-id parent-id))
        _ (when (= :compaction type*)
            (let [placement (compaction-placement (branch-path* conn session-id parent true) payload)]
              (when-let [reason (:reason placement)]
                (throw (ex-info "Invalid session compaction"
                                {:type :validation-failed :reason reason :session-id session-id})))))
        payload* (if (= :message type*)
                   (insert-message-payload! conn session-id now payload)
                   payload)
        entry (insert-entry-row! conn {:id id
                                       :session-id session-id
                                       :parent-id parent
                                       :type type*
                                       :payload payload*
                                       :created-at now})]
    (when select-leaf?
      (upsert-leaf! conn session-id (:id entry) (:created-at entry)))
    entry))

(defn append-entry!
  ([store session-id type payload]
   (append-entry! store session-id {:type type :payload payload}))
  ([store session-id opts]
   (common/with-transaction store #(append-entry-on-connection! % session-id opts))))

(defn list-entries [store session-id]
  (common/with-connection
    store
    (fn [conn]
      (mapv row->entry
            (common/select-many conn
                                (queries/list-session-entries-sqlvec {:session_id session-id})
                                identity)))))

(defn leaf-entry [store session-id]
  (common/with-connection
    store
    (fn [conn]
      (when-let [leaf-id (current-leaf-id conn session-id)]
        (find-entry conn session-id leaf-id)))))

(defn select-leaf! [store session-id entry-id]
  (common/with-transaction
    store
    (fn [conn]
      (let [entry (require-entry! conn session-id entry-id)]
        (upsert-leaf! conn session-id entry-id (common/now-str))
        entry))))

(defn- branch-path* [conn session-id leaf-id strict?]
  (let [entries (common/select-many conn (queries/session-ancestor-entries-sqlvec
                                          {:session_id session-id :leaf_id leaf-id})
                                    row->entry)
        by-id (into {} (map (juxt :id identity)) entries)]
    (loop [id leaf-id path () seen #{}]
      (if-let [entry (get by-id id)]
        (do
          (when (contains? seen id)
            (throw (ex-info "Cycle in session history"
                            {:type :session-entry-cycle :session-id session-id})))
          (recur (:parent-id entry) (conj path entry) (conj seen id)))
        (do
          (when (and strict? id)
            (throw (ex-info "Session ancestry is incomplete"
                            {:type :entry-not-found :session-id session-id :entry-id id})))
          (vec path))))))

(defn branch-path
  "Read only the selected leaf's ancestors. Reject corrupt cycles rather than hang."
  ([store session-id]
   (common/with-connection
    store #(branch-path* % session-id (current-leaf-id % session-id) false)))
  ([store session-id leaf-id]
   (common/with-connection store #(branch-path* % session-id leaf-id false))))

(defn select-branch-with-summary!
  [store session-id expected-leaf-id target-id summarize]
  (common/with-transaction
   store
   (fn [conn]
     (let [target (require-entry! conn session-id target-id)
           current-id (current-leaf-id conn session-id)]
       (when (and expected-leaf-id (not= expected-leaf-id current-id))
         (throw (ex-info "Selected branch changed"
                         {:type :stale-branch :session-id session-id})))
       (let [now (common/now-str)
             old-path (branch-path* conn session-id current-id true)
             target-path (branch-path* conn session-id target-id true)
             summary (when (and current-id (not= current-id target-id))
                       (when-let [payload (summarize old-path target-path)]
                         (insert-entry-row! conn {:session-id session-id
                                                  :parent-id target-id
                                                  :type :branch_summary
                                                  :payload payload
                                                  :created-at now})))]
         (upsert-leaf! conn session-id (:id (or summary target)) now)
         (cond-> {:entry (or summary target)}
           summary (assoc :branch-summary summary)))))))

(defn- latest-labels [entries]
  (reduce (fn [acc {:keys [payload created-at]}]
            (let [target (:target-id payload)]
              (if target
                (assoc acc target {:label (:label payload)
                                   :label-timestamp created-at})
                acc)))
          {}
          (filter #(= :label (:type %)) entries)))

(defn session-tree [store session-id]
  (let [entries (list-entries store session-id)
        labels (latest-labels entries)
        children (group-by :parent-id entries)]
    (letfn [(node [entry]
              (merge {:entry entry
                      :children (mapv node (get children (:id entry)))}
                     (when-let [label (get labels (:id entry))]
                       label)))]
      (mapv node (get children nil)))))

(defn entry->llm-message [{:keys [id type payload]} include-entry-id?]
  (let [with-id (fn [message]
                  (cond-> message
                    include-entry-id? (assoc :id id)))]
    (case type
      :message (when-not (:excluded-from-context? payload)
                 (with-id (cond-> {:role (:role payload)
                                   :content (or (:content-blocks payload)
                                                (:content payload))}
                            (:tool-calls payload) (assoc :tool-calls (:tool-calls payload))
                            (:tool-call-id payload) (assoc :tool-call-id (:tool-call-id payload))
                            (:metadata payload) (assoc :metadata (:metadata payload)))))
      :custom_message (with-id {:role "user"
                                :content (:content payload)})
      :branch_summary (with-id (compaction-plan/summary-message payload :branch-summary))
      nil)))

(defn- path-boundaries [path]
  (let [messages (mapv #(or (entry->llm-message % true) {}) path)
        legal (set (compaction-plan/legal-cut-indices messages))]
    {:indices (into {} (map-indexed (fn [index entry] [(:id entry) index])) path)
     :legal (into #{} (filter #(seq (nth messages %))) legal)}))

(defn- boundary-index [{:keys [indices legal]} {:keys [first-kept-entry-id summary]}]
  (let [index (get indices first-kept-entry-id)]
    (when (and (string? summary) (not (str/blank? summary)) (contains? legal index))
      index)))

(defn- active-compaction* [path boundaries]
  (reduce-kv (fn [prior index {:keys [type payload] :as entry}]
               (if (= :compaction type)
                 (let [cut (boundary-index boundaries payload)]
                   (if (and cut (< (:cut-index prior) cut index))
                     {:entry entry :cut-index cut}
                     prior))
                 prior))
             {:cut-index 0}
             path))

(defn active-compaction
  "Use valid advancing cuts only. Historical malformed rows remain available for audit."
  [path]
  (if (some #(= :compaction (:type %)) path)
    (active-compaction* path (path-boundaries path))
    {:cut-index 0}))

(defn- covered-range [path start end]
  (let [entries (subvec path start end)
        projected (filter #(entry->llm-message % false) entries)]
    {:first-entry-id (:id (first projected))
     :last-entry-id (:id (last projected))}))

(defn- compaction-placement [path payload]
  (let [boundaries (path-boundaries path)
        {prior :entry prior-cut :cut-index} (active-compaction* path boundaries)
        cut (boundary-index boundaries payload)]
    (cond
      (nil? cut) {:reason :invalid-boundary}
      (<= cut prior-cut) {:reason :no-progress}
      (and (contains? payload :previous-first-kept-entry-id)
           (not= (:previous-first-kept-entry-id payload)
                 (get-in prior [:payload :first-kept-entry-id])))
      {:reason :stale-branch}
      (and (:source-range payload)
           (not= (:source-range payload) (covered-range path prior-cut cut)))
      {:reason :invalid-boundary}
      :else {:previous-compaction-id (:id prior)})))

(defn commit-compaction!
  "Append and select a compaction only on the exact branch the caller planned."
  [store session-id {:keys [branch-state] :as candidate}]
  (common/with-transaction
   store
   (fn [conn]
     (let [current (current-branch-state conn session-id)]
       (if (not= current branch-state)
         {:compacted? false :reason :stale-branch}
         (let [path (branch-path* conn session-id (:leaf-id current) true)
               placement (compaction-placement path candidate)]
           (if-let [reason (:reason placement)]
             {:compacted? false :reason reason}
             (let [payload (-> candidate
                               (dissoc :branch-state)
                               (assoc :base-leaf-id (:leaf-id current)
                                      :previous-compaction-id (:previous-compaction-id placement)))
                   entry (insert-entry-row! conn {:session-id session-id
                                                  :parent-id (:leaf-id current)
                                                  :type :compaction
                                                  :payload payload})]
               (upsert-leaf! conn session-id (:id entry) (:created-at entry))
               (assoc entry :compacted? true)))))))))

(defn- result-id-in-text [content]
  (when (string? content)
    (second (re-find #"^Full result saved\. Read with tool_result_read using result_id=([\da-f-]+) " content))))

(defn- inherited-reference [session-id result-id]
  {:session-id session-id :result-id result-id})

(defn- inherited-output [session-id result-id content]
  (let [local-instruction (runtime-messages/output-reference-text result-id)
        preview (if (and (string? content) (str/starts-with? content local-instruction))
                  (subs content (count local-instruction))
                  (str "\n" content))]
    (str (compaction-plan/inherited-reference-text (inherited-reference session-id result-id))
         preview)))

(defn- remap-entry-references [payload ids]
  (let [fields [:target-id :first-kept-entry-id :previous-first-kept-entry-id
                :previous-compaction-id :base-leaf-id]]
    (cond-> (reduce (fn [result field]
                     (if (contains? result field)
                       (update result field ids)
                       result))
                   payload fields)
      (map? (:source-range payload))
      (update :source-range (fn [source-range]
                              (update-vals source-range ids))))))

(defn- fork-message-payload [source-session-id payload]
  (let [{:keys [role content content-blocks metadata] :as message} (payload->message payload)
        tool? (= "tool" role)
        reference-id (when tool? (result-id-in-text content))
        refs (into (vec (:inherited-result-references metadata))
                   (comp (map #(or (:output-ref %) (result-id-in-text (:content %))))
                         (keep #(when % (inherited-reference source-session-id %))))
                   (when tool? content-blocks))
        copied-blocks
        (mapv (fn [block]
                (if (= "tool-result" (some-> (:type block) name))
                  (let [result-id (or (:output-ref block) (result-id-in-text (:content block)))
                        pending? (= "approval-required" (some-> (:status block) name))]
                    (cond-> (dissoc block :output-ref :raw)
                      result-id (update :content (partial inherited-output source-session-id result-id))
                      pending? (assoc :status :error)
                      pending? (update :content #(str %
                                                      "\nPending approval stays in the source session; request fresh approval here."))))
                  block))
              content-blocks)
        refs* (cond-> refs reference-id (conj (inherited-reference source-session-id reference-id)))]
    (cond-> (assoc (dissoc message :excluded-from-context?)
                   :metadata (cond-> (select-keys metadata [:usage :thinking :activated-at])
                               (seq refs*) (assoc :inherited-result-references (vec (distinct refs*)))))
      (seq copied-blocks) (assoc :content-blocks copied-blocks)
      reference-id (assoc :content (inherited-output source-session-id reference-id content)))))

(defn- fork-entry-payload [source-session-id ids {:keys [type payload]}]
  (case type
    :message (fork-message-payload source-session-id payload)
    (:compaction :branch_summary)
    (let [refs (into (vec (when (sequential? (:inherited-result-references payload))
                            (:inherited-result-references payload)))
                     (comp (filter string?) (map (partial inherited-reference source-session-id)))
                     (when (sequential? (:result-references payload)) (:result-references payload)))]
      (cond-> (-> payload (dissoc :result-references) (remap-entry-references ids))
        (seq refs) (assoc :inherited-result-references (vec (distinct refs)))))
    :label (remap-entry-references payload ids)
    payload))

(defn fork-session!
  "Copy the selected ancestry in one transaction. The source owns its saved results and pending work."
  [store source-session-id {:keys [entry-id title]}]
  (common/with-transaction
   store
   (fn [conn]
     (let [source (or (common/select-one conn (queries/get-session-sqlvec {:id source-session-id}) identity)
                      (throw (ex-info "Session not found" {:type :not-found :session-id source-session-id})))
           source-leaf (or entry-id (current-leaf-id conn source-session-id))
           entries (filterv #(not (get-in % [:payload :excluded-from-context?]))
                            (branch-path* conn source-session-id source-leaf true))
           ids (into {} (map (fn [entry] [(:id entry) (common/uuid-str)])) entries)
           id (common/uuid-str)
           now (common/now-str)
           title* (or title (when (seq (:title source)) (str (:title source) " (fork)")))
           origin {:session-id source-session-id :entry-id source-leaf}
           metadata {:forked-from origin}]
       (common/execute! conn (queries/create-session-sqlvec
                              {:id id :title title* :kind "chat" :metadata_json (common/json-string metadata)
                               :created_at now}))
       (let [leaf (reduce (fn [parent {:keys [type created-at] entry-id* :id :as entry}]
                            (let [payload (fork-entry-payload source-session-id ids entry)
                                  payload* (if (= :message type)
                                             (insert-message-payload! conn id created-at payload)
                                             payload)]
                              (:id (insert-entry-row! conn {:id (get ids entry-id*) :session-id id
                                                            :parent-id parent :type type :payload payload*
                                                            :created-at created-at}))))
                          nil entries)]
         (when leaf (upsert-leaf! conn id leaf now))
         {:id id :title title* :active-mode nil :kind :chat :metadata metadata :created-at now})))))

(defn- resolved-approvals [store session-id]
  (common/with-connection
   store
   #(into {}
          (common/select-many
           % ["SELECT request_id, call_id, result_json, error_type FROM approval_waits
               WHERE session_id=? AND phase IN ('succeeded','failed','unknown')" session-id]
           (fn [{:keys [request_id call_id result_json error_type]}]
             [[request_id call_id]
              (or (common/parse-json-string result_json)
                  {:status "error" :content (or error_type "Result unavailable")})])))))

(defn- apply-approval-results [messages results]
  ;; Keep the original branch for audit. The provider needs one result per
  ;; original call, including calls whose approval arrived in a later update.
  (let [resolved (into #{} (map (comp first key)) results)]
    (into []
          (keep (fn [{:keys [metadata tool-call-id] :as message}]
                  (let [request-id (:request-id metadata)]
                    (cond
                      (and (= "approval-required" (:request-terminal metadata)) (resolved request-id)) nil
                      (and tool-call-id (get results [request-id tool-call-id]))
                      (update message :content
                              (fn [blocks]
                                (mapv (fn [block]
                                        (if (= "approval-required" (:status block))
                                          (let [{:keys [exit content] :as result} (get results [request-id tool-call-id])]
                                            (cond-> (merge block (dissoc result :exit :cancelled :telegram-completion))
                                              (some? exit) (assoc :content (str "Exit code " exit "\n" content))))
                                          block))
                                      blocks)))
                      :else message))))
          messages)))

(defn current-llm-context
  ([store session-id] (current-llm-context store session-id nil))
  ([store session-id {:keys [include-entry-id?]}]
   (let [path (branch-path store session-id)
         {:keys [entry cut-index]} (active-compaction path)
         messages (into (cond-> [] entry (conj (compaction-plan/summary-message (:payload entry))))
                        (keep #(entry->llm-message % include-entry-id?))
                        (subvec path cut-index))]
     (if (some #(= "approval-required" (get-in % [:metadata :request-terminal])) messages)
       (apply-approval-results messages (resolved-approvals store session-id))
       messages))))
