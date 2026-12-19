(ns agent.persistence.sqlite.sessions.messages
  "Message persistence, paging, search and usage aggregation."
  (:require
   [agent.persistence.sqlite.common :as common]
   [agent.util :as util]
   [clojure.string :as str]
   [agent.persistence.sqlite.sessions.queries :as queries]
   [agent.persistence.sqlite.sessions.entries :as entries]))

(defn append-message!
  ([store session-id role content]
   (append-message! store session-id role content nil))
  ([store session-id role content {:keys [tool-calls tool-call-id metadata excluded-from-context?
                                          select-leaf? content-blocks on-append!]
                                   :or {select-leaf? true}}]
   (let [tool-call-id (entries/result-call-id role tool-call-id content-blocks)
         tool-calls-json (when (seq tool-calls) (common/json-string tool-calls))
         metadata-json (common/json-string metadata)
         content-preview* (entries/content-preview (or content-blocks content))
         message {:session_id session-id
                  :role role
                  :content content-preview*
                  :tool_calls tool-calls-json
                  :tool_call_id tool-call-id
                  :metadata_json metadata-json
                  :excluded_from_context (if excluded-from-context? 1 0)
                  :created_at (util/message-time)}
         id (common/with-transaction
              store
              (fn [conn]
                (common/execute! conn (queries/insert-message-sqlvec message))
                (let [message-id (:id (common/select-one conn (queries/last-insert-row-id-sqlvec) identity))
                      entry (entries/insert-entry-row! conn {:session-id session-id
                                                     :parent-id (entries/current-leaf-id conn session-id)
                                                     :type :message
                                                     :payload (cond-> {:message-id message-id
                                                                       :role role
                                                                       :content content-preview*}
                                                                content-blocks (assoc :content-blocks content-blocks)
                                                                tool-calls (assoc :tool-calls tool-calls)
                                                                tool-call-id (assoc :tool-call-id tool-call-id)
                                                                metadata (assoc :metadata metadata)
                                                                excluded-from-context? (assoc :excluded-from-context? true))
                                                     :created-at (:created_at message)})]
                  (when select-leaf?
                    (entries/upsert-leaf! conn session-id (:id entry) (:created-at entry)))
                  (when on-append! (on-append! conn entry))
                  message-id)))]
     (cond-> {:id id
              :session-id session-id
              :role role
              :content content-preview*
              :created-at (:created_at message)}
       content-blocks (assoc :content-blocks content-blocks)
       tool-calls (assoc :tool-calls tool-calls)
       tool-call-id (assoc :tool-call-id tool-call-id)
       metadata (assoc :metadata metadata)
       excluded-from-context? (assoc :excluded-from-context? true)))))

(defn- row->message
  [{:keys [id role content tool_calls tool_call_id metadata_json excluded_from_context created_at]}]
  (cond-> {:id id
           :role role
           :content content
           :created-at created_at}
    (seq tool_calls) (assoc :tool-calls (common/parse-json-string tool_calls))
    tool_call_id (assoc :tool-call-id tool_call_id)
    metadata_json (assoc :metadata (common/parse-json-string metadata_json))
    (pos? (int (or excluded_from_context 0))) (assoc :excluded-from-context? true)))

(defn- message-overrides [rows]
  (into {}
        (keep (fn [row]
                (let [{:keys [type payload]} (entries/row->entry row)]
                  (when (and (= :message type) (:message-id payload))
                    [(:message-id payload)
                     (select-keys payload [:content-blocks :tool-calls :tool-call-id
                                           :metadata :excluded-from-context?])]))))
        rows))

(defn- message-entry-overrides [conn session-id]
  (message-overrides
   (common/select-many conn (queries/list-session-entries-sqlvec {:session_id session-id}) identity)))

(defn- message-entry-overrides-for-ids [conn session-id message-ids]
  (if-not (seq message-ids)
    {}
    (let [placeholders (str/join "," (repeat (count message-ids) "?"))
          sql (str "select id, session_id, parent_id, type, payload_json, created_at "
                   "from session_entries where session_id = ? and type = 'message' "
                   "and cast(json_extract(payload_json, '$.\"message-id\"') as integer) "
                   "in (" placeholders ")")]
      (message-overrides (common/select-many conn (into [sql session-id] message-ids) identity)))))

(defn- merge-entry-overrides [message overrides]
  (if-let [entry (get overrides (:id message))]
    (let [metadata (merge (:metadata entry) (:metadata message))]
      (cond-> (merge entry message)
        (seq metadata) (assoc :metadata metadata)))
    message))

