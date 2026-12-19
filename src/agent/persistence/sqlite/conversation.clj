(ns agent.persistence.sqlite.conversation
  "Read-only Telegram history. Follow recorded rotations, never titles or guessed owners."
  (:require [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.sessions.entries :as entries]
            [agent.util :as util]
            [clojure.string :as str]))

;; UNION ends cycles in damaged metadata. A live mapping in another chat is
;; always a boundary, as is a change of project.
(def ^:private lineage
  "WITH RECURSIVE root AS (
     SELECT s.id,cs.route,json_extract(s.metadata_json,'$.project-id') AS project
     FROM sessions s LEFT JOIN conversation_sessions cs ON cs.session_id=s.id
     WHERE s.id=? AND s.kind='chat'
   ), chain(id, previous, project) AS (
     SELECT id, json_extract(metadata_json, '$.telegram-previous-session-id'),
            json_extract(metadata_json, '$.project-id')
     FROM sessions WHERE kind='chat' AND id IN (
       SELECT id FROM root UNION SELECT cs.session_id FROM conversation_sessions cs
       JOIN root ON root.route=cs.route)
       AND json_extract(metadata_json,'$.project-id') IS (SELECT project FROM root)
     UNION
     SELECT s.id, json_extract(s.metadata_json, '$.telegram-previous-session-id'), c.project
     FROM chain c JOIN sessions s ON s.id = c.previous
     WHERE s.kind = 'chat' AND json_extract(s.metadata_json, '$.project-id') IS c.project
       AND NOT EXISTS (SELECT 1 FROM channel_session_mappings WHERE session_id = s.id)
       AND NOT EXISTS (SELECT 1 FROM conversation_sessions cs WHERE cs.session_id=s.id
                       AND cs.route IS NOT (SELECT route FROM root))
   ) ")

(defn member? [store current target]
  (db/with-connection store
    #(some? (db/select-value % [(str lineage "SELECT 1 FROM chain WHERE id = ?") current target]))))

(def ^:private active
  ", branch(session_id, id) AS (
     SELECT c.id, CASE WHEN l.session_id IS NOT NULL THEN l.leaf_entry_id
       ELSE (SELECT e.id FROM session_entries e WHERE e.session_id = c.id
             AND (e.type <> 'message' OR coalesce(json_extract(e.payload_json, '$.excluded-from-context?'),0) = 0)
             ORDER BY e.created_at DESC, e.rowid DESC LIMIT 1) END
     FROM chain c LEFT JOIN session_leaf_selection l ON l.session_id = c.id
     WHERE (? IS NULL OR c.id = ?) AND (? IS NULL OR c.id <> ?)
     UNION
     SELECT b.session_id, e.parent_id FROM branch b
     JOIN session_entries e ON e.id = b.id AND e.session_id = b.session_id
     WHERE e.parent_id IS NOT NULL
   )
   , visible AS (
   SELECT m.id, m.role, m.session_id, m.created_at, m.content, s.title, e.payload_json
   FROM branch b JOIN session_entries e ON e.id = b.id AND e.session_id = b.session_id
   JOIN messages m ON m.id = json_extract(e.payload_json, '$.message-id') AND m.session_id = b.session_id
   JOIN sessions s ON s.id = b.session_id
   WHERE e.type = 'message' AND m.role IN ('user','assistant')
     AND m.excluded_from_context = 0 AND m.tool_calls IS NULL
     AND (json_type(e.payload_json, '$.content-blocks') IS NULL OR EXISTS (
           SELECT 1 FROM json_each(e.payload_json, '$.content-blocks')
           WHERE json_extract(value, '$.type') IN ('text','image','audio','video','file')))
     AND NOT EXISTS (SELECT 1 FROM json_each(e.payload_json, '$.content-blocks')
                     WHERE json_extract(value, '$.type') = 'tool-call')
   UNION ALL
   SELECT -r.seq,'assistant',root.id,r.delivered_at,r.content,'Delivered update','{}'
   FROM conversation_reports r JOIN root ON root.route=r.route
   WHERE root.project IS NULL AND ? IS NULL
   )
   SELECT * FROM visible m WHERE 1=1 ")

(defn- visible [{:keys [id role session_id created_at content title payload_json]}]
  (let [blocks (:content-blocks (db/parse-json-string payload_json))
        text (if (seq blocks)
               (entries/content-preview (filter #(#{:text :image :audio :video :file} (keyword (:type %))) blocks))
               content)
        text (if (= role "assistant")
               (str/replace text #"(?is)^(?:\s*<(think|thinking|tg-thinking)>.*?(?:</\1>|$)\s*)+" "")
               text)]
    (when-not (str/blank? text)
      {:id id :role role :content text :session-id session_id :session-kind :chat
       :session-title title :created-at created_at})))

(defn dialogue
  [store current {:keys [session-id previous-only? match-any? id limit query since until before-id after-id newer-than session-kind]}]
  (if (= "cron" (some-> session-kind name))
    []
    (let [exclude (when previous-only? current)
          fts (if match-any?
                (db/fts5-query query {:prefix-min 4})
                (db/message-fts-query query))
          filters (cond-> []
                    id (conj ["m.id = ?" id])
                    newer-than (conj ["m.id > ?" newer-than])
                    before-id (conj ["(m.created_at, m.id) < (SELECT created_at, id FROM visible WHERE id = ?)" before-id])
                    after-id (conj ["(m.created_at, m.id) > (SELECT created_at, id FROM visible WHERE id = ?)" after-id])
                    since (conj ["m.created_at >= ?" (util/message-time (java.time.Instant/parse since))])
                    until (conj ["m.created_at < ?" (util/message-time (java.time.Instant/parse until))])
                    fts (conj ["m.id IN (SELECT rowid FROM messages_fts WHERE messages_fts MATCH ?
                                        UNION ALL
                                        SELECT -rowid FROM conversation_reports_fts WHERE conversation_reports_fts MATCH ?)" fts fts])
                    (and (not fts) (not (str/blank? query))) (conj ["instr(m.content, ?) > 0" query]))
          sql (str lineage active
                   (apply str (map #(str " AND " (first %)) filters))
                   (cond newer-than " ORDER BY m.id" after-id " ORDER BY m.created_at ASC, m.id ASC" :else " ORDER BY m.created_at DESC, m.id DESC") " LIMIT ?")
          params (into [sql current session-id session-id exclude exclude session-id] (mapcat rest filters))]
      (db/with-connection store
        #(into [] (keep visible)
               (db/select-many % (conj params (db/bounded-limit limit 20 100)) identity))))))
