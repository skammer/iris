(ns agent.chat.subscribers
  "Chat-turn side effects driven by runtime events. Persists final messages,
   accumulates streaming deltas, invokes tool callbacks, and forwards every
   event to the system event sink."
  (:require
   [agent.chat.history :as history]
   [agent.chat.service :as service]
   [agent.chat.util :as chat-util]
   [agent.logging :as logging]
   [agent.runtime.cancel :as cancel]
   [agent.runtime.compaction :as compaction]
   [agent.util :as util]))

(defn- publish-observation! [event f]
  (try
    (f)
    (catch Exception e
      (logging/log-error! :agent.chat/event-publication-failed e
                          (select-keys event [:event-type :entity-id :request-id])))))

(defn loop-event-sink
  [system subscribers]
  (fn [event]
    (doseq [{:keys [operation f required?]} subscribers]
      (try
        (f event)
        (catch Exception e
          (when required?
            (throw (ex-info "Required chat persistence failed"
                            {:type :chat-persistence-failed :operation operation} e)))
          (publish-observation!
           event #(chat-util/emit-operation-failed! system
                                                    (:entity-id event)
                                                    (:request-id event)
                                                    operation
                                                    e
                                                    {:trigger-event-type (:event-type event)})))))
    (publish-observation! event #(chat-util/emit! system event))))

(defn with-turn-timing
  "Record cumulative milestones on the existing terminal event. The flusher
   serializes calls. Content is measured before transport and excludes thinking."
  [sink queued-at-ns turn-start-ns]
  (let [origin (or queued-at-ns turn-start-ns)
        timing (volatile! {:turn-start (/ (double (- turn-start-ns origin)) 1e6)})]
    (fn [{:keys [event-type payload] :as event}]
      (case event-type
        :agent-start (vswap! timing assoc :agent-start (util/duration-ms origin))
        :message-update (when (and (nil? (:first-content @timing))
                                   (not (:synthetic? payload))
                                   (string? (:delta payload)) (seq (:delta payload)))
                          (vswap! timing assoc :first-content (util/duration-ms origin)))
        nil)
      (sink (if (= :agent-end event-type)
              (assoc-in event [:payload :timing-ms]
                        (assoc @timing :agent-end (util/duration-ms origin)))
              event)))))

(defn- content-block-thinking [content-blocks]
  (not-empty
   (apply str
          (keep (fn [block]
                  (when (= "thinking" (some-> (:type block) name))
                    (:text block)))
                content-blocks))))

(defn persistence-subscriber
  [system session-id prompt request-id persisted]
  (fn [event]
    (let [payload (chat-util/event-payload event)]
      (cond
        (chat-util/same-event-type? event :message-start)
        (swap! persisted dissoc :thinking)

        (and (chat-util/same-event-type? event :message-update)
             (string? (:thinking-delta payload))
             (not= "" (:thinking-delta payload)))
        (swap! persisted update :thinking (fnil str "") (:thinking-delta payload))

        (and session-id
             (chat-util/same-event-type? event :message-update)
             (contains? #{:context-compacted "context-compacted"} (:kind payload)))
        (compaction/commit-compaction! (:store system) session-id (:compaction payload))

        (chat-util/same-event-type? event :message-end)
        (let [{:keys [role content final? tool-turn? audit?]} payload
              thinking (or (not-empty (:thinking @persisted))
                           (content-block-thinking (:content-blocks payload)))
              payload* (cond-> payload
                         (and thinking (= "assistant" role))
                         (assoc :metadata (assoc (or (:metadata payload) {})
                                                 :thinking thinking)))]
          (cond
            (and (= "assistant" role) final?)
            (let [message (history/persist-completion! system
                                                       session-id
                                                       prompt
                                                       content
                                                       request-id
                                                       (history/message-extra payload* request-id))]
              (swap! persisted dissoc :thinking)
              (swap! persisted assoc :assistant-message message))

            (and session-id (= "assistant" role) (or audit? tool-turn?))
            (do
              (history/append-message-record! system session-id "assistant" content (history/message-extra payload* request-id))
              (swap! persisted dissoc :thinking))

            (and session-id (= "tool" role) tool-turn?)
            (history/append-message-record! system session-id "tool" content (history/message-extra payload* request-id))))))))

(defn- append-delta! [service session-id request-id field value]
  (locking (:manager-lock service)
    (let [active (get-in @(:session-runtimes service) [session-id :active])
          streams (:streaming-state service)
          owner (or (:request-id active) (get-in @streams [session-id :request-id]))]
      (when (and (not (service/stopping? service))
                 (not (cancel/cancelled? active))
                 (or (nil? owner) (= owner request-id)))
        (when session-id
          (swap! streams update session-id
                 (fn [state]
                   (update (assoc state :request-id request-id) field (fnil str "") value))))
        true))))

(defn streaming-subscriber [system session-id on-delta]
  (fn [{:keys [request-id] :as event}]
    (let [{:keys [delta thinking-delta final? tool-turn?]} (chat-util/event-payload event)]
      (case (chat-util/canonical-event-type event)
        :message-update
        (let [service (service/require-service system)]
          (cond
            (and (string? delta) (seq delta))
            ;; The per-turn flusher orders callbacks. Never hold the global
            ;; admission lock while calling a potentially slow transport.
            (when (and (append-delta! service session-id request-id :content delta) on-delta)
              (on-delta delta))

            (and (string? thinking-delta) (seq thinking-delta))
            (append-delta! service session-id request-id :thinking thinking-delta)))

        :message-end
        (when (or final? tool-turn?)
          (service/clear-streaming! system session-id request-id))
        nil))))

(defn tool-call-subscriber
  [on-tool-call]
  (fn [event]
    (when (and on-tool-call
               (chat-util/same-event-type? event :tool-execution-end))
      (let [{:keys [tool-call receipt]} (chat-util/event-payload event)]
        (on-tool-call {:tool-call tool-call :receipt receipt})))))
