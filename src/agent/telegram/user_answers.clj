(ns agent.telegram.user-answers
  "Explicit Telegram replies to durable questions."
  (:require
   [agent.chat :as chat]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.user-answer-waits :as waits]
   [agent.runtime.user-answer :as user-answer]
   [agent.telegram.api :as api]
   [agent.telegram.topics :as topics]
   [clojure.string :as str]))

(defn scope [config chat-id user-id]
  (user-answer/telegram-scope (api/bot-id (:bot-token config)) chat-id user-id (:thread-id api/*destination*)))

(defn handoff-route [config chat scope]
  {:bot-id (api/bot-id (:bot-token config))
   :chat (select-keys chat [:id :type :is_forum :thread-id])
   :user-id (:user-id scope)})

(defn callback [data]
  (when-let [[_ id action] (re-matches #"uq:([0-9a-f-]{36}):(\d{1,2}|cancel)" (or data ""))]
    (if (= "cancel" action) {:wait-id id :cancel? true} {:wait-id id :choice (parse-long action)})))

(defn command [text]
  (let [text (str/trim (or text ""))]
    (if (= "/question" text)
      {:show? true}
      (when-let [[_ id answer] (re-matches #"(?s)/answer\s+([0-9a-f-]{36})\s+(.+)" text)]
        {:wait-id id :answer answer}))))

(defn- send! [config opts chat-id content markup]
  (cond
    (:send-message-with-reply-markup-fn opts) ((:send-message-with-reply-markup-fn opts) chat-id content markup)
    (:send-message-fn opts) ((:send-message-fn opts) chat-id content)
    :else (api/request! (:bot-token config) "sendMessage"
                        {:chat_id chat-id :text content :reply_markup markup
                         :link_preview_options {:is_disabled true}})))

(defn send-question! [config opts chat-id {:keys [id question choices]}]
  (let [text (if (seq choices) question (str question "\n\nReply with /answer " id " followed by your answer."))
        buttons (mapv (fn [index choice] {:text choice :callback_data (str "uq:" id ":" index)}) (range) choices)
        rows (conj (mapv vec (partition-all 2 buttons))
                   [{:text "Cancel" :callback_data (str "uq:" id ":cancel")}])]
    (if-let [enqueue! (:enqueue-interaction! opts)]
      (enqueue! :question id {:question-id id :text text :markup {:inline_keyboard rows}})
      (send! config opts chat-id text {:inline_keyboard rows}))))

(defn- deliver-once! [store id continuation? queued? send!]
  ;; The outbox deduplicates by request. A direct sender can give up its
  ;; claim only when Telegram explicitly declined to accept the message.
  (if queued?
    (send!)
    (when (waits/claim-delivery! store id continuation?)
      (try
        (send!)
        (catch clojure.lang.ExceptionInfo e
          (let [{:keys [type status]} (ex-data e)]
            (when (and (= :telegram-api-error type) (= 429 status))
              (waits/release-delivery! store id continuation?)))
          (throw e))))))

(defn deliver-question! [system config opts chat-id wait]
  (when wait
    (deliver-once! (:store system) (:id wait) false (:enqueue-interaction! opts)
                   #(send-question! config opts chat-id wait))))

(defn respond! [finish! system config opts chat-id user-id {:keys [show? cancel? wait-id] :as response} ack!]
  (let [store (:store system)
        scope (scope config chat-id user-id)
        session-key (topics/session-key (:bot-id scope) chat-id (:thread-id api/*destination*))
        session-id (:session-id (sqlite/get-channel-session-mapping store :telegram session-key))]
    (cond
      show?
      (let [wait (waits/selected-wait store session-id scope)]
        (if (= :waiting (:phase wait))
          (send-question! config opts chat-id wait)
          (ack! "No pending question.")))

      cancel?
      (let [wait (user-answer/cancel! system session-id scope wait-id)]
        (ack! (if (= :expired (:phase wait)) "Question expired." "Question cancelled.")))

      :else
      (let [options (user-answer/answer-options system session-id scope wait-id response)
            route (handoff-route config
                                 {:id chat-id
                                  :thread-id (:thread-id api/*destination*)
                                  :is_forum (:forum? api/*destination*)}
                                 scope)
            request (chat/submit-turn! system
                                       (-> options
                                           (update :context merge (:message-context opts))
                                           (assoc :telegram-handoff-route route :cancellation-token (:stopped? opts))))]
        (ack! "Answer received.")
        (let [{:keys [result error]} @request]
          (when error (throw error))
          (when-not @(:stopped? opts)
            (deliver-once! store wait-id true (:durable-delivery? opts)
                           #(finish! session-id (:request-id options) scope result))))))))
