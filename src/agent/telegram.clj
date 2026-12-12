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
   [agent.persistence.sqlite.approval-waits :as approval-waits]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.telegram-inbox :as inbox]
   [agent.persistence.sqlite.user-answer-waits :as answer-waits]
   [agent.runtime.user-answer :as user-answer]
   [agent.security :as security]
   [agent.telegram.access :as access]
   [agent.telegram.api :as tg-api]
   [agent.telegram.approvals :as tg-approvals]
   [agent.telegram.commands :as tg-commands]
   [agent.telegram.maintenance :as tg-maintenance]
   [agent.telegram.media :as tg-media]
   [agent.telegram.outbound :as tg-outbound]
   [agent.telegram.reactions :as tg-reactions]
   [agent.telegram.rich :as tg-rich]
   [agent.telegram.sessions :as tg-sessions]
   [agent.telegram.streaming :as tg-streaming]
   [agent.telegram.topics :as topics]
   [agent.telegram.transport :as tg-transport]
   [agent.telegram.user-answers :as tg-user-answers]
   [clojure.core.async :as async]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import (java.time Instant)))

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
  (access/allowed? config (update-user-id update) (get-in (update-message update) [:chat :id])))

(defn- reaction-allowed? [config update]
  (and (allowed? config update)
       (not (get-in update [:message_reaction :user :is_bot]))))

