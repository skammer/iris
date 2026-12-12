(ns agent.telegram.outbound
  "Durable Telegram sends with ordering per chat and topic."
  (:require [agent.persistence.sqlite.approval-waits :as waits]
            [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.telegram-outbox :as outbox]
            [agent.security :as security]
            [agent.telegram.api :as api])
  (:import (java.util.concurrent ConcurrentHashMap)))

(def ^:private bot-locks (ConcurrentHashMap.))
(def ^:private workers-per-bot 4)
(def ^:private idle-poll-ms 200)

(defn- wake! [signal all?]
  (locking signal
    (swap! signal inc)
    (if all? (.notifyAll signal) (.notify signal))))

(defn- await-work! [signal observed lifecycle]
  ;; Enqueue can race the empty SELECT. Check its generation under the same
  ;; monitor as notification, keeping a fallback poll for other processes.
  (locking signal
    (when (and (= :running @lifecycle) (= observed @signal))
      (.wait signal (long idle-poll-ms)))))

(defn delivery-id [context]
  (if (every? some? ((juxt :request-id :tool-step :tool-call-id) context))
    (security/sha256-hex (pr-str ((juxt :request-id :tool-step :tool-call-id) context)))
    (db/uuid-str)))

(defn enqueue! [store token {:keys [chat-id thread-id] :as route} id kind payload attachment]
  (let [bot-id (api/bot-id token)
        result (outbox/enqueue! store {:id id :bot-id bot-id :chat-id chat-id
                                       :thread-id thread-id :kind kind
                                       :payload (cond-> (assoc payload :forum? (:forum? route))
                                                  (:user-id route) (assoc :user-id (:user-id route))
                                                  (:session-id route) (assoc :session-id (:session-id route)))
                                       :attachment attachment})]
    (when (= :queued (:delivery-status result))
      (when-let [signal (:signal (.get bot-locks bot-id))]
        (wake! signal false)))
    result))

(defn- send-summary! [token chat-id {:keys [rich plain]}]
  (binding [api/*request-timeouts* {:socket-timeout 3000 :conn-timeout 2000}]
    (api/send-reply! token chat-id {:text (or rich plain) :rich? (some? rich)
                                   :legacy-text plain :legacy-plain? true})))

(defn- send! [store token {:keys [chat_id thread_id kind payload_json attachment]}]
  (let [chat-id (Long/parseLong chat_id)
        payload (db/parse-json-string payload_json)]
    (binding [api/*destination* (api/destination store chat-id (when (pos? thread_id) thread_id) (:forum? payload))]
      (case kind
        "reply" (api/send-reply! token chat-id payload)
        "question" (api/request! token "sendMessage" {:chat_id chat-id :text (:text payload)
                                                      :reply_markup (:markup payload)
                                                      :link_preview_options {:is_disabled true}})
        "approval" (let [legacy! #(api/send-html-message-with-reply-markup!
                                   token chat-id (:text payload) (:markup payload))
                         sent (if-let [rich (:rich payload)]
                                (api/deliver-rich-chunks! [rich]
                                                          (fn [_ chunk] (api/send-rich-message! token chat-id chunk))
                                                          (fn [_ _ _] (legacy!)))
                                (legacy!))
                         messages (flatten [sent])]
                     (waits/remember-card! store (:approval-id payload) (:message_id (first messages)))
                     messages)
        "summary" (send-summary! token chat-id payload)
        "photo" (api/send-photo! token chat-id (:photo payload) (:caption payload))
        "document" (if attachment
                     (api/send-document-bytes! token chat-id attachment (:filename payload) (:caption payload))
                     (api/send-document! token chat-id (:document payload) (:caption payload)))))))

(defn- delivery-outcome [store token {:keys [progress_json allowed? chat_id payload_json] :as job}]
  (let [completed (volatile! [])
        payload (db/parse-json-string payload_json)]
    (try
      (if (and allowed? (not (allowed? (parse-long chat_id) (:thread_id job) payload)))
        {:state :failed :error-type :telegram-access-revoked}
        (binding [api/*send-progress* {:previous (vec (db/parse-json-string progress_json)) :completed completed}]
          (let [sent (send! store token job)]
            {:state :sent :message-ids (into [] (keep :message_id) (if (map? sent) [sent] sent))})))
      (catch Exception error
        (let [{:keys [type status body]} (ex-data error)
              delay (get-in body [:parameters :retry_after])]
          (if (and (= :telegram-api-error type) (= 429 status))
            {:state :queued :progress @completed
             :retry-at (+ (System/currentTimeMillis) (* 1000 (if (pos-int? delay) delay 1)))}
            {:state (if (and (= :telegram-api-error type) (integer? status) (<= 400 status 499))
                      :failed
                      :unknown)
             :error-type (or type :telegram-delivery-error)}))))))

(defn- report! [event-sink event-type entity-id payload]
  (when event-sink
    (try
      (event-sink {:event-type event-type :entity-type :telegram_delivery
                   :entity-id entity-id :payload payload})
      (catch InterruptedException error (throw error))
      (catch Exception _ nil))))

(defn- settle! [store db-lock lifecycle id {:keys [state] :as outcome}]
  (loop []
    (let [settled? (try
                     (locking db-lock
                       (if (= :queued state)
                         (outbox/retry! store id outcome)
                         (outbox/settle! store id state outcome)))
                     true
                     (catch java.sql.SQLException _ false))]
      (if (or settled? (= :stopped @lifecycle))
        settled?
        (do (Thread/sleep 1000) (recur))))))

(defn- work! [store token bot-id db-lock lifecycle event-sink signal allowed?]
  (loop []
    (when (not= :stopped @lifecycle)
      (let [observed @signal
            continue? (try
                        (if-let [{:keys [id] :as job} (locking db-lock
                                                        (when (not= :stopped @lifecycle)
                                                          (outbox/claim! store bot-id)))]
                          (let [outcome (delivery-outcome store token (assoc job :allowed? allowed?))]
                            (when (settle! store db-lock lifecycle id outcome)
                              (report! event-sink (if (= :queued (:state outcome))
                                                    :telegram.delivery.deferred
                                                    :telegram.delivery.settled)
                                       id (dissoc outcome :progress)))
                            true)
                          (when (= :running @lifecycle)
                            (await-work! signal observed lifecycle)
                            true))
                        (catch InterruptedException error (throw error))
                        (catch Exception _
                          (report! event-sink :telegram.delivery.worker-failed bot-id {:error-type :outbox-worker-failed})
                          (Thread/sleep 1000)
                          true))]
        (when continue? (recur))))))

(defn start! [store token event-sink & [allowed?]]
  (let [lifecycle (atom :running)
        bot-id (api/bot-id token)
        ;; Share one SQLite connection slot across the delivery workers.
        db-lock (Object.)
        {:keys [owner signal]} (.computeIfAbsent bot-locks bot-id
                                                 (reify java.util.function.Function
                                                   (apply [_ _] {:owner (Object.) :signal (atom 0)})))
        worker (future
                 (locking owner
                   (when (not= :stopped @lifecycle)
                     (outbox/mark-interrupted-unknown! store bot-id)
                     (let [workers (mapv (fn [_] (future (work! store token bot-id db-lock lifecycle event-sink signal allowed?)))
                                         (range workers-per-bot))]
                       (doseq [worker workers] @worker)))))]
    {:worker worker
     :drain! #(when (compare-and-set! lifecycle :running :draining)
                (wake! signal true)
                true)
     :stop! #(do (reset! lifecycle :stopped) (wake! signal true))}))
