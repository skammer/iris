(ns agent.telegram.streaming
  "Telegram draft streaming, typing indicator, thinking quote, and tool summaries.

   Two streaming modes share one controls contract:
   - rich (default): sendRichMessageDraft flushes with live thinking in a
     <tg-thinking> block, finalized via sendRichMessage with thinking as a
     collapsed <details> block. Draft errors only downgrade previews.
   - legacy: MarkdownV2 sendMessageDraft flushes, thinking sent afterwards
     as a separate expandable HTML quote.

   Draft cadence is owned by a trailing-edge scheduler: content arriving
   inside the throttle window is flushed when the window elapses rather
   than waiting for the next delta, so drafts update at a steady
   stream-flush-ms metronome. A keepalive re-flush during silent gaps
   keeps the ephemeral draft from hitting Telegram's ~30s preview TTL."
  (:require
   [agent.telegram.api :as tg-api]
   [agent.telegram.rich :as rich]
   [agent.telegram.tool-summary :as tool-summary]
   [agent.tools.display :as tool-display]
   [agent.util :as util]
   [clojure.string :as str]))

(def ^:private max-source-chars 3400)
;; Telegram's per-chat guideline is at most one message per second; drafts
;; follow it with the flush window pinned to that maximum.
(def ^:private stream-flush-ms 1000)
(def ^:private draft-keepalive-ms 25000)
(def ^:private scheduler-tick-ms 200)
(def ^:private typing-refresh-ms 4000)
(def ^:private max-draft-id 2147483647)

(defn- thinking-quote-html [text]
  (let [clipped (util/truncate text max-source-chars (constantly "\n\n[truncated]"))]
    (str "<blockquote expandable>thinking\n\n"
         (tool-display/escape-html clipped)
         "</blockquote>")))

(defn- private-chat? [chat]
  (= "private" (:type chat)))

(defn- rich-message-empty-error? [error]
  (= "Bad Request: RICH_MESSAGE_EMPTY"
     (get-in (ex-data error) [:body :description])))

(defn- final-reply-markup [opts]
  (when (and (:clear-reply-keyboard? opts)
             (not (some-> (:reply-keyboard-active? opts) deref true?)))
    {:remove_keyboard true}))

(defn- next-draft-id []
  ;; Stream and tool-status controls coexist in one chat; random allocation
  ;; avoids adjacent timestamp ids colliding after either control rotates.
  (.nextInt (java.util.concurrent.ThreadLocalRandom/current)
            1
            max-draft-id))

(defn- rotate-draft-id
  [id]
  (if (>= id max-draft-id) 1 (inc id)))

(defn- make-flush-scheduler
  "Coalesce preview updates. Capture the latest draft under lock and send it on
   the worker after releasing the lock."
  [lock has-content? snapshot! & [wire-lock]]
  (let [last-flush (atom 0)
        dirty? (atom false)
        generation (atom 0)
        stopped? (atom false)
        wire-lock (or wire-lock (Object.))
        worker (future
                 (while (not @stopped?)
                   (let [[revision send!]
                         (locking lock
                           (let [now (System/currentTimeMillis)
                                 elapsed (- now @last-flush)]
                             (when (or (and @dirty? (>= elapsed stream-flush-ms))
                                       (and (pos? @last-flush) (not @dirty?) (has-content?)
                                            (>= elapsed draft-keepalive-ms)))
                               (reset! dirty? false)
                               (reset! last-flush now)
                               [@generation (snapshot!)])))]
                     (when send!
                       (locking wire-lock
                         (when (and (not @stopped?) (= revision @generation))
                           (send!)))))
                   (Thread/sleep scheduler-tick-ms)))]
    {:request! #(reset! dirty? true)
     :reset! (fn []
               (swap! generation inc)
               (reset! dirty? false)
               (reset! last-flush 0))
     :stop! (fn []
              (reset! stopped? true)
              (future-cancel worker))}))

