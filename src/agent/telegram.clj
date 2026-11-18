(ns agent.telegram
  "Telegram channel adapter. Polls Telegram updates, maps chats to Iris sessions,
   streams chat turns back to Telegram, handles approvals/media/commands, and
   exposes adapter lifecycle and health."
  (:require
   [agent.broker.core :as broker]
   [agent.chat :as chat]
   [agent.chat.history :as chat-history]
   [agent.channels.core :as channels]
   [agent.defaults :as defaults]
   [agent.llm.messages :as llm-messages]
   [agent.logging :as logging]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.user-answer-waits :as answer-waits]
   [agent.runtime.user-answer :as user-answer]
   [agent.telegram.api :as tg-api]
   [agent.telegram.approvals :as tg-approvals]
   [agent.telegram.commands :as tg-commands]
   [agent.telegram.media :as tg-media]
   [agent.telegram.reactions :as tg-reactions]
   [agent.telegram.rich :as tg-rich]
   [agent.telegram.sessions :as tg-sessions]
   [agent.telegram.streaming :as tg-streaming]
   [agent.telegram.user-answers :as tg-user-answers]
   [clojure.core.async :as async]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(defn- id-set [ids]
  (set (map str (or ids []))))

(defn- update-message [update]
  (or (:message update)
      (get-in update [:callback_query :message])
      (tg-reactions/update-payload update)
      (when-let [chat (get-in update [:stopped_message_generation :chat])]
        {:chat chat})))

(defn- update-user-id [update]
  (or (some-> update :message :from :id)
      (some-> update :callback_query :from :id)
      (get-in update [:message_reaction :user :id])
      (some-> update :stopped_message_generation :chat :id)))

(defn allowed?
  [config update]
  (let [allowlist (:allowlist config)
        allow-all? (true? (:allow-all? allowlist))
        user-ids (id-set (:user-ids allowlist))
        chat-ids (id-set (:chat-ids allowlist))
        message (update-message update)
        user-id (some-> (update-user-id update) str)
        chat-id (some-> message :chat :id str)]
    (or allow-all?
        (contains? user-ids user-id)
        (contains? chat-ids chat-id))))

(defn- reaction-allowed? [config update]
  (and (allowed? config update)
       (not (get-in update [:message_reaction :user :is_bot]))))

(defn- stop-chat!
  [system opts chat-id session-id]
  (when-let [finalize! (:finalize! (get @(:active-tasks opts) chat-id))]
    (finalize!))
  (chat/cancel-session! system session-id)
  (when-let [task (:future (get @(:active-tasks opts) chat-id))]
    (future-cancel task))
  (swap! (:active-tasks opts) dissoc chat-id)
  {:content "Stopping."})

(defn- deref-if-needed [value]
  (if (instance? clojure.lang.IDeref value) @value value))

(defn- active-generation
  [opts chat-id draft-id]
  (let [active (get @(:active-tasks opts) chat-id)]
    (when (and active
               (= draft-id (deref-if-needed (:draft-id active))))
      active)))

(defn- telegram-operation-failed!
  [system chat-id operation error]
  (when-let [event-sink (:event-sink system)]
    (let [data (ex-data error)]
      (event-sink {:event-type :telegram.operation.failed
                   :entity-type :telegram_chat
                   :entity-id (str chat-id)
                   :payload (cond-> {:operation operation
                                     :chat-id chat-id
                                     :message (.getMessage error)
                                     :type (:type data)}
                              (:status data)
                              (assoc :status (:status data))
                              (get-in data [:body :description])
                              (assoc :description (get-in data [:body :description])))}))))

(defn- safe-telegram!
  [system chat-id operation f]
  (try
    (f)
    (catch Exception e
      (telegram-operation-failed! system chat-id operation e)
      nil)))

(def ^:private agent-started-content "Agent started.")
(def ^:private agent-stopped-content "Agent stopped.")

(defn- send-lifecycle-message!
  [system config opts chat-id operation content]
  (let [send! (or (:send-message-fn opts)
                  (fn [cid text] (tg-api/send-message! (:bot-token config) cid text)))
        send-with-markup! (or (:send-message-with-reply-markup-fn opts)
                              (when-not (:send-message-fn opts)
                                (fn [cid text reply-markup]
                                  (tg-api/send-message-with-reply-markup!
                                   (:bot-token config) cid text reply-markup)))
                              (fn [cid text _] (send! cid text)))]
    (safe-telegram! system chat-id operation
                    #(if (= :agent-start-notification operation)
                       (send-with-markup! chat-id content {:remove_keyboard true})
                       (send! chat-id content)))))