(defn list-messages [store session-id]
  (common/with-connection
    store
    (fn [conn]
      (let [overrides (message-entry-overrides conn session-id)]
        (mapv #(assoc (merge-entry-overrides (row->message %) overrides)
                      :session-id session-id)
              (common/select-many conn
                                  (queries/list-messages-sqlvec {:session_id session-id})
                                  identity))))))

(defn tool-detail-messages
  "Read only the selected call and its first subsequent result, scoped to a session."
  [store session-id message-id call-id]
  (common/with-connection
    store
    (fn [conn]
      (if-let [message (common/select-one conn
                                         (queries/get-message-sqlvec {:session_id session-id :id message-id})
                                         identity)]
        (let [result (when (= "assistant" (:role message))
                       (common/select-one conn
                                          (queries/get-tool-result-sqlvec {:session_id session-id
                                                                   :after_id (:id message)
                                                                   :tool_call_id call-id})
                                          identity))
              rows (cond-> [message] result (conj result))
              overrides (message-entry-overrides-for-ids conn session-id (mapv :id rows))]
          (mapv #(assoc (merge-entry-overrides (row->message %) overrides) :session-id session-id)
                rows))
        []))))

(defn count-messages [store session-id]
  (common/with-connection
    store
    (fn [conn]
      (long (or (:n (common/select-one conn
                                       (queries/count-messages-sqlvec {:session_id session-id})
                                       identity))
                0)))))

(defn recent-transcript
  "Same timeline as list-messages, with role filtering before LIMIT. No entry
   overlays are needed for id, role or plain text."
  [store session-id {:keys [dialogue-only? limit]}]
  (common/with-connection
   store
   (fn [conn]
     (let [query (queries/recent-transcript-sqlvec
                  {:session_id session-id :dialogue_only (if dialogue-only? 1 0)
                   :limit (common/bounded-limit limit 80 200)})]
       (into [] (rseq (common/select-many conn query identity)))))))

(defn list-recent-messages [store session-id limit]
  (common/with-connection
    store
    (fn [conn]
      (let [rows (common/select-many conn
                                     (queries/list-recent-messages-sqlvec
                                      {:session_id session-id
                                       :limit (common/bounded-limit limit 60 400)})
                                     identity)
            messages (mapv row->message rows)
            overrides (message-entry-overrides-for-ids conn session-id (mapv :id messages))]
        (mapv #(assoc (merge-entry-overrides % overrides) :session-id session-id)
              messages)))))

