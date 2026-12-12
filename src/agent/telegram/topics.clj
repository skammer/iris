(ns agent.telegram.topics
  (:require [agent.persistence.sqlite.common :as db])
  (:import (java.time Instant)))

(defn remember!
  [store bot-id chat-id message-id thread-id]
  (when (and store (integer? chat-id) (pos-int? message-id))
    (db/with-connection
     store
     #(db/execute! % ["INSERT INTO telegram_message_topics
                       (bot_id, chat_id, message_id, thread_id, seen_at)
                       VALUES (?, ?, ?, ?, ?)
                       ON CONFLICT (bot_id, chat_id, message_id) DO UPDATE
                       SET seen_at = excluded.seen_at"
                      bot-id chat-id message-id (or thread-id 0) (.getEpochSecond (Instant/now))]))))

(defn thread-for [store bot-id chat-id message-id]
  (when store
    (db/with-connection
     store
     #(db/select-value % ["SELECT thread_id FROM telegram_message_topics
                          WHERE bot_id = ? AND chat_id = ? AND message_id = ?"
                         bot-id chat-id message-id]))))

(defn thread-id [message]
  (let [id (:message_thread_id message)
        private? (= "private" (get-in message [:chat :type]))]
    (when (and (pos-int? id)
               (or private? (and (:is_topic_message message) (not= 1 id))))
      id)))

(defn chat [message]
  (when-let [chat (:chat message)]
    (cond-> chat
      (thread-id message) (assoc :thread-id (thread-id message)))))

(defn conversation-key
  ([chat] (conversation-key (:id chat) (:thread-id chat)))
  ([chat-id thread-id] (if thread-id (str chat-id ":" thread-id) chat-id)))

(defn session-key [bot-id chat-id thread-id]
  (let [key (conversation-key chat-id thread-id)]
    (if (or (nil? bot-id) (= "default" bot-id)) key (str "bot:" bot-id ":" key))))

(defn context [chat]
  (cond-> {:telegram-chat-id (:id chat)}
    (:thread-id chat) (assoc :telegram-thread-id (:thread-id chat))
    (or (:thread-id chat) (:is_forum chat)) (assoc :telegram-topic-scoped? true)))