(defn- cancel-pending-reply-keyboard!
  [system chat-id]
  (when-let [pending* (:telegram-reply-keyboards system)]
    (when-let [pending (get @pending* chat-id)]
      (some-> (:future pending) future-cancel)
      (swap! pending* dissoc chat-id))))

(defn- cancel-all-pending-reply-keyboards!
  [system]
  (when-let [pending* (:telegram-reply-keyboards system)]
    (doseq [{:keys [future]} (vals @pending*)]
      (some-> future future-cancel))
    (reset! pending* {})))

(defn- parse-chat-id [value]
  (let [value* (str value)]
    (if (re-matches #"-?\d+" value*)
      (Long/parseLong value*)
      value*)))

(defn- lifecycle-chat-ids [system]
  (when-let [store (:store system)]
    (->> (sqlite/list-channel-session-mappings store :telegram)
         (keep #(some-> (:external-chat-id %) parse-chat-id))
         distinct
         vec)))

(defn- notify-lifecycle!
  [system config opts operation content]
  (doseq [chat-id (lifecycle-chat-ids system)]
    (send-lifecycle-message! system config opts chat-id operation content)))

(defn- session-history
  [system session-id]
  (if (and (not (str/blank? (or session-id "")))
           (sqlite/get-session (:store system) session-id))
    (chat-history/session-messages system session-id)
    []))

(defn- session-event? [event session-id event-type]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= event-type (:event-type event))))

(defn- terminal-session-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= "agent-end" (:event-type event))))

(defn- managed-question-event? [opts payload]
  (and (:user-answer-channel opts)
       (contains? user-answer/tool-names
                  (some-> (or (:tool-name payload) (get-in payload [:receipt :tool-name])) keyword))))