(defn- build-legacy-controls
  [safe-telegram! system config opts chat-id]
  (let [token (:bot-token config)
        lock (Object.)
        draft-id (atom (next-draft-id))
        accumulator (atom "")
        thinking-accumulator (atom "")
        send-draft! (or (:send-message-draft-fn opts)
                        (fn [cid did text]
                          (tg-api/send-message-draft!
                           token cid did text
                           {:can-stop? true :keep-on-stop? true})))
        send-msg! (or (:send-message-fn opts)
                      (fn [cid text] (tg-api/send-message! token cid text)))
        send-msg-with-markup! (or (:send-message-with-reply-markup-fn opts)
                                  (when-not (:send-message-fn opts)
                                    (fn [cid text reply-markup]
                                      (tg-api/send-message-with-reply-markup!
                                       token cid text reply-markup)))
                                  (fn [cid text _] (send-msg! cid text)))
        send-html! (or (:send-html-message-fn opts)
                       (fn [cid text] (tg-api/send-html-message! token cid text)))
        do-flush! (fn []
                    (let [text @accumulator
                          id @draft-id]
                      (when-not (str/blank? text)
                        (fn [] (safe-telegram! system chat-id :draft-update
                                               #(send-draft! chat-id id text))))))
        scheduler (make-flush-scheduler lock
                                        #(not (str/blank? @accumulator))
                                        do-flush! (:preview-wire-lock opts))
        finalize-thinking! (fn []
                             (let [[text] (locking lock (reset-vals! thinking-accumulator ""))]
                               (when-not (str/blank? text)
                                 (if-let [queue! (:enqueue-reply-fn opts)]
                                   (queue! false {:legacy-thinking-html (thinking-quote-html text)})
                                   (safe-telegram! system chat-id :thinking-summary
                                                   #(send-html! chat-id (thinking-quote-html text)))))))
        finalize! (fn finalize!
                    ([] (finalize! nil))
                    ([final-content]
                     (let [[text thinking]
                           (locking lock
                             (let [[buffer] (reset-vals! accumulator "")
                                   [thinking] (reset-vals! thinking-accumulator "")]
                               ((:reset! scheduler))
                               (swap! draft-id rotate-draft-id)
                               [(if (string? final-content) final-content buffer) thinking]))]
                       (if-let [queue! (:enqueue-reply-fn opts)]
                         (when (or (not (str/blank? text)) (not (str/blank? thinking)))
                           (queue! (string? final-content)
                                   {:text text :reply-markup (final-reply-markup opts)
                                    :legacy-thinking-html (when-not (str/blank? thinking)
                                                            (thinking-quote-html thinking))}))
                         (do
                           (when-not (str/blank? thinking)
                             (safe-telegram! system chat-id :thinking-summary
                                             #(send-html! chat-id (thinking-quote-html thinking))))
                           (when-not (str/blank? text)
                             (safe-telegram! system chat-id :draft-finalize
                                             #(if-let [markup (final-reply-markup opts)]
                                                (send-msg-with-markup! chat-id text markup)
                                                (send-msg! chat-id text)))))))))]
    {:on-delta (fn [delta]
                 (swap! accumulator str delta)
                 ((:request! scheduler)))
     :on-thinking-delta (fn [delta]
                          (swap! thinking-accumulator str delta))
     :finalize-thinking! finalize-thinking!
     :draft-id draft-id
     :finalize! finalize!
     :stop! (:stop! scheduler)}))

(defn- build-rich-controls
  [safe-telegram! system config opts chat-id]
  (let [token (:bot-token config)
        lock (Object.)
        draft-id (atom (next-draft-id))
        accumulator (atom "")
        thinking-accumulator (atom "")
        ;; Thinking drained by finalize-thinking! but not yet delivered; it
        ;; rides along in drafts and lands in the final <details> block.
        pending-thinking (atom "")
        rich-draft-ok? (atom true)
        send-rich-draft! (or (:send-rich-message-draft-fn opts)
                             (fn [cid did markdown]
                               (tg-api/send-rich-message-draft!
                                token cid did markdown
                                {:can-stop? true :keep-on-stop? true})))
        send-rich! (or (:send-rich-message-fn opts)
                       (fn [cid markdown] (tg-api/send-rich-message! token cid markdown)))
        send-rich-with-markup! (or (:send-rich-message-with-reply-markup-fn opts)
                                   (when-not (:send-rich-message-fn opts)
                                     (fn [cid markdown reply-markup]
                                       (tg-api/send-rich-message!
                                        token cid markdown {:reply-markup reply-markup})))
                                   (fn [cid markdown _] (send-rich! cid markdown)))
        send-draft! (or (:send-message-draft-fn opts)
                        (fn [cid did text]
                          (tg-api/send-message-draft!
                           token cid did text
                           {:can-stop? true :keep-on-stop? true})))
        send-msg! (or (:send-message-fn opts)
                      (fn [cid text] (tg-api/send-message! token cid text)))
        send-msg-with-markup! (or (:send-message-with-reply-markup-fn opts)
                                  (when-not (:send-message-fn opts)
                                    (fn [cid text reply-markup]
                                      (tg-api/send-message-with-reply-markup!
                                       token cid text reply-markup)))
                                  (fn [cid text _] (send-msg! cid text)))
        send-html! (or (:send-html-message-fn opts)
                       (fn [cid text] (tg-api/send-html-message! token cid text)))
        thinking-now (fn [] (str @pending-thinking @thinking-accumulator))
        has-content? (fn [] (or (not (str/blank? @accumulator))
                                (not (str/blank? (thinking-now)))))
        ;; Legacy drafts can't carry thinking text, but an empty draft shows
        ;; Telegram's native "Thinking…" placeholder — without it a downgrade
        ;; during a thinking-only phase leaves the chat blank until the
        ;; previous draft's TTL wipes it.
        legacy-draft! (fn [id text]
                        (send-draft! chat-id id (if (str/blank? text) "" text)))
        legacy-finalize! (fn [thinking text]
                           (when-not (str/blank? thinking)
                             (safe-telegram! system chat-id :thinking-summary
                                             #(send-html! chat-id (thinking-quote-html thinking))))
                           (when-not (str/blank? text)
                             (safe-telegram! system chat-id :draft-finalize
                                             #(if-let [reply-markup (final-reply-markup opts)]
                                                (send-msg-with-markup! chat-id text reply-markup)
                                                (send-msg! chat-id text)))))
        do-flush! (fn []
                    (let [text @accumulator
                          id @draft-id
                          thinking (thinking-now)]
                      (when (or (not (str/blank? text)) (not (str/blank? thinking)))
                        (fn []
                          (if @rich-draft-ok?
                            (safe-telegram! system chat-id :rich-draft-update
                                            #(try
                                               (send-rich-draft! chat-id id (rich/compose-draft thinking text))
                                               (catch Exception e
                                                 ;; Partial Markdown may yield no RichBlocks until the next delta.
                                                 (when-not (rich-message-empty-error? e)
                                                   (reset! rich-draft-ok? false)
                                                   (throw e)))))
                            (safe-telegram! system chat-id :draft-update
                                            #(legacy-draft! id text)))))))
        scheduler (make-flush-scheduler lock has-content? do-flush! (:preview-wire-lock opts))
        finalize! (fn finalize!
                    ([] (finalize! nil))
                    ([final-content]
                     (let [[text thinking]
                           (locking lock
                             (let [text (if (string? final-content) final-content @accumulator)
                                   thinking (thinking-now)]
                               (reset! accumulator "")
                               (reset! thinking-accumulator "")
                               (reset! pending-thinking "")
                               ((:reset! scheduler))
                               [text thinking]))]
                       (when (or (not (str/blank? text)) (not (str/blank? thinking)))
                         (if-let [queue! (:enqueue-reply-fn opts)]
                           (queue! (string? final-content)
                                   {:rich? true :thinking thinking :text text
                                    :reply-markup (final-reply-markup opts)
                                    :legacy-thinking-html (when-not (str/blank? thinking)
                                                            (thinking-quote-html thinking))})
                           (safe-telegram! system chat-id :rich-finalize
                                           #(tg-api/deliver-rich-chunks!
                                             (rich/final-chunks thinking text)
                                             (fn [idx chunk]
                                               (if-let [markup (and (zero? idx) (final-reply-markup opts))]
                                                 (send-rich-with-markup! chat-id chunk markup)
                                                 (send-rich! chat-id chunk)))
                                             (fn [e idx remaining]
                                               (if (zero? idx)
                                                 (legacy-finalize! thinking text)
                                                 (doseq [chunk remaining]
                                                   (safe-telegram! system chat-id :draft-finalize
                                                                   (fn [] (send-msg! chat-id chunk)))))
                                               (throw e)))))))))]
    {:on-delta (fn [delta]
                 (swap! accumulator str delta)
                 ((:request! scheduler)))
     ;; Rich drafts can show thinking live, so thinking deltas flush too.
     :on-thinking-delta (fn [delta]
                          (swap! thinking-accumulator str delta)
                          ((:request! scheduler)))
     ;; Drain into pending: thinking is delivered with the final message
     ;; rather than as a separate send.
     :finalize-thinking! (fn []
                           (let [text @thinking-accumulator]
                             (reset! thinking-accumulator "")
                             (swap! pending-thinking str text)))
     ;; One live draft id per turn. Tool status must overwrite the assistant
     ;; preview that was just persisted, otherwise both previews coexist for
     ;; Telegram's 30-second draft TTL and look like duplicate messages.
     :draft-id draft-id
     :finalize! finalize!
     :stop! (:stop! scheduler)}))

(defn build-controls
  [safe-telegram! system config opts chat chat-id]
  (when (private-chat? chat)
    (if (rich/enabled? config)
      (build-rich-controls safe-telegram! system config opts chat-id)
      (build-legacy-controls safe-telegram! system config opts chat-id))))

(defn- visible-tool-call?
  [system tool-name]
  (true? (:show-tool-calls?
          (tool-display/channel-config system :telegram tool-name))))

(defn- tool-call-key [{:keys [tool-call-id source-index tool-name]}]
  (or tool-call-id [source-index tool-name]))

(defn- add-call-once [calls call]
  (let [key (tool-call-key call)]
    (if (some #(= key (tool-call-key %)) calls)
      calls
      (conj calls call))))

(defn- remove-call [calls call]
  (let [key (tool-call-key call)]
    (filterv #(not= key (tool-call-key %)) calls)))

(defn- calling-tools-draft [started running]
  (let [n (count started)
        current (or (last running) (last started))
        raw-tool-name (:tool-name current)
        tool-name (cond
                    (keyword? raw-tool-name) (name raw-tool-name)
                    (some? raw-tool-name) (str raw-tool-name)
                    :else nil)]
    (str "<tg-thinking>Calling " n " " (if (= 1 n) "tool" "tools") "..."
         (when tool-name
           (str " " (tool-display/escape-html tool-name)))
         "</tg-thinking>")))

(defn- append-receipt [receipts receipt]
  (let [call-id (:tool-call-id receipt)]
    (if-let [idx (and call-id
                      (first (keep-indexed
                              (fn [i existing]
                                (when (= call-id (:tool-call-id existing)) i))
                              receipts)))]
      (assoc receipts idx receipt)
      (conj receipts receipt))))

(defn- ordered-receipts [receipts]
  (->> receipts
       (map-indexed vector)
       (sort-by (fn [[idx receipt]]
                  [(or (:source-index receipt) Long/MAX_VALUE) idx]))
       (mapv second)))

(defn build-tool-call-controls
  "Aggregates consecutive tool calls into one Telegram message. In private
   rich-message chats, a draft-only RichBlockThinking status remains visible
   while tools run; the next assistant output flushes one expandable summary."
  [safe-telegram! system config opts chat-id stream-controls]
  (let [cfg (tool-display/channel-config system :telegram nil)]
    (when (true? (:show-tool-calls? cfg))
      (let [token (:bot-token config)
            lock (Object.)
            active? (atom false)
            receipts (atom [])
            started-calls (atom [])
            running-calls (atom [])
            draft-id (or (:draft-id stream-controls) (atom (next-draft-id)))
            rich? (rich/enabled? config)
            rich-draft-ok? (atom rich?)
            draft? (and rich? (some? stream-controls))
            finalize-stream! (:finalize! stream-controls)
            send-rich-draft! (or (:send-rich-message-draft-fn opts)
                                 (fn [cid did markdown]
                                   (tg-api/send-rich-message-draft!
                                    token cid did markdown
                                    {:can-stop? true :keep-on-stop? true})))
            send-rich! (or (:send-rich-message-fn opts)
                           (fn [cid markdown]
                             (tg-api/send-rich-message! token cid markdown)))
            send-message! (or (:send-message-fn opts)
                              (fn [cid text]
                                (tg-api/send-message! token cid text)))
            snapshot-draft! (fn []
                              (when (and draft? @active? @rich-draft-ok?)
                                (let [id @draft-id
                                      text (calling-tools-draft @started-calls @running-calls)]
                                  (fn []
                                    (safe-telegram! system chat-id :tool-call-draft
                                                    #(try
                                                       (send-rich-draft! chat-id id text)
                                                       (catch Exception e
                                                         (reset! rich-draft-ok? false)
                                                         (throw e))))))))
            scheduler (when draft?
                        (make-flush-scheduler lock #(boolean @active?) snapshot-draft! (:preview-wire-lock opts)))
            begin! (fn [call running?]
                     (when (visible-tool-call? system (:tool-name call))
                       (when (and (not @active?) finalize-stream!) (finalize-stream!))
                       (locking lock
                         (reset! active? true)
                         (swap! started-calls add-call-once call)
                         (when running?
                           (swap! running-calls add-call-once call))
                         (when scheduler ((:request! scheduler))))))
            complete! (fn [receipt]
                        (when (visible-tool-call? system (:tool-name receipt))
                          (begin! receipt false)
                          (locking lock
                            (let [status (get-in receipt [:result :delivery-status])]
                              (swap! receipts append-receipt (cond-> receipt status (assoc :status status))))
                            (swap! running-calls remove-call receipt)
                            (when scheduler ((:request! scheduler))))))
            flush! (fn []
                     (let [batch (locking lock
                                   (when @active?
                                     (reset! active? false)
                                     (reset! started-calls [])
                                     (reset! running-calls [])
                                     (when scheduler ((:reset! scheduler)))
                                     (ordered-receipts (first (reset-vals! receipts [])))))]
                       (when (seq batch)
                         (let [queue! (:enqueue-summary-fn opts)
                               title-fn (or (:tool-summary-title-fn opts)
                                            (when-not queue!
                                              #(tool-summary/generate-title system (:session-id opts) (:user-request opts) %)))
                               title (if title-fn
                                       (title-fn batch)
                                       (tool-summary/fallback-title (:user-request opts)))
                               rich-summary (when rich? (tool-display/telegram-rich-batch-summary system title batch))
                               plain-summary (tool-display/telegram-plain-batch-summary system title batch)]
                           (if queue!
                             (queue! {:rich rich-summary :plain plain-summary})
                             (safe-telegram! system chat-id :tool-call-summary
                                             #(if rich?
                                                (tg-api/deliver-rich-chunks!
                                                 [rich-summary]
                                                 (fn [_ markdown] (send-rich! chat-id markdown))
                                                 (fn [error _ _]
                                                   (send-message! chat-id plain-summary)
                                                   (throw error)))
                                                (send-message! chat-id plain-summary))))))))
            stop! (fn []
                    (flush!)
                    (when scheduler ((:stop! scheduler))))]
        {:on-start! (fn [call]
                      (begin! call true))
         :on-end! (fn [{:keys [receipt]}]
                    (complete! receipt))
         :flush! flush!
         :stop! stop!}))))

(defn start-typing-indicator!
  [safe-telegram! system config opts chat-id]
  (let [token (:bot-token config)
        running? (atom true)
        send-action! (or (:send-chat-action-fn opts)
                         (fn [cid action] (tg-api/send-chat-action! token cid action)))
        worker (future
                 (while @running?
                   (safe-telegram! system chat-id :typing
                                   #(send-action! chat-id "typing"))
                   (Thread/sleep typing-refresh-ms)))]
    (fn []
      (reset! running? false)
      (future-cancel worker))))
