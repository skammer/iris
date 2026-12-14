(ns agent.telegram.streaming
  "Ephemeral progress only. Never preview model output: a text delta may
   belong to a tool turn until the model has finished."
  (:require [agent.telegram.api :as api]
            [agent.telegram.rich :as rich]))

(def ^:private typing-refresh-ms 4000)
(def ^:private progress-refresh-ms 20000)

(defn draft-id [chat]
  (when (= "private" (:type chat))
    (atom (.nextInt (java.util.concurrent.ThreadLocalRandom/current) 1 2147483647))))

(defn start-typing-indicator!
  [safe! system config opts chat-id draft]
  (let [token (:bot-token config)
        typing! (or (:send-chat-action-fn opts) #(api/send-chat-action! token %1 %2))
        preview! (or (:send-rich-message-draft-fn opts)
                     #(api/send-rich-message-draft! token %1 %2 %3
                                                    {:can-stop? true :keep-on-stop? false}))
        running? (atom true)
        worker (future
                 (loop [rich? (and draft (rich/enabled? config))]
                   (when (and @running? (not @(:stopped? opts)))
                     (let [shown? (and rich?
                                       (safe! system chat-id :draft-update
                                              #(do (preview! chat-id @draft "<tg-thinking>Думаю…</tg-thinking>")
                                                   true)))]
                       (when (and (not shown?) @running? (not @(:stopped? opts)))
                         (safe! system chat-id :typing #(typing! chat-id "typing")))
                       (Thread/sleep (long (if shown? progress-refresh-ms typing-refresh-ms)))
                       (recur shown?)))))]
    (fn []
      (reset! running? false)
      (future-cancel worker))))

(defn send-final! [safe! system config opts chat-id text]
  (let [token (:bot-token config)
        markup (when-not @(:reply-keyboard-active? opts) {:remove_keyboard true})
        rich? (rich/enabled? config)
        plain! (fn [body]
                 (cond
                   (and markup (:send-message-with-reply-markup-fn opts))
                   ((:send-message-with-reply-markup-fn opts) chat-id body markup)
                   (:send-message-fn opts) ((:send-message-fn opts) chat-id body)
                   markup (api/send-message-with-reply-markup! token chat-id body markup)
                   :else (api/send-message! token chat-id body)))
        chunk! (fn [idx body]
                 (let [keyboard (when (zero? idx) markup)]
                   (cond
                     (and keyboard (:send-rich-message-with-reply-markup-fn opts))
                     ((:send-rich-message-with-reply-markup-fn opts) chat-id body keyboard)
                     (:send-rich-message-fn opts) ((:send-rich-message-fn opts) chat-id body)
                     :else (api/send-rich-message! token chat-id body {:reply-markup keyboard}))))]
    (if-let [queue! (:enqueue-reply-fn opts)]
      (queue! true {:text text :rich? rich? :reply-markup markup})
      (if rich?
        (safe! system chat-id :rich-finalize
               #(api/deliver-rich-chunks!
                 (rich/final-chunks nil text) chunk!
                 (fn [error idx remaining]
                   (doseq [body (if (zero? idx) [text] remaining)] (plain! body))
                   (throw error))))
        (safe! system chat-id :draft-finalize #(plain! text))))))
