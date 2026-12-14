(ns agent.telegram.streaming
  "Ephemeral progress only. Never preview model output: a text delta may
   belong to a tool turn until the model has finished."
  (:require [agent.telegram.api :as api]
            [agent.telegram.rich :as rich]))

(def ^:private typing-refresh-ms 4000)
(def ^:private progress-delay-ms 15000)
(def ^:private progress-refresh-ms 20000)

(defn draft-id [chat]
  (when (= "private" (:type chat))
    (atom (.nextInt (java.util.concurrent.ThreadLocalRandom/current) 1 2147483647))))

(defn- progress! [safe! system config opts chat-id id elapsed-ms]
  (let [text (str "Работаю над запросом… " (quot elapsed-ms 1000) " с")
        token (:bot-token config)
        flags {:can-stop? true :keep-on-stop? false}
        rich? (rich/enabled? config)
        send! (if rich?
                (or (:send-rich-message-draft-fn opts)
                    #(api/send-rich-message-draft! token %1 %2 %3 flags))
                (or (:send-message-draft-fn opts)
                    #(api/send-message-draft! token %1 %2 %3 flags)))]
    (safe! system chat-id :draft-update #(do (send! chat-id id text) true))))

(defn start-typing-indicator!
  [safe! system config opts chat-id draft]
  (let [started (System/nanoTime)
        elapsed #(quot (- (System/nanoTime) started) 1000000)
        send! (or (:send-chat-action-fn opts)
                  #(api/send-chat-action! (:bot-token config) %1 %2))
        running? (atom true)
        worker (future
                 (loop [deadline (when draft progress-delay-ms)]
                   (when (and @running? (not @(:stopped? opts)))
                     (let [ms (elapsed)
                           due? (and deadline (>= ms deadline))
                           shown? (and due? (progress! safe! system config opts chat-id @draft ms))
                           next-ms (cond shown? (+ ms progress-refresh-ms)
                                         due? nil
                                         :else deadline)]
                       (when-not shown?
                         (safe! system chat-id :typing #(send! chat-id "typing")))
                       (Thread/sleep (long (max 1 (if next-ms
                                                   (min (if shown? progress-refresh-ms typing-refresh-ms)
                                                        (- next-ms (elapsed)))
                                                   typing-refresh-ms))))
                       (recur next-ms)))))]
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