(defn- run-chat-events!
  [system config opts chat-id session-id messages stream-controls tool-call-controls
   reply-keyboard-active?]
  (let [broker-instance (or (:event-bus system) (:broker system))
        subscription (broker/subscribe! broker-instance (broker/session-events-subject session-id)
                                         {:buffer-strategy :sliding
                                          :buffer-size defaults/event-stream-buffer-size
                                          :slow-client :drop-new})
        ch (:channel subscription)
        result-ch (async/chan 1)
        saw-delta? (atom false)
        finalized? (atom false)
        suppress-approval-final? (atom false)
        request-id (:request-id opts)
        admission (:admission opts)
        finalize! (:finalize! stream-controls)
        flush-tool-calls! (:flush! tool-call-controls)]
    (try
      (future
        (try
          (async/>!! result-ch
                     {:result (chat/run! system
                                         (cond-> {:session-id session-id
                                                  :request-id request-id
                                                  :messages messages
                                                  :context (assoc (:message-context opts)
                                                                  :telegram-chat-id chat-id)
                                                  :submission-scope :telegram
                                                  :user-answer-channel (:user-answer-channel opts)
                                                  :stream? true}
                                           admission (assoc :on-admitted! #(deliver admission {:ok true}))))})
          (catch Throwable t
            (when admission (deliver admission {:error t}))
            (async/>!! result-ch {:error t}))))
      (loop [result-value nil
             terminal? false
             fallback-ch nil]
        (if (and result-value terminal?)
          (if-let [error (:error result-value)]
            (throw error)
            (do
              (when (and finalize! (not @finalized?) (not @suppress-approval-final?)
                         (not= :user-answer-required (get-in result-value [:result :stop-reason])))
                (finalize! (:content (:result result-value))))
              (:result result-value)))
          (let [[value port] (async/alts!! (cond-> [ch]
                                            (nil? result-value) (conj result-ch)
                                            fallback-ch (conj fallback-ch)))]
            (cond
              (= port result-ch)
              ;; An error from chat/run! means the runtime loop may never have
              ;; started, so no terminal agent-end event is coming — waiting
              ;; for one would spin this loop (and the typing indicator) forever.
              (recur value (or terminal? (some? (:error value))) (async/timeout 250))

              (= port fallback-ch)
              (recur result-value true nil)

              (= port ch)
              (let [event (let [event (:payload value)]
                            (when (or (nil? request-id) (= request-id (:request-id event)))
                              event))
                    payload (:payload event)]
                (when (and event
                           (session-event? event session-id "message-update")
                           (string? (:delta payload)))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (when-not (and @suppress-approval-final?
                                 (:synthetic? payload))
                    (reset! saw-delta? true)
                    (when-let [on-delta (:on-delta stream-controls)]
                      (on-delta (:delta payload)))))
                (when (and event
                           (session-event? event session-id "message-update")
                           (string? (:thinking-delta payload)))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (when-let [on-thinking-delta (:on-thinking-delta stream-controls)]
                    (on-thinking-delta (:thinking-delta payload))))
                (when (and event
                           (session-event? event session-id "message-end")
                           (:tool-turn? payload)
                           (= "assistant" (:role payload)))
                  (when (and (not @saw-delta?)
                             (not (str/blank? (:content payload))))
                    (when flush-tool-calls! (flush-tool-calls!))
                    (when-let [on-delta (:on-delta stream-controls)]
                      (on-delta (:content payload))))
                  (reset! saw-delta? false))
                (when (and event
                           (session-event? event session-id "message-end")
                           (:final? payload))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (case (keyword (:stop-reason payload))
                    :user-answer-required nil
                    :approval-required (if @suppress-approval-final?
                                         (reset! suppress-approval-final? false)
                                         (when finalize! (finalize! (:content payload))))
                    ;; The final content is authoritative even if preview deltas were dropped.
                    (when finalize! (finalize! (:content payload))))
                  (reset! finalized? true)
                  (reset! saw-delta? false))
                (when (and event
                           (session-event? event session-id "tool-execution-update")
                           (= :approval-required (keyword (:kind payload))))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (reset! suppress-approval-final? true)
                  (doseq [approval (:approvals payload)]
                    (tg-approvals/send-card! safe-telegram! system config opts chat-id approval)))
                (when (and event
                           (session-event? event session-id "tool-execution-start")
                           (not (managed-question-event? opts payload)))
                  (when-let [on-start! (:on-start! tool-call-controls)]
                    (on-start! payload)))
                (when (and event
                           (session-event? event session-id "tool-execution-end")
                           (not (get-in payload [:receipt :result :user-answer-wait])))
                  (when (and (= "telegram_ask"
                                (some-> (or (:tool-name payload)
                                            (get-in payload [:receipt :tool-name]))
                                        name))
                             (= :ok (some-> (or (:status payload)
                                                (get-in payload [:receipt :status]))
                                            keyword)))
                    (reset! reply-keyboard-active? true))
                  (when-let [on-end! (:on-end! tool-call-controls)]
                    (on-end! {:receipt (:receipt payload)
                              :tool-call (:tool-call payload)})))
                (when (and event
                           (terminal-session-event? event session-id)
                           flush-tool-calls!)
                  (flush-tool-calls!))
                (recur result-value (or terminal?
                                        (and event
                                             (terminal-session-event? event session-id))) fallback-ch))))))
      (finally
        (broker/unsubscribe! broker-instance subscription)))))

(defn- rich-send-fn
  "Final-reply sender that tries sendRichMessage and falls back to the
   legacy chunked MarkdownV2 path, recording the rich failure."
  [system config opts]
  (let [token (:bot-token config)
        send-rich! (or (:send-rich-message-fn opts)
                       (fn [cid markdown] (tg-api/send-rich-message! token cid markdown)))
        legacy! (or (:send-message-fn opts)
                    (fn [cid text] (tg-api/send-message! token cid text)))]
    (fn [chat-id text]
      (tg-api/deliver-rich-chunks!
       (tg-rich/final-chunks nil text)
       (fn [_ chunk] (send-rich! chat-id chunk))
       (fn [e idx remaining]
          (telegram-operation-failed! system chat-id :rich-send e)
          (doseq [chunk (if (zero? idx) [text] remaining)]
            (legacy! chat-id chunk)))))))

(defn- activity-user-request [messages]
  (or (->> messages
           reverse
           (filter chat-history/user-message?)
           (map llm-messages/content-text)
           (remove #(str/starts-with? % "Approved tool result."))
           first)
      (chat-history/latest-user-prompt messages)))

(defn- run-turn!
  "Shared chat-turn runner: typing indicator, draft streaming controls,
   tool-call summaries, approval cards, and final reply delivery."
  [system config opts chat chat-id session-id messages]
  (let [token (:bot-token config)
        reply-keyboard-active? (atom false)
        opts (assoc opts
                    :clear-reply-keyboard? true
                    :reply-keyboard-active? reply-keyboard-active?)
        send! (if (tg-rich/enabled? config)
                (rich-send-fn system config opts)
                (or (:send-message-fn opts)
                    (fn [cid text] (tg-api/send-message! token cid text))))
        stop-typing! (tg-streaming/start-typing-indicator! safe-telegram! system config opts chat-id)
        stream-controls (tg-streaming/build-controls safe-telegram! system config opts chat chat-id)
        _ (when (and stream-controls (:active-tasks opts))
            (swap! (:active-tasks opts)
                   (fn [tasks]
                     (if (contains? tasks chat-id)
                       (update tasks chat-id assoc
                               :draft-id (:draft-id stream-controls)
                               :finalize! (:finalize! stream-controls))
                       tasks))))
        tool-call-controls (tg-streaming/build-tool-call-controls
                            safe-telegram!
                            system
                            config
                            (assoc opts
                                   :session-id session-id
                                   :user-request (activity-user-request messages))
                            chat-id
                            stream-controls)
        result (try
                 (run-chat-events! system config opts chat-id session-id messages
                                   stream-controls tool-call-controls reply-keyboard-active?)
                 (finally
                   (stop-typing!)
                   (when-let [stop-tool-calls! (:stop! tool-call-controls)]
                     (stop-tool-calls!))
                   (when-let [stop-controls! (:stop! stream-controls)]
                     (stop-controls!))))
        final (or (:content result) "")]
    (if (= :user-answer-required (:stop-reason result))
      (let [wait (or (:user-answer-wait result)
                     (some-> (answer-waits/for-request (:store system) session-id (:request-id result))
                             user-answer/public-state))]
        (safe-telegram! system chat-id :question-delivery
                        #(tg-user-answers/deliver-question! system config opts chat-id wait)))
      (when-not (:finalize! stream-controls)
        (send! chat-id (if (str/blank? final) "(no response)" final))))
    final))

(defn- run-chat!
  [system config opts chat chat-id session-id user-content]
  (run-turn! system config opts chat chat-id session-id
             [{:role "user" :content user-content}]))

(defn- run-approved-continuation!
  [system config opts chat chat-id session-id tool-name input result]
  (run-turn! system config opts chat chat-id session-id
             (conj (vec (session-history system session-id))
                   {:role "user"
                    :content (tg-approvals/result-context-text tool-name input result)})))

(defn- run-chat-async!
  [system config opts chat chat-id session-id user-text]
  (let [active-tasks (:active-tasks opts)
        task-id (str (java.util.UUID/randomUUID))
        admission (when (:wait-for-admission? opts) (promise))
        opts (assoc opts :admission admission)
        registered (promise)
        task (future
               @registered
               (try
                 (run-chat! system config opts chat chat-id session-id user-text)
                 (catch Throwable error
                   (when admission (deliver admission {:error error}))
                   (throw error))
                 (finally
                   (swap! active-tasks
                          (fn [tasks]
                            (if (= task-id (get-in tasks [chat-id :id]))
                              (dissoc tasks chat-id)
                              tasks))))))]
    (swap! active-tasks assoc chat-id {:id task-id
                                       :future task
                                       :session-id session-id})
    (deliver registered true)
    (when admission
      (when-let [error (:error @admission)] (throw error)))
    task))

(defn- update-request-id [config update]
  (when-let [update-id (:update_id update)]
    (str "telegram:" (tg-api/bot-id (:bot-token config)) ":" update-id)))

(defn- message-context [message]
  (let [reply (:reply_to_message message)]
    (cond-> {:telegram-message-id (:message_id message)}
      (and (pos-int? (:message_id reply))
           (= (get-in message [:chat :id]) (get-in reply [:chat :id])))
      (assoc :telegram-reply-message-id (:message_id reply)))))

(defn- respond-to-question! [system config opts chat-id user-id response ack!]
  (try
    (tg-user-answers/respond! system config opts chat-id user-id response ack!)
    (catch Exception e
      (if (contains? #{:user-answer-not-found :user-answer-expired :user-answer-conflict
                       :user-answer-pending :user-answer-stale :user-answer-effect-unsettled
                       :validation-failed :session-busy :request-in-progress :request-unavailable}
                     (:type (ex-data e)))
        (ack! (.getMessage e))
        (throw e)))))

(defn process-update!
  [system config {:keys [send-message-fn] :as opts} update]
  (let [opts (cond-> opts
               (nil? (:active-tasks opts)) (assoc :active-tasks (atom {})))
        callback-query (:callback_query update)
        stopped-generation (:stopped_message_generation update)
        message (:message update)
        chat (:chat message)
        chat-id (:id chat)
        text (:text message)
        question-callback (tg-user-answers/callback (:data callback-query))
        question-command (tg-user-answers/command text)]
    (cond
      (tg-reactions/update-payload update)
      (if (reaction-allowed? config update)
        (do
          (tg-reactions/record! (:store system) (tg-api/bot-id (:bot-token config)) update)
          :processed)
        :blocked)

	      stopped-generation
	      (if-not (allowed? config update)
	        :blocked
	        (let [chat-id (get-in stopped-generation [:chat :id])
	              draft-id (:draft_id stopped-generation)]
	          (if-let [active (active-generation opts chat-id draft-id)]
	            (do
	              (stop-chat! system opts chat-id (:session-id active))
	              (when-let [event-sink (:event-sink system)]
	                (event-sink {:event-type :telegram.generation-stopped
	                             :entity-type :telegram_chat
	                             :entity-id (str chat-id)
	                             :payload {:chat-id chat-id
	                                       :draft-id draft-id}}))
	              :processed)
	            :ignored)))

      (and callback-query question-callback)
      (if (allowed? config update)
        (do
          (respond-to-question! system config opts (get-in callback-query [:message :chat :id])
                                (get-in callback-query [:from :id]) question-callback
                                #(tg-approvals/answer-callback! safe-telegram! system config opts callback-query %))
          :processed)
        (do
          (tg-approvals/answer-callback! safe-telegram! system config opts callback-query "Not allowed." {:alert? true})
          :blocked))

	      callback-query
	      (if-not (allowed? config update)
	        (do
	          (tg-approvals/answer-callback! safe-telegram! system config opts callback-query "Not allowed." {:alert? true})
	          :blocked)
	        (if-let [callback (tg-approvals/parse-callback (:data callback-query))]
	          (try
	            (tg-approvals/process-callback!
	             safe-telegram!
	             (fn [chat chat-id session-id tool-name input result]
	               (run-approved-continuation! system config
                                           (assoc opts :user-answer-channel
                                                  (tg-user-answers/scope config chat-id (get-in callback-query [:from :id])))
                                           chat chat-id session-id tool-name input result))
	             system
	             config
	             opts
	             callback-query
	             callback)
	            (catch Exception e
	              (tg-approvals/answer-callback! safe-telegram! system config opts callback-query (.getMessage e) {:alert? true})
	              (throw e)))
	          (do
	            (tg-approvals/answer-callback! safe-telegram! system config opts callback-query "Unknown action." {:alert? true})
	            :ignored)))

      (and chat-id question-command (allowed? config update))
      (do
        (let [send! (or send-message-fn #(tg-api/send-message! (:bot-token config) %1 %2))]
          (respond-to-question! system config (assoc opts :message-context (message-context message))
                                chat-id (get-in message [:from :id]) question-command #(send! chat-id %)))
        :processed)

      (and chat-id (tg-media/processable-message? message))
      (if-not (allowed? config update)
        (do
          ((:event-sink system) {:event-type :telegram.blocked
                                 :entity-type :telegram_chat
                                 :entity-id (str chat-id)
                                 :payload {:chat-id chat-id
                                           :user-id (get-in message [:from :id])}})
          :blocked)
        (let [send-plain! (or send-message-fn #(tg-api/send-message! (:bot-token config) %1 %2))
              send-with-markup! (or (:send-message-with-reply-markup-fn opts)
                                    (when-not send-message-fn
                                      (fn [cid content reply-markup]
                                        (tg-api/send-message-with-reply-markup!
                                         (:bot-token config) cid content reply-markup)))
                                    (fn [cid content _] (send-plain! cid content)))
              send! (fn [cid content]
                      (send-with-markup! cid content {:remove_keyboard true}))
              reset-policy (cond-> (:session-reset config)
                             (get @(:active-tasks opts) chat-id) (assoc :mode :none))
              mapping (tg-sessions/ensure-session! (:store system) chat reset-policy)]
          (cancel-pending-reply-keyboard! system chat-id)
          ((:event-sink system) {:event-type :channel.message.received
                                 :entity-type :channel
                                 :entity-id "telegram"
                                 :payload {:channel :telegram
                                           :direction :inbound
                                           :chat-id (str chat-id)
                                           :message-id (some-> message :message_id str)
                                           :sender-id (some-> message :from :id str)
                                           :media-count (tg-media/count-media message)
                                           :thread-scope (str chat-id)}})
          (when-let [reason (:reset-reason mapping)]
            (when-let [event-sink (:event-sink system)]
              (event-sink {:event-type :telegram.session.auto-reset
                           :entity-type :telegram_chat
                           :entity-id (str chat-id)
                           :payload {:chat-id chat-id
                                     :reason reason
                                     :previous-session-id (:previous-session-id mapping)
                                     :session-id (:session-id mapping)}}))
            (when (not= false (:notify? reset-policy))
              (send! chat-id (case reason
                               :idle "Session reset after inactivity."
                               :daily "Session reset at the daily boundary."
                               "Session reset."))))
          (cond
            (and (not (str/blank? text))
                 (= "/stop" (-> text str/trim str/lower-case (str/split #"\s+") first)))
            (let [result (stop-chat! system opts chat-id (:session-id mapping))]
              (send! chat-id (:content result))
              :processed)

            (and (not (str/blank? text))
                 (tg-commands/handle-media! config opts chat-id text))
            :processed

            :else
            (let [builtin-reply (when-not (str/blank? text)
                                  (tg-commands/response system chat text mapping))]
              (if builtin-reply
                (do (send! chat-id builtin-reply) :processed)
                (let [media-dir (some-> (get-in system [:config :iris :data-dir])
                                        (io/file "telegram-media")
                                        str)
                      content (try
                                (tg-media/user-content! config
                                                        (cond-> opts
                                                          media-dir (assoc :media-dir media-dir))
                                                        message)
                                (catch Exception e
                                  (send! chat-id (str "Media processing failed: " (.getMessage e)))
                                  ::media-processing-failed))]
                  (when-not (= ::media-processing-failed content)
                    (when-let [invoked (seq (tg-commands/invoked-skill-names system (or text "")))]
                      (send! chat-id (str "Skills: "
                                          (str/join ", " (map #(str "/" %) invoked)))))
                    (let [opts (assoc opts :request-id (update-request-id config update)
                                           :message-context (message-context message)
                                           :user-answer-channel (tg-user-answers/scope config chat-id (get-in message [:from :id])))]
                      (if (:async-chat? opts)
                        (run-chat-async! system config opts chat chat-id
                                         (:session-id mapping) content)
                        (run-chat! system config opts chat chat-id
                                   (:session-id mapping) content))))
                  :processed))))))

      :else nil)))

(declare start! stop! health-check)

(defn- description []
  (channels/create-adapter-description
   :telegram
   "Telegram"
   :polling
   #{:supports-outbound :supports-typing}
   :public-url-required? false
   :config-schema {:enabled :boolean
                   :bot-token :string
                   :rich-messages? :boolean
                   :allowlist :map}))

(defrecord TelegramService [system config running? future last-offset opts]
  channels/IChannelAdapter
  (describe-adapter [_] (description))
  (adapter-health-check [this] (health-check this))
  (start-adapter! [this] (start! this))
  (stop-adapter! [this] (stop! this))
  (send-adapter-message! [_ destination message]
    (let [message* (channels/normalize-send-message destination message)]
      (when (seq (:attachments message*))
        (channels/unsupported-operation! :send-attachments {:adapter :telegram}))
      (if (not= false (:rich-messages? config))
        ((rich-send-fn system config opts) (:recipient message*) (:content message*))
        (tg-api/send-message! (:bot-token config) (:recipient message*) (:content message*)))))
  channels/IChannelTyping
  (send-adapter-typing! [_ recipient _metadata]
    (tg-api/send-chat-action! (:bot-token config) recipient "typing")))

(defn create-service
  ([system] (create-service system {}))
   ([system opts]
   (->TelegramService system
                      (get-in system [:config :channel-adapters :telegram])
                      (atom false)
                      (atom nil)
                      (atom nil)
                      (merge {:active-tasks (atom {})
                              :async-chat? true}
                             opts))))

(defn- current-system [system]
  (if-let [system-ref (:system-ref system)]
    (or @system-ref system)
    system))

(defn enabled? [service]
  (and (true? (get-in service [:config :enabled]))
       (not (str/blank? (get-in service [:config :bot-token])))))

(defn- process-polled-update!
  [system config opts last-offset update]
  (let [update-id (long (:update_id update))
        next-offset (inc update-id)
        system* (current-system system)
        store (:store system*)
        inbox-update (if (and (tg-reactions/update-payload update)
                              (not (reaction-allowed? config update)))
                       {:update_id update-id}
                       update)]
    (sqlite/upsert-channel-inbox-update! store :telegram update-id inbox-update)
    (let [status (:status (sqlite/get-channel-inbox-update store :telegram update-id))
          error (when-not (#{"processed" "failed"} status)
                  (try
                    (process-update! system* config (assoc opts :wait-for-admission? true) update)
                    nil
                    (catch InterruptedException e (throw e))
                    (catch java.sql.SQLException e (throw e))
                    (catch Exception e
                      (if (contains? #{:chat-draining :chat-service-stopped :chat-overloaded}
                                     (:type (ex-data e)))
                        (throw e)
                        e))))]
      (when-not (#{"processed" "failed"} status)
        (sqlite/mark-channel-inbox-update! store :telegram update-id
                                           (if error :failed :processed) (some-> error .getMessage)))
      (sqlite/save-channel-offset! store :telegram next-offset)
      (reset! last-offset next-offset)
      (if error (throw error) next-offset))))

(defn- poll-error!
  [system operation delay-ms error]
  (when-let [event-sink (:event-sink (current-system system))]
    (try
      (event-sink {:event-type :telegram.error
                   :entity-type :telegram
                   :payload (merge (select-keys (ex-data error) [:type :status :method])
                                   {:operation operation
                                    :retry-in-ms delay-ms
                                    :message (.getMessage error)})})
      (catch InterruptedException e (throw e))
      (catch Exception e
        (logging/log-error! :telegram/poll-telemetry-failed e {:operation operation})))))

(defn- poll-retry-delay-ms [backoff-ms error]
  (let [retry-after (get-in (ex-data error) [:body :parameters :retry_after])]
    (if (pos-int? retry-after)
      (max backoff-ms (* 1000 (long retry-after)))
      backoff-ms)))

(defn- poll!
  [system config opts running? last-offset get-updates-fn poll-options]
  (loop [backoff-ms 1000]
    (when @running?
      (let [result (try
                     {:updates (get-updates-fn (assoc poll-options :offset @last-offset))}
                     (catch InterruptedException e (throw e))
                     (catch Exception e {:error e}))]
        (if-let [error (:error result)]
          (let [delay-ms (poll-retry-delay-ms backoff-ms error)]
            (when @running?
              (poll-error! system :get-updates delay-ms error)
              (Thread/sleep delay-ms))
            (recur (min 30000 (* 2 backoff-ms))))
          (do
            (try
              (doseq [update (:updates result) :while @running?]
                (process-polled-update! system config opts last-offset update))
              (catch InterruptedException e (throw e))
              (catch Exception e
                (when @running?
                  (poll-error! system :process-update 1000 e)
                  (Thread/sleep 1000))))
            (recur 1000)))))))

(defn start!
  [service]
  (when (enabled? service)
    (let [{:keys [system config running? last-offset opts]} service
          worker (:future service)
          get-updates-fn (or (:get-updates-fn opts)
                             #(tg-api/get-updates! (:bot-token config) %))
          poll-timeout (or (:poll-timeout-seconds config) 30)
          poll-limit (or (:poll-limit config) 100)
          initial-offset (or (:next_offset (sqlite/get-channel-offset (:store system) :telegram))
                             @last-offset)]
      (when-not @running?
        (reset! last-offset initial-offset)
        (notify-lifecycle! system config opts
                           :agent-start-notification
                           agent-started-content)
        (reset! running? true)
        (reset! worker
                (future
                  (poll! system config opts running? last-offset get-updates-fn
                         {:timeout poll-timeout :limit poll-limit}))))))
  service)

(defn- drain-active-tasks!
  [service timeout-ms]
  (let [deadline (+ (System/nanoTime) (* 1000000 (long timeout-ms)))
        system (current-system (:system service))
        opts (:opts service)]
    (doseq [[chat-id {:keys [future session-id]}] @(:active-tasks opts)]
      (when future
        (let [remaining (max 0 (quot (- deadline (System/nanoTime)) 1000000))
              result (try (deref future remaining ::timeout)
                          (catch java.util.concurrent.CancellationException _ nil)
                          (catch java.util.concurrent.ExecutionException _ nil))]
          (when (= ::timeout result)
            (stop-chat! system opts chat-id session-id)))))))

(defn stop!
  ([service] (stop! service 5000))
  ([service timeout-ms]
   (when service
     (let [was-running? @(:running? service)]
       (reset! (:running? service) false)
       (when-let [f @(:future service)]
         (deref f timeout-ms ::timeout)
         (future-cancel f))
       (reset! (:future service) nil)
       (when was-running?
         (drain-active-tasks! service timeout-ms)
         (cancel-all-pending-reply-keyboards! (current-system (:system service)))
         (notify-lifecycle! (:system service) (:config service) (:opts service)
                            :agent-stop-notification
                            agent-stopped-content))))
   service))

(defn health-check [service]
  {:healthy true
   :enabled (boolean (enabled? service))
   :running (boolean (some-> service :running? deref))
   :last-offset (some-> service :last-offset deref)})
