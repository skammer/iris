(ns agent.telegram.reactions
  "Normalize Telegram reaction updates independently of chat turns."
  (:require [agent.persistence.sqlite.telegram-reactions :as store]))

(defn update-payload [update]
  (or (:message_reaction update) (:message_reaction_count update)))

(defn- reaction-type [{:keys [emoji custom_emoji_id type]}]
  (case type
    "emoji" {:type type :emoji emoji}
    "custom_emoji" {:type type :custom-emoji-id custom_emoji_id}
    {:type type}))

(defn record!
  [db bot-id {:keys [update_id message_reaction message_reaction_count] :as update}]
  (let [{:keys [chat message_id date]} (update-payload update)
        chat-id (:id chat)]
    (when (and (integer? update_id) (integer? chat-id)
               (pos-int? message_id) (integer? date))
      (store/record!
       db bot-id
       (merge {:update-id update_id :chat-id chat-id :message-id message_id :date date}
              (if message_reaction
                (let [{:keys [user actor_chat old_reaction new_reaction]} message_reaction]
                  (cond-> {:kind "change"
                           :old (mapv reaction-type old_reaction)
                           :new (mapv reaction-type new_reaction)}
                    user (assoc :user-id (:id user))
                    actor_chat (assoc :actor-chat-id (:id actor_chat))))
                {:kind "counts"
                 :counts (mapv (fn [{:keys [type total_count]}]
                                 {:reaction (reaction-type type) :count total_count})
                               (:reactions message_reaction_count))}))))))
