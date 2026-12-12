(ns agent.persistence.sqlite.telegram-outbox
  (:require [agent.persistence.sqlite.common :as db]))

(defn- public-status [row]
  (when row
    (cond-> {:delivery-id (:id row) :delivery-status (keyword (:state row))}
      (:error_type row) (assoc :error-type (keyword (:error_type row)))
      (:message_ids_json row) (assoc :message-ids (db/parse-json-string (:message_ids_json row))))))

(defn status [store bot-id chat-id thread-id id]
  (db/with-connection
   store
   #(db/select-one %
                   ["SELECT id, state, error_type, message_ids_json FROM telegram_outbox
                     WHERE id = ? AND bot_id = ? AND chat_id = ? AND thread_id = ?"
                    id bot-id (str chat-id) (or thread-id 0)]
                   public-status)))

(defn enqueue! [store {:keys [id bot-id chat-id thread-id kind payload attachment]}]
  (let [now (db/now-str)]
    (db/with-connection
     store
     #(db/execute! %
                   ["INSERT INTO telegram_outbox
                     (id, bot_id, chat_id, thread_id, kind, payload_json, attachment, created_at, updated_at)
                     VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT(id) DO NOTHING"
                    id bot-id (str chat-id) (or thread-id 0) (name kind)
                    (db/json-string payload) attachment now now]))
    (or (status store bot-id chat-id thread-id id)
        (throw (ex-info "Delivery ID belongs to another destination" {:type :telegram-delivery-conflict})))))

(defn claim! [store bot-id]
  (db/with-connection
   store
   (fn [conn]
     (when-let [seq-id (db/select-one
                        conn
                        ["SELECT item.seq FROM telegram_outbox item
                          WHERE item.bot_id = ? AND item.state = 'queued'
                          AND (item.retry_at IS NULL OR item.retry_at <= ?)
                          AND NOT EXISTS (
                            SELECT 1 FROM telegram_outbox older
                            WHERE older.bot_id = item.bot_id AND older.chat_id = item.chat_id
                              AND older.thread_id = item.thread_id AND older.seq < item.seq
                              AND older.state IN ('queued', 'sending'))
                          ORDER BY item.seq LIMIT 1" bot-id (System/currentTimeMillis)]
                        :seq)]
       (db/select-one conn
                      ["UPDATE telegram_outbox SET state = 'sending', updated_at = ?
                        WHERE seq = ? AND state = 'queued'
                        RETURNING id, chat_id, thread_id, kind, payload_json, attachment, progress_json"
                       (db/now-str) seq-id]
                      identity)))))

(defn retry! [store id {:keys [retry-at progress]}]
  (db/with-connection
   store
   #(db/execute! % ["UPDATE telegram_outbox SET state='queued', updated_at=?, retry_at=?, progress_json=?
                     WHERE id=? AND state='sending'"
                    (db/now-str) retry-at (db/json-string progress) id])))

(defn settle! [store id state {:keys [error-type message-ids]}]
  (db/with-connection
   store
   #(db/execute! %
                 ["UPDATE telegram_outbox
                   SET state = ?, updated_at = ?, error_type = ?, message_ids_json = ?,
                       payload_json = NULL, attachment = NULL, progress_json = NULL, retry_at = NULL
                   WHERE id = ? AND state = 'sending'"
                  (name state) (db/now-str) (some-> error-type name)
                  (when (seq message-ids) (db/json-string message-ids)) id])))

(defn mark-interrupted-unknown! [store bot-id]
  (db/with-connection
   store
   #(db/execute! %
                 ["UPDATE telegram_outbox
                   SET state = 'unknown', error_type = 'interrupted', updated_at = ?,
                       payload_json = NULL, attachment = NULL, progress_json = NULL, retry_at = NULL
                   WHERE bot_id = ? AND state = 'sending'"
                  (db/now-str) bot-id])))
