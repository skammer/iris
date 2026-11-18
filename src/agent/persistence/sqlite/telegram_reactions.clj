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
  [store bot-id chat-id message-id limit]
  (common/with-connection
   store
   (fn [conn]
     (common/select-many
      conn
      (into [(str "SELECT details_json FROM telegram_reactions
                   WHERE bot_id = ? AND chat_id = ?"
                  (when message-id " AND message_id = ?")
                  " ORDER BY happened_at DESC, update_id DESC LIMIT ?")
             bot-id chat-id]
            (if message-id [message-id limit] [limit]))
      #(common/parse-json-string (:details_json %))))))
