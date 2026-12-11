(ns agent.chat.streaming
  "Streaming delta coalescing for the chat loop. The flusher batches rapid
  message-update deltas into one event per flush interval and passes all other
  events straight through."
  (:require
   [agent.chat.util :as chat-util]
   [agent.util :as util])
  (:import
   (java.util.concurrent RejectedExecutionException ScheduledExecutorService TimeUnit)))

(def stream-flush-interval-ms 50)

(defn- delta-field [event]
  (let [payload (chat-util/event-payload event)]
    (when (chat-util/same-event-type? event :message-update)
      (cond
        (and (string? (:delta payload)) (not= "" (:delta payload))) :delta
        (and (string? (:thinking-delta payload)) (not= "" (:thinking-delta payload))) :thinking-delta))))

(defn- buffered-delta-event [event field text]
  (-> event
      (assoc :payload (assoc (chat-util/event-payload event) field text))
      (assoc :timestamp (util/now-str))))

(defn- fallback-schedule! [flush!]
  (future
    (Thread/sleep stream-flush-interval-ms)
    (flush!)))

(defn- schedule-flush! [scheduler flush!]
  (if (and scheduler
           (not (.isShutdown ^ScheduledExecutorService scheduler)))
    (try
      (.schedule ^ScheduledExecutorService scheduler
                 ^Runnable flush!
                 (long stream-flush-interval-ms)
                 TimeUnit/MILLISECONDS)
      (catch RejectedExecutionException _
        (fallback-schedule! flush!)))
    (fallback-schedule! flush!)))

(defn stream-delta-flusher
  "Publish the first content delta of each message immediately. Batch the rest
   by kind. Drain and publish under one per-turn lock so completion cannot pass
   a delta already in flight."
  ([emit-event!] (stream-delta-flusher emit-event! nil))
  ([emit-event! scheduler]
   (let [lock (Object.)
         started? (volatile! false)
         pending (volatile! nil)
         flush! (fn []
                  (when-let [{:keys [event field text]} @pending]
                    (vreset! pending nil)
                    (emit-event! (buffered-delta-event event field text))))]
     {:flush! #(locking lock (flush!))
      :emit! (fn [event]
               (locking lock
                 (let [field (delta-field event)]
                   (when (not= field (:field @pending)) (flush!))
                   (cond
                     (nil? field)
                     (do
                       (when (chat-util/same-event-type? event :message-start)
                         (vreset! started? false))
                       (emit-event! event))

                     (and (= :delta field) (not @started?))
                     (do (vreset! started? true) (emit-event! event))

                     :else
                     (let [value (get (chat-util/event-payload event) field)]
                       (if @pending
                         (vswap! pending #(assoc % :event event :text (str (:text %) value)))
                         (let [timer (Object.)]
                           (vreset! pending {:event event :field field :text value :timer timer})
                           (schedule-flush! scheduler
                                            #(locking lock
                                               (when (identical? timer (:timer @pending))
                                                 (flush!)))))))))))})))
