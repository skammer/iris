(ns agent.persistence.sqlite.telegram-reactions
  (:require [agent.persistence.sqlite.common :as common]))

(defn record!
  [store bot-id {:keys [update-id chat-id message-id date] :as reaction}]
  (common/with-connection
   store
   (fn [conn]
     (common/execute! conn
                      ["INSERT INTO telegram_reactions
                        (bot_id, update_id, chat_id, message_id, happened_at, details_json)
                        VALUES (?, ?, ?, ?, ?, ?)
                        ON CONFLICT (bot_id, update_id) DO NOTHING"
                       bot-id update-id chat-id message-id date
                       (common/json-string (dissoc reaction :chat-id))]))))

(defn recent
  [store bot-id chat-id message-id limit thread-id scoped?]
  (common/with-connection
   store
   (fn [conn]
     (common/select-many
      conn
      (into [(str "SELECT r.details_json FROM telegram_reactions r
                   LEFT JOIN telegram_message_topics t
                     ON (t.bot_id, t.chat_id, t.message_id) = (r.bot_id, r.chat_id, r.message_id)
                   WHERE r.bot_id = ? AND r.chat_id = ? AND "
                  (if scoped? "t.thread_id = ?" "coalesce(t.thread_id, 0) = ?")
                  (when message-id " AND r.message_id = ?")
                  " ORDER BY r.happened_at DESC, r.update_id DESC LIMIT ?")
             bot-id chat-id (or thread-id 0)]
            (if message-id [message-id limit] [limit]))
      #(common/parse-json-string (:details_json %))))))