(defn- stop-chat!
  ([system opts key session-id]
   (stop-chat! system opts key session-id (get @(:active-tasks opts) key) false))
  ([system opts key session-id active only-this?]
   (if (= active (get @(:active-tasks opts) key))
     (do
       (when-let [stopped? (:stopped? active)] (reset! stopped? true))
       (let [result (if (and only-this? (:request-id active))
                      (chat/cancel-request! system session-id (:request-id active))
                      (chat/cancel-session! system session-id))]
         (when-let [finalize! (:finalize! active)] (finalize!))
         (when-let [task (:future active)] (future-cancel task))
         (swap! (:active-tasks opts) #(if (= active (get % key)) (dissoc % key) %))
         {:content (if (or active (:cancelled-active? result) (pos? (:cleared-queued-count result 0)))
                     "Stopping." "Nothing is running.")}))
     {:content "Request already finished."})))

(defn- with-task!
  "Expose work outside chat/run! to STOP and carry the same token into the turn."
  [{:keys [active-tasks route-chat] :as opts} session-id f]
  (let [key (topics/conversation-key route-chat)
        stopped? (atom false)
        task {:session-id session-id :chat-id (:id route-chat) :stopped? stopped?}]
    (swap! active-tasks #(if (get % key) % (assoc % key task)))
    (try
      (when-not (some-> (:worker-cancelled? opts) deref)
        (f (assoc opts :stopped? stopped?)))
      (finally
        (swap! active-tasks #(if (= task (get % key)) (dissoc % key) %))))))

(defn- deref-if-needed [value]
  (if (instance? clojure.lang.IDeref value) @value value))

(defn- active-generation
  [opts chat-id draft-id]
  (when (pos-int? draft-id)
    (some (fn [[key active]]
            (when (and (= chat-id (or (:chat-id active) key))
                       (= draft-id (deref-if-needed (:draft-id active))))
              [key active]))
          @(:active-tasks opts))))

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
    (catch InterruptedException e (throw e))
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

(defn- lifecycle-chats [system config]
  (when-let [store (:store system)]
    (->> (sqlite/list-channel-session-mappings store :telegram)
         (filter (fn [{:keys [external-chat-id]}]
                   (= (tg-api/bot-id (:bot-token config))
                      (or (second (re-find #"^bot:(\d+):" external-chat-id)) "default"))))
         (map (fn [{:keys [metadata external-chat-id]}]
                (or (:chat metadata) {:id (parse-chat-id (str/replace external-chat-id #"^bot:\d+:" ""))})))
         ;; A historical mapping is not permission. Only private chats share
         ;; their ID with a user. Groups need an explicit chat grant.
         (filter (fn [{:keys [id type]}]
                   (let [private? (or (= "private" type)
                                      (and (nil? type) (pos-int? id)))]
                     (access/allowed? config (when private? id) id))))
         (map #(select-keys % [:id :thread-id]))
         distinct
         vec)))

(defn- notify-lifecycle!
  [system config opts operation content]
  (doseq [{:keys [id thread-id]} (lifecycle-chats system config)]
    (binding [tg-api/*destination* (tg-api/destination (:store system) id thread-id)]
      (send-lifecycle-message! system config opts id operation content))))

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
  [system _config opts _chat-id session-id messages stream-controls tool-call-controls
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
        stopped? (or (:stopped? opts) (atom false))
        finalize! (:finalize! stream-controls)
        flush-tool-calls! (:flush! tool-call-controls)]
    (try
      (future
        (try
          (async/>!! result-ch
                     {:result (chat/run! system
                                         (merge {:session-id session-id
                                                  :request-id request-id
                                                  :messages messages
                                                  :context (:message-context opts)
                                                  :start! (:start! opts)
                                                  :on-resume-unstarted! (or (:on-admit! opts) (constantly nil))
                                                  :cancellation-token stopped?
                                                  :submission-scope :telegram
                                                  :user-answer-channel (:user-answer-channel opts)
                                                  :stream? true}
                                                (select-keys opts [:persist-user? :user-message
                                                                   :permission-profile :telegram-handoff-route
                                                                   :skip-loop-command? :require-idle? :on-admit!
                                                                   :loop-turn? :loop-run! :allowed-tools :allowed-actions
                                                                   :tool-bundle])))})
          (catch Throwable t
            (async/>!! result-ch {:error t}))))
      (loop [result-value nil
             terminal? false
             fallback-ch nil]
        (if (and result-value terminal?)
          (if-let [error (:error result-value)]
            (throw error)
            (do
              (when (and finalize! (not @stopped?) (not @finalized?) (not @suppress-approval-final?)
                         (not (#{:user-answer-required :approval-required} (get-in result-value [:result :stop-reason]))))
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
                (when (and (not @stopped?) event
                           (session-event? event session-id "message-update")
                           (string? (:delta payload)))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (when-not (and @suppress-approval-final?
                                 (:synthetic? payload))
                    (reset! saw-delta? true)
                    (when-let [on-delta (:on-delta stream-controls)]
                      (on-delta (:delta payload)))))
                (when (and (not @stopped?) event
                           (session-event? event session-id "message-update")
                           (string? (:thinking-delta payload)))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (when-let [on-thinking-delta (:on-thinking-delta stream-controls)]
                    (on-thinking-delta (:thinking-delta payload))))
                (when (and (not @stopped?) event
                           (session-event? event session-id "message-end")
                           (:tool-turn? payload)
                           (= "assistant" (:role payload)))
                  (when (and (not @saw-delta?)
                             (not (str/blank? (:content payload))))
                    (when flush-tool-calls! (flush-tool-calls!))
                    (when-let [on-delta (:on-delta stream-controls)]
                      (on-delta (:content payload))))
                  (reset! saw-delta? false))
                (when (and (not @stopped?) event
                           (session-event? event session-id "message-end")
                           (:final? payload))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (case (keyword (:stop-reason payload))
                    :user-answer-required nil
                    :approval-required nil
                    ;; The final content is authoritative even if preview deltas were dropped.
                    (when finalize! (finalize! (:content payload))))
                  (reset! finalized? true)
                  (reset! saw-delta? false))
                (when (and (not @stopped?) event
                           (session-event? event session-id "tool-execution-update")
                           (= :approval-required (keyword (:kind payload))))
                  (when flush-tool-calls! (flush-tool-calls!))
                  (reset! suppress-approval-final? true))
                (when (and (not @stopped?) event
                           (session-event? event session-id "tool-execution-start")
                           (not (managed-question-event? opts payload)))
                  (when-let [on-start! (:on-start! tool-call-controls)]
                    (on-start! payload)))
                (when (and (not @stopped?) event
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
                (when (and (not @stopped?) event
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

(defn- queued-turn-options [system config chat request-id session-id user-id]
  (let [store (:store system)
        token (:bot-token config)
        route (assoc (tg-api/destination store (:id chat) (:thread-id chat) (:is_forum chat))
                     :session-id session-id :user-id user-id)
        segments (atom 0)
        summaries (atom 0)
        queue! (fn [kind key payload]
                 (let [id (security/sha256-hex
                           (pr-str [(tg-api/bot-id token) (topics/conversation-key chat)
                                    request-id kind key]))]
                   (tg-outbound/enqueue! store token route id kind payload nil)))]
    {:enqueue-interaction! queue!
     :enqueue-reply-fn (fn [terminal? payload]
                         (queue! :reply (if terminal? :terminal (swap! segments inc)) payload))
     :enqueue-summary-fn (fn [payload]
                           (queue! :summary (swap! summaries inc) payload))}))

(defn- deliver-result! [system config opts chat-id session-id result send!]
  (case (:stop-reason result)
    :approval-required
    (doseq [approval (or (seq (:approvals result))
                         (approval-waits/pending-for-request (:store system) session-id (:request-id result)))]
      (when (and approval (or (nil? (:status approval)) (= "pending" (name (:status approval)))))
        (tg-approvals/send-card! system config opts chat-id approval)))
    :user-answer-required
    (when-let [wait (or (:user-answer-wait result)
                        (some-> (answer-waits/for-request (:store system) session-id (:request-id result))
                                user-answer/public-state))]
      (tg-user-answers/deliver-question! system config opts chat-id wait))
    (when send!
      (let [text (:content result)]
        (send! chat-id (if (str/blank? text) "(no response)" text))))))

(defn- run-turn!
  "Shared chat-turn runner: typing indicator, draft streaming controls,
   tool-call summaries, approval cards, and final reply delivery."
  [system config opts chat chat-id session-id messages]
  (let [token (:bot-token config)
        reply-keyboard-active? (atom false)
        stopped? (or (:stopped? opts) (atom false))
        request-id (or (:request-id opts) (str "telegram-turn:" (random-uuid)))
        key (topics/conversation-key chat)
        active-tasks (:active-tasks opts)
        opts (assoc opts
                    :loop-run! (bound-fn [system turn]
                                 (when-not (tg-sessions/current? (:store system) {:bot-id (:bot-id chat) :chat chat} session-id)
                                   (throw (ex-info "Telegram session changed" {:type :telegram-session-stale})))
                                 (run-turn! system config
                                            (-> opts (dissoc :request-id :stopped?) (assoc :loop-turn? true))
                                            chat chat-id session-id (:messages turn)))
                    :request-id request-id
                    :preview-wire-lock (Object.)
                    :stopped? stopped?
                    :message-context (if (:handoff? opts)
                                       (:message-context opts)
                                       (merge (topics/context chat) (:message-context opts)))
                    :telegram-handoff-route (tg-user-answers/handoff-route config chat (:user-answer-channel opts))
                    :clear-reply-keyboard? true
                    :reply-keyboard-active? reply-keyboard-active?)
        opts (if (:durable-delivery? opts)
               (merge opts (queued-turn-options system config chat request-id session-id
                                                (get-in opts [:user-answer-channel :user-id])))
               opts)
        send! (if-let [queue! (:enqueue-reply-fn opts)]
                (fn [_ text] (queue! true {:text text :rich? (tg-rich/enabled? config)}))
                (if (tg-rich/enabled? config)
                  (rich-send-fn system config opts)
                  (or (:send-message-fn opts)
                      (fn [cid text] (tg-api/send-message! token cid text)))))
        stop-typing! (atom nil)
        stream-controls (tg-streaming/build-controls safe-telegram! system config opts chat chat-id)
        active {:request-id request-id :chat-id chat-id :session-id session-id :stopped? stopped?
                :draft-id (:draft-id stream-controls)
                :finalize! (when-let [finalize! (:finalize! stream-controls)]
                             (bound-fn [] (finalize!)))}
        start! (bound-fn []
                 (when-not (or @stopped? (some-> (:worker-cancelled? opts) deref))
                   (when active-tasks (swap! active-tasks assoc key active))
                   (reset! stop-typing! (tg-streaming/start-typing-indicator! safe-telegram! system config opts chat-id))
                   true))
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
                 (run-chat-events! system config (assoc opts :start! start!) chat-id session-id messages
                                   stream-controls tool-call-controls reply-keyboard-active?)
                 (finally
                   (when active-tasks
                     (swap! active-tasks #(if (= active (get % key)) (dissoc % key) %)))
                   (when-let [stop! @stop-typing!] (stop!))
                   (when-let [stop-tool-calls! (:stop! tool-call-controls)]
                     (stop-tool-calls!))
                   (when-let [stop-controls! (:stop! stream-controls)]
                     (stop-controls!))))
        final-send! (when-not (:finalize! stream-controls) send!)]
    (when-not @stopped?
      (deliver-result! system config opts chat-id session-id result final-send!))
    result))

(defn- run-chat!
  [system config opts chat chat-id session-id user-content]
  (run-turn! system config opts chat chat-id session-id
             [{:role "user" :content user-content}]))

(defn- run-approved-continuation!
  [system config opts {:keys [session-id request-id step scope] :as wait}]
  (let [route (:telegram-handoff-route scope)
        chat (assoc (:chat route) :bot-id (:bot-id route))
        permissions (set (map keyword (:permissions scope)))
        profile (keyword (:permission-profile scope))
        current (set (map keyword (or (get-in system [:config :tools :profiles profile :permissions])
                                      (get-in system [:config :tools :permissions profile]))))
        context (assoc (select-keys scope [:workspace-root :working-dir])
                       :permissions (set (filter current permissions)))]
    (run-turn! system config
               (assoc opts :request-id (str "approval:" request-id ":" step)
                      :persist-user? false :skip-loop-command? true :require-idle? true
                      :permission-profile profile :message-context context
                      :tool-bundle (some-> (:tool-bundle scope) keyword)
                      :allowed-tools (some->> (:allowed-tools scope) (map keyword) set)
                      :allowed-actions (when-let [actions (:allowed-actions scope)]
                                         (update-vals actions #(set (map keyword %))))
                      :on-admit! #(approval-waits/admit-continuation! % wait)
                      :user-answer-channel (tg-user-answers/scope config (:id chat) (:user-id route)))
               chat (:id chat) session-id (session-history system session-id))))

(defn- run-chat-async!
  [system config opts chat chat-id session-id user-text]
  (future (run-chat! system config opts chat chat-id session-id user-text)))

(defn- update-request-id [config update]
  (when-let [update-id (:update_id update)]
    (str "telegram:" (tg-api/bot-id (:bot-token config)) ":" update-id)))

(defn- message-context [message]
  (let [reply (:reply_to_message message)]
    (cond-> (assoc (topics/context (topics/chat message)) :telegram-message-id (:message_id message))
      (and (pos-int? (:message_id reply))
           (= (get-in message [:chat :id]) (get-in reply [:chat :id]))
           (= (topics/thread-id message) (topics/thread-id reply)))
      (assoc :telegram-reply-message-id (:message_id reply)))))

(defn- routed-chat [store config message]
  (when-let [chat (topics/chat message)]
    (if (or (:thread-id chat) (not (:message_id message)))
      chat
      (let [thread (topics/thread-for store (tg-api/bot-id (:bot-token config)) (:id chat) (:message_id message))]
        (cond-> chat (pos-int? thread) (assoc :thread-id thread))))))

(defn- stop-command? [text]
  (and (string? text) (boolean (re-find #"(?i)^\s*/stop(?:@[a-z0-9_]+)?(?:\s|$)" text))))

(defn- respond-to-question! [system config opts chat-id user-id response ack!]
  (try
    (let [chat (:route-chat opts)
          key (topics/session-key (:bot-id chat) chat-id (:thread-id chat))
          session-id (:session-id (sqlite/get-channel-session-mapping (:store system) :telegram key))]
      (with-task!
        opts session-id
        (fn [opts]
          (tg-user-answers/respond!
           (fn [session-id request-id scope result]
             (let [opts (cond-> opts
                          (:durable-delivery? opts)
                          (merge (queued-turn-options system config chat request-id session-id (:user-id scope))))
                   send! (if-let [queue! (:enqueue-reply-fn opts)]
                           (fn [_ text] (queue! true {:text text :rich? (tg-rich/enabled? config)}))
                           (or (:send-message-fn opts) #(tg-api/send-message! (:bot-token config) %1 %2)))]
               (deliver-result! system config opts chat-id session-id result send!)))
           system config opts chat-id user-id response ack!))))
    (catch Exception e
      (if (contains? #{:user-answer-not-found :user-answer-expired :user-answer-conflict
                       :user-answer-pending :user-answer-stale :user-answer-effect-unsettled
                       :validation-failed :session-busy :request-in-progress :request-unavailable}
                     (:type (ex-data e)))
        (ack! (.getMessage e))
        (throw e)))))

(defn- process-routed-update!
  [system config {:keys [send-message-fn] :as opts} update]
  (let [opts (cond-> opts
               (nil? (:active-tasks opts)) (assoc :active-tasks (atom {})))
        callback-query (:callback_query update)
        stopped-generation (:stopped_message_generation update)
        message (:message update)
        chat (:route-chat opts)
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
          (if-let [[key active] (active-generation opts chat-id draft-id)]
            (do
              (stop-chat! system opts key (:session-id active) active true)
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
          (respond-to-question! system config (assoc opts :message-context (topics/context (:route-chat opts)))
                                (get-in callback-query [:message :chat :id])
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
            (let [wait (tg-approvals/callback-wait (:store system) config callback-query (:approval-id callback))]
              (with-task! opts (:session-id wait)
                (fn [opts]
                  (tg-approvals/process-callback!
                   safe-telegram! (partial run-approved-continuation! system config opts)
                   system config opts callback-query callback wait))))
            (catch Exception e
              (tg-approvals/answer-callback! safe-telegram! system config opts callback-query (.getMessage e) {:alert? true})
              (if (= :approval-forbidden (:type (ex-data e))) :blocked (throw e))))
          (do
            (tg-approvals/answer-callback! safe-telegram! system config opts callback-query "Unknown action." {:alert? true})
            :ignored)))

      (and chat-id question-command (allowed? config update))
      (do
        (let [send! (or send-message-fn #(tg-api/send-message! (:bot-token config) %1 %2))]
          (respond-to-question! system config (assoc opts :message-context (message-context message))
                                chat-id (get-in message [:from :id]) question-command
                                (fn [text] (safe-telegram! system chat-id :question-ack #(send! chat-id text)))))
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
              key (topics/conversation-key chat)
              request-id (update-request-id config update)
              replay-session (when request-id (:session-id (requests/get-request (:store system) request-id)))
              reset-policy (cond-> (:session-reset config)
                             (or replay-session (stop-command? text) (get @(:active-tasks opts) key))
                             (assoc :mode :none))
              _ (when (and replay-session
                           (not (tg-sessions/current? (:store system) {:bot-id (:bot-id chat) :chat chat} replay-session)))
                  (throw (ex-info "Telegram session changed" {:type :telegram-session-stale})))
              mapping (if replay-session
                        {:session-id replay-session}
                        (tg-sessions/ensure-session! (:store system) chat reset-policy))]
          (cancel-pending-reply-keyboard! system key)
          ((:event-sink system) {:event-type :channel.message.received
                                 :entity-type :channel
                                 :entity-id "telegram"
                                 :payload {:channel :telegram
                                           :direction :inbound
                                           :chat-id (str chat-id)
                                           :message-id (some-> message :message_id str)
                                           :sender-id (some-> message :from :id str)
                                           :media-count (reduce + (map tg-media/count-media (or (:album-messages opts) [message])))
                                           :thread-scope (str key)}})
          (when-let [reason (:reset-reason mapping)]
            (tg-approvals/close-reset-cards! safe-telegram! system config opts chat-id (:previous-session-id mapping))
            (when-let [event-sink (:event-sink system)]
              (event-sink {:event-type :telegram.session.auto-reset
                           :entity-type :telegram_chat
                           :entity-id (str chat-id)
                           :payload {:chat-id chat-id
                                     :reason reason
                                     :previous-session-id (:previous-session-id mapping)
                                     :session-id (:session-id mapping)}})))
          (cond
            (stop-command? text)
            (let [result (stop-chat! system opts key (:session-id mapping))]
              (send! chat-id (:content result))
              :processed)

            (and (not (str/blank? text))
                 (tg-commands/handle-media! config opts chat-id text))
            :processed

            :else
            (let [builtin-reply (when-not (str/blank? text)
                                  (tg-commands/response system chat text mapping))]
              (if builtin-reply
                (do
                  (send! chat-id builtin-reply)
                  (when (= "/reset" (:command (tg-commands/parse-args text)))
                    (tg-approvals/close-reset-cards! safe-telegram! system config opts chat-id (:session-id mapping)))
                  :processed)
                (do
                  (with-task!
                    opts (:session-id mapping)
                    (fn [opts]
                      (let [media-dir (some-> (get-in system [:config :iris :data-dir]) (io/file "telegram-media") str)
                            content (try
                                      (tg-media/user-content! config (cond-> opts media-dir (assoc :media-dir media-dir))
                                                              message)
                                      (catch Exception e
                                        (when-not @(:stopped? opts)
                                          (send! chat-id (str "Media processing failed: " (.getMessage e))))
                                        ::media-processing-failed))]
                        (when-not (or @(:stopped? opts) (= ::media-processing-failed content))
                          (when-let [invoked (seq (tg-commands/invoked-skill-names system (or text "")))]
                            (send! chat-id (str "Skills: " (str/join ", " (map #(str "/" %) invoked)))))
                          (let [opts (assoc opts :request-id request-id :message-context (message-context message)
                                            :user-answer-channel (tg-user-answers/scope config chat-id (get-in message [:from :id])))
                                run! (if (:async-chat? opts) run-chat-async! run-chat!)]
                            (run! system config opts chat chat-id (:session-id mapping) content))))))
                  :processed))))))

      :else nil)))

(defn process-update!
  [system config opts update]
  (let [store (:store system)
        message (or (:message update) (get-in update [:callback_query :message]))
        bot-id (tg-api/bot-id (:bot-token config))
        chat (some-> (if (:message update) (topics/chat message) (routed-chat store config message))
                     (assoc :bot-id bot-id))]
    (when (and (:message update) (allowed? config update))
      (doseq [entry (or (:album-messages opts) [message])]
        (topics/remember! store bot-id (:id chat) (:message_id entry) (:thread-id chat)))
      (let [reply (:reply_to_message message)]
        (when (and reply (= (:id chat) (get-in reply [:chat :id]))
                   (= (:thread-id chat) (topics/thread-id reply)))
          (topics/remember! store bot-id (:id chat) (:message_id reply) (:thread-id chat)))))
    (binding [tg-api/*destination* (tg-api/destination store (:id chat) (:thread-id chat) (:is_forum chat))]
      (process-routed-update! system config (assoc opts :route-chat chat) update))))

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

(defrecord TelegramService [system config running? future last-offset opts dispatcher workers status lease]
  channels/IChannelAdapter
  (describe-adapter [_] (description))
  (adapter-health-check [this] (health-check this))
  (start-adapter! [this] (start! this))
  (stop-adapter! [this] (stop! this))
  (send-adapter-message! [_ destination message]
    (let [{:keys [recipient content attachments thread-id]} (channels/normalize-send-message destination message)]
      (when (seq attachments)
        (channels/unsupported-operation! :send-attachments {:adapter :telegram}))
      (binding [tg-api/*destination* (tg-api/destination (:store system) recipient thread-id)]
        (if (not= false (:rich-messages? config))
          ((rich-send-fn system config opts) recipient content)
          (tg-api/send-message! (:bot-token config) recipient content)))))
  channels/IChannelTyping
  (send-adapter-typing! [_ recipient metadata]
    (binding [tg-api/*destination* (tg-api/destination (:store system) recipient (:thread-id metadata))]
      (tg-api/send-chat-action! (:bot-token config) recipient "typing"))))

(defn create-service
  ([system] (create-service system {:durable-delivery? true}))
  ([system opts]
   (map->TelegramService
    {:system system
     :config (get-in system [:config :channel-adapters :telegram])
     :running? (atom false)
     :future (atom nil)
     :last-offset (atom nil)
     :opts (merge {:active-tasks (atom {})} opts)
     :dispatcher (atom nil)
     :workers (atom {})
     :status (atom {:state :stopped})
     :lease (atom nil)})))

(defn- current-system [system]
  (if-let [system-ref (:system-ref system)]
    (or @system-ref system)
    system))

(defn enabled? [service]
  (and (true? (get-in service [:config :enabled]))
       (not (str/blank? (get-in service [:config :bot-token])))))

(defn handoff-runner
  "Return a Telegram turn runner only while the saved bot and recipient are authorized."
  [system {:keys [bot-id chat user-id]}]
  (let [{:keys [config opts running?] :as service} (:telegram-service system)]
    (when (and (enabled? service) @running?
               (= bot-id (tg-api/bot-id (:bot-token config)))
               (integer? (:id chat))
               (allowed? config {:message {:chat chat :from {:id user-id}}}))
      (fn [{:keys [session-id messages context] :as turn}]
        (binding [tg-api/*destination* (tg-api/destination (:store system) (:id chat)
                                                           (:thread-id chat) (:is_forum chat))]
          (run-turn! system config
                     (merge opts (select-keys turn [:request-id :persist-user? :user-message
                                                    :permission-profile])
                            {:message-context context :handoff? true
                             :user-answer-channel (tg-user-answers/scope config (:id chat) user-id)})
                     chat (:id chat) session-id messages))))))

(defn- inbox-source [config]
  (str "telegram:" (tg-api/bot-id (:bot-token config))))

(defn- inbox-entry [store config update]
  (let [id (:update_id update)
        reaction (tg-reactions/update-payload update)
        stopped (:stopped_message_generation update)
        message (or (:message update) (get-in update [:callback_query :message]))
        callback-id (get-in update [:callback_query :id])
        allowed (if reaction (reaction-allowed? config update) (allowed? config update))
        chat (when (and allowed (not reaction) (not stopped))
               (if (:message update) (topics/chat message) (routed-chat store config message)))
        control? (or stopped (stop-command? (:text (:message update))))
        partition (cond
                    (and (not allowed) callback-id) "!denied-callback"
                    (not allowed) nil
                    reaction (str "!reaction:" (get-in reaction [:chat :id]))
                    control? (str "!stop:" (or (get-in stopped [:chat :id]) (:id chat)))
                    (:id chat) (str (topics/conversation-key chat))
                    callback-id "!callback"
                    :else nil)]
    {:update_id id
     :partition partition
     :album-id (when (and partition allowed (:message update)) (:media_group_id message))
     :update (cond
               (and (not allowed) callback-id) {:update_id id :denied_callback_id callback-id}
               partition update
               :else {:update_id id})}))

(defn- process-batch! [system config opts cancelled? [update :as updates]]
  (let [system* (current-system system)
        album (when (get-in update [:message :media_group_id]) (mapv :message updates))
        opts* (cond-> (assoc opts :async-chat? false :worker-cancelled? cancelled?)
                album (assoc :album-messages album))]
    (if-let [callback-id (:denied_callback_id update)]
      (tg-approvals/answer-callback! safe-telegram! system* config opts*
                                     {:id callback-id} "Not allowed." {:alert? true})
      (process-update! system* config opts* update))))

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

(defn- expire-approvals! [system config opts]
  (let [store (:store system)
        expired (approval-waits/expire-telegram! store (tg-api/bot-id (:bot-token config)))]
    (doseq [[_ [wait]] (group-by (juxt :session-id :request-id :step) expired)
            :let [{:keys [chat] :as route} (get-in wait [:scope :telegram-handoff-route])]
            :when (and (access/authorized-route? config route)
                       (tg-sessions/current? store route (:session-id wait))
                       (approval-waits/step-ready? store wait))]
      (try
        (binding [tg-api/*destination* (tg-api/destination store (:id chat) (:thread-id chat) (:is_forum chat))]
          (run-approved-continuation! system config opts wait))
        (catch InterruptedException e (throw e))
        (catch Exception e
          (logging/log-error! :telegram/expired-step-failed e {:request-id (:request-id wait)}))))))

(defn- maintenance! [store system config opts running?]
  (let [directory (some-> (get-in system [:config :iris :data-dir]) (io/file "telegram-media"))]
    (loop [minute 0]
      (when @running?
        (try
          (expire-approvals! (current-system system) config opts)
          (when (zero? minute)
            (tg-maintenance/sweep! store directory (Instant/now)))
          (catch InterruptedException e (throw e))
          (catch Exception e
            (logging/log-error! :telegram/maintenance-failed e {})))
        (Thread/sleep 60000)
        (recur (mod (inc minute) (* 24 60)))))))

(defn- delivery-allowed? [store config chat-id thread-id {:keys [user-id session-id approval-id question-id]}]
  (and (access/allowed? config (or user-id (when (pos-int? chat-id) chat-id)) chat-id)
       (or (nil? approval-id) (= :waiting (:phase (approval-waits/get-wait store approval-id))))
       (or (nil? question-id) (= :waiting (:phase (answer-waits/get-wait store question-id))))
       (or (nil? session-id)
           (tg-sessions/current? store {:bot-id (tg-api/bot-id (:bot-token config))
                                        :chat {:id chat-id :thread-id (when (pos? thread-id) thread-id)}}
                                 session-id))))

(defn start!
  [service]
  (when (enabled? service)
    (locking service
      (let [{:keys [system config running? last-offset opts status dispatcher workers lease]} service
            worker (:future service)
            store (:store (current-system system))
            source (inbox-source config)
            bot-id (tg-api/bot-id (:bot-token config))]
        (when-not @running?
          (if-let [release! (tg-transport/acquire-poller! bot-id)]
            (try
              (let [_ (when (= bot-id (some-> config :legacy-bot-id str))
                        (tg-sessions/adopt-legacy! store bot-id))
                    offset (sqlite/get-channel-offset store source)
                    report! (partial poll-error! system)
                    fetch! (or (:get-updates-fn opts) #(tg-api/get-updates! (:bot-token config) %))
                    ;; Each start owns its own gate, so a slow request from a stopped poller
                    ;; cannot enqueue updates under a later start.
                    gate (atom true)
                    worker-pool (atom {})
                    menu-request! (or (:menu-request-fn opts)
                                      (when-not (= "default" bot-id)
                                        #(tg-api/request! (:bot-token config) %1 %2)))
                    transport {:store store :source source :running? gate :last-offset last-offset
                               :status status :fetch! fetch! :report! report!
                               :poll-options {:timeout (or (:poll-timeout-seconds config) 30)
                                              :limit (or (:poll-limit config) 100)}
                               :accept! #(inbox/enqueue! store source (mapv (partial inbox-entry store config) %))
                               :workers worker-pool
                               :process! (partial process-batch! system config opts)}]
                (reset! last-offset (:next_offset offset))
                (reset! status (cond-> {:state :starting}
                                 (:updated_at offset) (assoc :cursor-at (Instant/parse (:updated_at offset)))))
                (notify-lifecycle! system config opts :agent-start-notification agent-started-content)
                (reset! lease release!)
                (reset! workers worker-pool)
                (reset! running? true)
                (reset! dispatcher {:gate gate
                                    :worker (future (tg-transport/dispatch! transport))
                                    :outbound (when (:durable-delivery? opts)
                                                (tg-outbound/start! store (:bot-token config) (:event-sink system)
                                                                    (partial delivery-allowed? store config)))
                                    :maintenance (future (maintenance! store system config opts gate))
                                    :menu-sync (when menu-request!
                                                 (future
                                                   (try
                                                     (tg-commands/sync-menu! menu-request!)
                                                     (catch InterruptedException e (throw e))
                                                     (catch Exception e
                                                       (poll-error! system :menu-sync e nil)))))})
                (reset! worker (future (tg-transport/poll! transport))))
              (catch Exception e
                (release!)
                (throw e)))
            (reset! status {:state :lease-conflict :last-error {:type :poller-already-running}}))))))
  service)

(defn- await-worker [worker deadline]
  (try
    (deref worker (max 0 (quot (- deadline (System/nanoTime)) 1000000)) ::timeout)
    (catch java.util.concurrent.CancellationException _ nil)
    (catch java.util.concurrent.ExecutionException _ nil)))

(defn- drain-active-tasks! [service deadline]
  (let [system (current-system (:system service))
        opts (:opts service)
        overdue (filterv #(= ::timeout (await-worker (:done %) deadline))
                         (vals (some-> service :workers deref deref)))]
    (doseq [{:keys [cancelled?]} overdue] (reset! cancelled? true))
    (try
      (doseq [[key {:keys [future session-id] :as active}] @(:active-tasks opts)]
        (when (or (nil? future) (= ::timeout (await-worker future deadline)))
          (stop-chat! system opts key session-id active true)))
      (finally
        (doseq [{:keys [future]} overdue] (future-cancel future))))))

(defn stop!
  ([service] (stop! service 5000))
  ([service timeout-ms]
   (when service
     (locking service
       (when @(:running? service)
         (let [{:keys [gate worker maintenance menu-sync outbound]} @(:dispatcher service)
               deadline (+ (System/nanoTime) (* 1000000 (long timeout-ms)))]
           (reset! (:running? service) false)
           (reset! gate false)
           (try
             (when-let [poller @(:future service)]
               (future-cancel poller))
             (when (= ::timeout (await-worker worker deadline)) (future-cancel worker))
             (future-cancel maintenance)
             (when menu-sync (future-cancel menu-sync))
             (drain-active-tasks! service deadline)
             (when outbound
               ((:drain! outbound))
               (await-worker (:worker outbound) deadline)
               ((:stop! outbound)))
             (cancel-all-pending-reply-keyboards! (current-system (:system service)))
             (notify-lifecycle! (:system service) (:config service) (:opts service)
                                :agent-stop-notification agent-stopped-content)
             (finally
               (when-let [stop! (:stop! outbound)] (stop!))
               (when-let [release! @(:lease service)] (release!))
               (reset! (:lease service) nil)
               (reset! (:future service) nil)
               (reset! (:dispatcher service) nil)
               (reset! (:status service) {:state :stopped})))))))
   service))

(defn- worker-running? [worker]
  (boolean (and worker (not (realized? worker)))))

(defn health-check [service]
  (let [{:keys [state poll-started-at last-success-at last-error dispatcher-error] :as status}
        (some-> service :status deref)
        enabled (boolean (enabled? service))
        started (boolean (some-> service :running? deref))
        polling (worker-running? (some-> service :future deref))
        dispatching (worker-running? (some-> service :dispatcher deref :worker))
        outbound-required? (get-in service [:opts :durable-delivery?])
        outbound-running? (worker-running? (some-> service :dispatcher deref :outbound :worker))
        stalled? (boolean (and (= :polling state) poll-started-at
                               (.isBefore ^Instant poll-started-at (.minusSeconds (Instant/now) 95))))]
    (merge (into {} (map (fn [[k v]] [k (if (instance? Instant v) (str v) v)]))
                 (dissoc status :cursor-at))
           {:state (if (and started (not polling)) :worker-exited state)
            :healthy (or (not enabled)
                         (boolean (and polling dispatching (or (not outbound-required?) outbound-running?)
                                       last-success-at (not stalled?)
                                       (nil? last-error) (nil? dispatcher-error))))
            :enabled enabled
            :started started
            :running polling
            :dispatcher-running dispatching
            :outbound-running outbound-running?
            :stalled stalled?
            :last-offset (some-> service :last-offset deref)})))