(defn message-page [store session-id {:keys [before after]}]
  (common/with-connection
   store
   (fn [conn]
     (let [query (if after queries/list-message-page-after-sqlvec queries/list-message-page-before-sqlvec)
           rows (common/select-many conn (query {:session_id session-id :cursor (or after before) :limit 61}) identity)
           selected (cond-> (take 60 rows) (not after) reverse)
           messages (mapv row->message selected)
           overrides (message-entry-overrides-for-ids conn session-id (mapv :id messages))]
       {:messages (mapv #(assoc (merge-entry-overrides % overrides) :session-id session-id) messages)
        :more? (> (count rows) 60)}))))

(def ^:private branch-timeline-sql
  "with recursive active_entries(id, parent_id) as (
     select id, parent_id from session_entries where session_id = ? and id = ?
     union
     select parent.id, parent.parent_id
     from session_entries parent join active_entries child on parent.id = child.parent_id
     where parent.session_id = ?
   ), active_messages as (
     select m.*, entry.payload_json,
            coalesce(json_extract(m.metadata_json, '$.activated-at'), m.created_at) as sort_at
     from active_entries
     join session_entries entry on entry.id = active_entries.id and entry.type = 'message'
     join messages m on m.id = cast(json_extract(entry.payload_json, '$.\"message-id\"') as integer)
                    and m.session_id = entry.session_id
     where entry.session_id = ?
   ) ")

(defn- timeline-query [session-id leaf-id sql & params]
  (into [(str branch-timeline-sql sql) session-id leaf-id session-id session-id] params))

(defn- row->branch-message [{:keys [payload_json session_id] :as row}]
  (let [message (row->message row)
        payload (common/parse-json-string payload_json)
        overlay (select-keys payload [:content-blocks :tool-calls :tool-call-id :metadata :excluded-from-context?])]
    (assoc (merge-entry-overrides message {(:id message) overlay}) :session-id session_id)))

(defn- branch-display [conn session-id leaf-id]
  (let [{:keys [label branched compacted]}
        (common/select-one
         conn
         (timeline-query
          session-id leaf-id
          "select
             (select json_extract(label.payload_json, '$.label')
              from session_entries label
              join active_entries target on target.id = json_extract(label.payload_json, '$.\"target-id\"')
              where label.session_id = ? and label.type = 'label'
                and json_type(label.payload_json, '$.label') = 'text'
              order by label.created_at desc, label.rowid desc limit 1) as label,
             exists(select 1 from session_entries departed
                    where departed.session_id = ? and departed.type in ('message', 'custom_message')
                      and coalesce(json_extract(departed.payload_json, '$.\"excluded-from-context?\"'), 0) = 0
                      and departed.id not in (select id from active_entries)) as branched,
             exists(select 1 from active_entries active
                    join session_entries summary on summary.id = active.id and summary.type = 'compaction'
                    join active_entries cut on cut.id = json_extract(summary.payload_json, '$.\"first-kept-entry-id\"')
                    join session_entries retained on retained.id = cut.id and retained.rowid < summary.rowid
                    where summary.session_id = ? and retained.parent_id is not null
                      and json_type(summary.payload_json, '$.summary') = 'text'
                      and trim(json_extract(summary.payload_json, '$.summary')) <> '') as compacted"
          session-id session-id session-id)
         identity)]
    {:leaf-id leaf-id :label label :branched? (= 1 branched) :compacted? (= 1 compacted)}))

(defn active-message-page
  "Page only the selected ancestry. Message IDs remain the cursor contract."
  [store session-id {:keys [before after limit include-usage?]}]
  (common/with-connection
   store
   (fn [conn]
     (let [leaf-id (entries/current-leaf-id conn session-id)
           cursor (or after before)
           limit* (common/bounded-limit limit 60 200)
           comparison (if after ">" "<")
           direction (if after "asc" "desc")
           sql (str "select * from active_messages where (? is null or (sort_at, id) " comparison
                    " (select sort_at, id from active_messages where id = ?)) "
                    "order by sort_at " direction ", id " direction " limit ?")
           rows (common/select-many conn
                                    (timeline-query session-id leaf-id sql cursor cursor (inc limit*))
                                    row->branch-message)
           page (cond-> (take limit* rows) (not after) reverse)
           more? (> (count rows) limit*)]
       (cond-> {:messages (vec page)
                :more-before? (if after (boolean (seq page)) more?)
                :more-after? (if after more? (and (some? before) (boolean (seq page))))
                :branch (branch-display conn session-id leaf-id)}
         include-usage?
         (assoc :usage-messages
                (common/select-many conn
                                    (timeline-query session-id leaf-id
                                                    "select json_object('usage', json_extract(metadata_json, '$.usage')) as metadata_json,
                                                            tool_calls from active_messages
                                                     where json_type(metadata_json, '$.usage') = 'object' or tool_calls is not null
                                                     order by sort_at, id")
                                    row->message)))))))

(defn recent-dialogue [store session-id limit]
  (common/with-connection
   store
   (fn [conn]
     (let [leaf-id (entries/current-leaf-id conn session-id)]
       (into []
             (rseq
              (common/select-many conn
                                  (timeline-query session-id leaf-id
                                                  "select * from active_messages
                                                   where role in ('user', 'assistant') and excluded_from_context = 0
                                                   order by sort_at desc, id desc limit ?"
                                                  (common/bounded-limit limit 12 100))
                                  row->branch-message)))))))

(defn active-message [store session-id message-id]
  (common/with-connection
   store
   (fn [conn]
     (common/select-one conn
                        (timeline-query session-id (entries/current-leaf-id conn session-id)
                                        "select * from active_messages where id = ?" message-id)
                        row->branch-message))))

(defn active-tool-detail-messages
  "Read only the call and result visible on the selected ancestry."
  [store session-id message-id call-id]
  (common/with-connection
   store
   (fn [conn]
     (let [leaf-id (entries/current-leaf-id conn session-id)]
       (if-let [message (common/select-one conn
                                          (timeline-query session-id leaf-id
                                                          "select * from active_messages where id = ?" message-id)
                                          row->branch-message)]
         (let [result (when (= "assistant" (:role message))
                        (common/select-one
                         conn
                         (timeline-query session-id leaf-id
                                         "select * from active_messages
                                          where role = 'tool' and tool_call_id = ?
                                            and (sort_at, id) > (select sort_at, id from active_messages where id = ?)
                                          order by sort_at, id limit 1" call-id message-id)
                         row->branch-message))]
           (cond-> [message] result (conj result)))
         [])))))

(defn session-thread-stats [store session-id]
  (common/with-connection
    store
    (fn [conn]
      (let [{:keys [total_tokens prompt_tokens completion_tokens cached_tokens
                    timed_completion_tokens timed_duration_ms]}
            (common/select-one conn
                               (queries/message-usage-stats-sqlvec {:session_id session-id})
                               identity)
            latest (common/select-one conn
                                      (queries/latest-message-usage-sqlvec {:session_id session-id})
                                      identity)
            breakdown (mapv (fn [{:keys [tool_name n]}] [tool_name (long n)])
                            (common/select-many conn
                                                (queries/message-tool-counts-sqlvec
                                                 {:session_id session-id})
                                                identity))
            duration-ms (long (or timed_duration_ms 0))]
        {:total-tokens (long (or total_tokens 0))
         :prompt-tokens (long (or prompt_tokens 0))
         :completion-tokens (long (or completion_tokens 0))
         :cached-tokens (long (or cached_tokens 0))
         :context-tokens (when latest
                           (+ (long (or (:prompt_tokens latest) 0))
                              (long (or (:completion_tokens latest) 0))))
         :average-tps (when (pos? duration-ms)
                        (/ (* 1000.0 (double (or timed_completion_tokens 0)))
                           (double duration-ms)))
         :tool-calls (reduce + 0 (map second breakdown))
         :tool-breakdown breakdown}))))

(defn list-messages-after
  [store session-id {:keys [after-id through-id limit] :or {after-id 0 limit 80}}]
  (common/with-connection
    store
    (fn [conn]
      (let [query (queries/list-messages-after-sqlvec
                   {:session_id session-id :after_id (long (or after-id 0)) :through_id through-id
                    :limit (common/bounded-limit limit 80 200)})
            rows (common/select-many conn query row->message)
            overrides (message-entry-overrides-for-ids conn session-id (mapv :id rows))]
        (mapv #(assoc (merge-entry-overrides % overrides) :session-id session-id) rows)))))

(defn update-message-runtime-flags-on-connection!
  [conn message-id {:keys [metadata excluded-from-context? session-id reparent-to-current-leaf? select-leaf?]}]
  (let [params {:id message-id
                :metadata_json (common/json-string metadata)
                :excluded_from_context (if excluded-from-context? 1 0)}
        reparent? (and reparent-to-current-leaf? session-id)
        parent-id (when reparent? (entries/current-leaf-id conn session-id))]
    (common/execute! conn (queries/update-message-runtime-flags-sqlvec params))
    (common/execute! conn (queries/update-message-entry-runtime-flags-sqlvec params))
    (when reparent?
      (common/execute! conn
                       (queries/update-message-entry-parent-sqlvec
                        {:id message-id :parent_id parent-id})))
    (when select-leaf?
      (when-let [entry (common/select-one conn (queries/get-message-entry-by-message-id-sqlvec {:id message-id})
                                          entries/row->entry)]
        (entries/upsert-leaf! conn (:session-id entry) (:id entry) (common/now-str))
        entry))))

(defn update-message-runtime-flags! [store message-id opts]
  (common/with-transaction store #(update-message-runtime-flags-on-connection! % message-id opts)))

(defn- row->search-message
  [{:keys [id session_id role content created_at session_kind session_title]}]
  {:id id
   :session-id session_id
   :session-kind (keyword (or session_kind "chat"))
   :session-title session_title
   :role role
   :content content
   :created-at created_at})

(defn search-messages
  ([store query] (search-messages store query {}))
  ([store query {:keys [limit session-id session-kind include-tool-results? since until keyword-query?]
                 :or {limit 20 include-tool-results? true}}]
   (let [fts-query (if keyword-query? (common/message-fts-query query) (common/fts5-query query))
         since (some-> since str java.time.Instant/parse util/message-time)
         until (some-> until str java.time.Instant/parse util/message-time)]
     (common/with-connection
       store
       (fn [conn]
         (mapv row->search-message
	               (common/select-many conn
	                                   (if fts-query
	                                     (queries/search-messages-fts-sqlvec {:query fts-query
	                                                                   :session_id session-id
	                                                                   :session_kind (some-> session-kind name)
	                                                                   :since since
	                                                                   :until until
	                                                                   :include_tool_results (if include-tool-results? 1 0)
	                                                                   :limit (common/bounded-limit limit 20 100)})
	                                     (queries/search-messages-like-sqlvec {:needle (str "%" (or query "") "%")
	                                                                    :session_id session-id
	                                                                    :session_kind (some-> session-kind name)
	                                                                    :since since
	                                                                    :until until
	                                                                    :include_tool_results (if include-tool-results? 1 0)
	                                                                    :limit (common/bounded-limit limit 20 100)}))
	                                   identity)))))))

(defn get-search-message
  ([store message-id] (get-search-message store message-id {}))
  ([store message-id {:keys [session-id]}]
   (common/with-connection
     store
     (fn [conn]
       (some-> (common/select-one conn
                                  (queries/get-search-message-by-id-sqlvec
                                   {:id message-id
                                    :session_id session-id})
                                  identity)
               row->search-message)))))
