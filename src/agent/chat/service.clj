(ns agent.chat.service
  "Chat service state. Holds active tasks, session status, streaming buffers,
   cancellation tokens, and helpers that emit state changes for UI/API clients."
  (:require
   [agent.chat.util :as chat-util]
   [agent.chat.queue-state :as queue-state]
   [agent.config :as config]
   [agent.logging :as logging]
   [agent.loop :as loop-support]
   [agent.persistence.sqlite.requests :as requests]
   [agent.runtime.messages :as runtime-messages])
  (:import
   (java.util UUID)
   (java.util.concurrent Callable Executors Future LinkedBlockingQueue ThreadPoolExecutor ThreadFactory TimeUnit RejectedExecutionException)
   (java.util.concurrent.atomic AtomicLong)))

(def stopped-content runtime-messages/stopped-content)

(defn request-id []
  (str (UUID/randomUUID)))

(defn- daemon-thread-factory [prefix]
  (let [counter (AtomicLong. 0)]
    (reify ThreadFactory
      (newThread [_ runnable]
        (doto (Thread. runnable (str prefix "-" (.incrementAndGet counter)))
          (.setDaemon true))))))

(def default-limits
  {:max-concurrent-turns 16 :max-active-sessions 64
   :max-queued-per-session 32 :max-pending-turns 256})

(defn- bounded-executor [threads capacity prefix manager-lock pending-workers]
  (proxy [ThreadPoolExecutor] [threads threads 0 TimeUnit/MILLISECONDS
                              (LinkedBlockingQueue. capacity) (daemon-thread-factory prefix)]
    (afterExecute [_ _]
      (locking manager-lock
        (swap! pending-workers dec)
        (.notifyAll manager-lock)))))

(defn create-service
  ([] (create-service {}))
  ([opts]
   (let [limits (merge default-limits (select-keys opts (keys default-limits)))
         manager-lock (Object.)
         pending-workers (atom 0)]
     (doseq [[k v] limits]
       (when-not (and (integer? v) (pos? v))
         (throw (ex-info "Chat limits must be positive integers" {:type :validation-failed :key k :value v}))))
     {:board-scheduler (Executors/newSingleThreadScheduledExecutor (daemon-thread-factory "iris-board"))
      :stream-flush-scheduler (Executors/newSingleThreadScheduledExecutor
                               (daemon-thread-factory "iris-chat-stream-flush"))
      :turn-executor (bounded-executor (:max-concurrent-turns limits) (:max-pending-turns limits)
                                      "iris-chat-turn" manager-lock pending-workers)
      :title-executor (bounded-executor 1 32 "iris-chat-title" manager-lock pending-workers)
      :loop-executor (bounded-executor 4 16 "iris-chat-loop" manager-lock pending-workers)
      :limits limits
      :loop-state (loop-support/create-service)
      :doom-loop-hits (atom {})
      :streaming-state (atom {})
      :session-runtimes (atom {})
      :loop-workers (atom {})
      :stopping? (atom false)
      :accepting? (atom true)
      :pending-workers pending-workers
      :request-owner (requests/new-owner)
      :manager-lock manager-lock})))

(defn require-service [system]
  (or (:chat-service system)
      (throw (ex-info "chat-service missing from system"
                      {:type :chat-service-missing}))))

(defn stopping? [service]
  (true? @(:stopping? service)))

(defn ensure-running! [service]
  (when (stopping? service)
    (throw (ex-info "chat-service stopped" {:type :chat-service-stopped})))
  service)

(defn with-admission! [service f]
  (locking (:manager-lock service)
    (ensure-running! service)
    (when-not @(:accepting? service)
      (throw (ex-info "Chat is draining for a runtime reload" {:type :chat-draining})))
    (f)))

(defn with-session-mutation! [system session-id f]
  (if-let [service (:chat-service system)]
    (with-admission!
      service
      (fn []
        (when (or (get @(:session-runtimes service) session-id)
                  (requests/session-pending? (:store system) session-id))
          (throw (ex-info "Session has an active or queued request"
                          {:type :session-busy :session-id session-id})))
        (f)))
    (f)))

(defn set-admission! [service accepting?]
  (when-let [lock (:manager-lock service)]
    (locking lock
      (reset! (:accepting? service) accepting?))))

(defn await-drained! [service timeout-ms]
  (if-let [lock (:manager-lock service)]
    (let [deadline (+ (System/nanoTime) (* 1000000 timeout-ms))]
      (locking lock
        (loop []
          (cond
            (stopping? service) false
            (and (empty? @(:session-runtimes service)) (zero? @(:pending-workers service))) true
            :else (let [remaining-ms (quot (- deadline (System/nanoTime)) 1000000)]
                    (if (pos? remaining-ms)
                      (do (.wait lock remaining-ms) (recur))
                      false))))))
    true))

(defn stopped-result
  ([]
   (stopped-result nil))
  ([request-id]
   (cond-> {:content stopped-content
            :stop-reason :cancelled
            :cancelled? true}
     request-id (assoc :request-id request-id))))

(defn settle-item! [{:keys [opts result persist-outcome! request-id]} outcome]
  (let [settled (try
                  (when persist-outcome! (persist-outcome! outcome))
                  (when-let [settle! (:settle! opts)]
                    (try
                      (settle! outcome)
                      (catch Exception error
                        (logging/log-error! :agent.chat/adapter-settlement-failed error {:request-id request-id}))))
                  outcome
                  (catch Throwable error {:error error}))]
    (when result (deliver result settled))
    settled))

(defn deliver-stopped! [{:keys [request-id] :as item}]
  (settle-item! item {:result (stopped-result request-id)}))

(defn- submit-worker! [service executor f]
  (locking (:manager-lock service)
    (ensure-running! service)
    (let [task (bound-fn [] (f))]
      (swap! (:pending-workers service) inc)
      (try
        (.submit ^ThreadPoolExecutor executor
                 ^Callable (reify Callable (call [_] (task))))
        (catch RejectedExecutionException e
          (swap! (:pending-workers service) dec)
          (throw (ex-info "Chat executor is full or stopped" {:type :chat-overloaded} e)))))))

(defn submit! [service f]
  (submit-worker! service (:turn-executor service) f))

(defn submit-loop! [service f]
  (with-admission! service #(submit-worker! service (:loop-executor service) f)))

(defn submit-title! [service f]
  ;; Title generation is optional. A later turn retries if the title is still blank.
  (try
    (with-admission! service #(submit-worker! service (:title-executor service) f))
    (catch clojure.lang.ExceptionInfo error
      (when-not (#{:chat-overloaded :chat-service-stopped :chat-draining} (:type (ex-data error)))
        (throw error)))))

(defn- interrupt-pending! [executor]
  (let [pending (.shutdownNow executor)]
    (doseq [^Future task pending]
      (.cancel task true))
    pending))

(defn- executors [service]
  ((juxt :turn-executor :loop-executor :title-executor :stream-flush-scheduler :board-scheduler) service))

(defn await-termination! [service]
  (doseq [executor (executors service)]
    (while (not (.awaitTermination executor 1 TimeUnit/SECONDS)))))

(defn stop!
  [service]
  (if service
    (let [{:keys [active queued workers]} (locking (:manager-lock service)
                                            (reset! (:stopping? service) true)
                                            (.notifyAll (:manager-lock service))
                                            (reset! (get-in service [:loop-state :states]) {})
                                            (let [runtimes @(:session-runtimes service)
                                                  workers (vals @(:loop-workers service))]
                                              (reset! (:session-runtimes service) {})
                                              (reset! (:loop-workers service) {})
                                              (reset! (:streaming-state service) {})
                                              {:active (keep :active (vals runtimes))
                                               :queued (mapcat #(seq (:queue %)) (vals runtimes))
                                               :workers workers}))]
      (doseq [{:keys [cancelled? future] :as item} active]
        (when cancelled? (reset! cancelled? true))
        (when-not (or future (:approval? item)) (deliver-stopped! item)))
      (doseq [item queued]
        (deliver-stopped! item))
      (doseq [worker workers]
        (.cancel worker true))
      (.shutdownNow (:board-scheduler service))
      (interrupt-pending! (:loop-executor service))
      (interrupt-pending! (:title-executor service))
      (when-let [scheduler (:stream-flush-scheduler service)]
        (.shutdown scheduler)
        (when-not (.awaitTermination scheduler 1 TimeUnit/SECONDS)
          (interrupt-pending! scheduler)))
      (when-let [executor (:turn-executor service)]
        (.shutdown executor)
        (when-not (.awaitTermination executor 1 TimeUnit/SECONDS)
          (let [discarded (set (interrupt-pending! executor))]
            (doseq [item active :when (contains? discarded (:future item))]
              (deliver-stopped! item)))
          (.awaitTermination executor 1 TimeUnit/SECONDS)))
      (.awaitTermination (:loop-executor service) 1 TimeUnit/SECONDS)
      (.awaitTermination (:title-executor service) 1 TimeUnit/SECONDS)
      (cond-> {:stopped true}
        (not-every? #(.isTerminated %) (executors service))
        (assoc :settled? false)))
    {:stopped false}))

(defn health-check
  [service]
  (if service
    (let [runtimes @(:session-runtimes service)]
      {:healthy true
       :active-session-count (count (filter :active (vals runtimes)))
       :queued-count (reduce + (map #(count (:queue %)) (vals runtimes)))
       :loop-worker-count (count @(:loop-workers service))
       :streaming-session-count (count @(:streaming-state service))})
    {:healthy false
     :reason "chat-service missing"}))

(defn active-llm
  [system]
  (config/active-provider-config (get-in system [:config :llm])))

(defn session-state
  [system session-id]
  (let [service (:chat-service system)
        {:keys [active queue]} (some-> service :session-runtimes deref
                                       (get session-id))
        llm (when system (active-llm system))
        loop-state (loop-support/active-state (get-in system [:chat-service :loop-state]) session-id)
        streaming (some-> service :streaming-state deref (get session-id))]
    (cond-> {:working? (boolean active)
             :queued-count (count queue)
             :active-provider (some-> (:provider llm) name)
             :active-model (:model llm)}
      active (assoc :active-request-id (:request-id active)
                    :active-started-at (:started-at active))
      (some-> active :cancelled? deref) (assoc :stop-requested? true)
      streaming (assoc :streaming? true)
      loop-state (assoc :loop-active? true
                        :loop-label (loop-support/iteration-label loop-state)
                        :loop-plan (:plan-file loop-state)))))

(defn- state-event-payload [state reason]
  {:working (boolean (:working? state))
   :stop-requested? (boolean (:stop-requested? state))
   :queued-count (:queued-count state 0)
   :active-provider (:active-provider state)
   :active-model (:active-model state)
   :active-request-id (:active-request-id state)
   :active-started-at (:active-started-at state)
   :reason (name reason)})

(defn emit-session-state! [system session-id reason]
  (when (and system session-id)
    (try
      (chat-util/emit! system {:event-type :session-state-changed
                             :entity-type :session
                             :entity-id session-id
                             :payload (state-event-payload (session-state system session-id)
                                                           reason)})
      (catch Exception e
        (logging/log-error! :agent.chat/session-notification-failed e {:session-id session-id})))))

(defn with-approved-tool!
  "Reserve the session while a parked call runs outside the turn executor."
  [system session-id approval-id token f]
  (if-let [service (:chat-service system)]
    (let [active {:request-id (str "approved-tool:" approval-id) :approval? true
                  :started-at (str (java.time.Instant/now)) :cancelled? token}]
      (with-session-mutation!
        system session-id
        #(swap! (:session-runtimes service) assoc session-id {:active active}))
      (try
        (emit-session-state! system session-id :start)
        (f)
        (finally
          (locking (:manager-lock service)
            (when (= active (get-in @(:session-runtimes service) [session-id :active]))
              (swap! (:session-runtimes service) dissoc session-id))
            (.notifyAll (:manager-lock service)))
          (emit-session-state! system session-id :complete))))
    (f)))

(defn- cancel-items!
  [system session-id request-id cancel-queued!]
  (let [result {:session-id session-id :cancelled-active? false :cleared-queued-count 0}]
    (if-let [service (:chat-service system)]
      (locking (:manager-lock service)
        (let [runtimes @(:session-runtimes service)
              {:keys [active queued runtimes]} (if request-id
                                                (queue-state/cancel-request runtimes session-id request-id)
                                                (queue-state/cancel runtimes session-id))]
          (when-let [token (:cancelled? active)] (reset! token true))
          (reset! (:session-runtimes service) runtimes)
          (when (or active (nil? request-id))
            (swap! (:streaming-state service) dissoc session-id))
          (when-not request-id
            (when-let [worker (get @(:loop-workers service) session-id)]
              (.cancel worker true)
              (swap! (:loop-workers service) dissoc session-id)))
          (doseq [item queued]
            (cancel-queued! item))
          (when (or active (seq queued))
            (emit-session-state! system session-id (if active :cancel-requested :cancel)))
          (.notifyAll (:manager-lock service))
          (assoc result :cancelled-active? (boolean active) :cleared-queued-count (count queued))))
      result)))

(defn cancel-session!
  ([system session-id]
   (cancel-session! system session-id deliver-stopped!))
  ([system session-id cancel-queued!]
   (cancel-items! system session-id nil cancel-queued!)))

(defn cancel-request! [system session-id request-id cancel-queued!]
  (cancel-items! system session-id request-id cancel-queued!))

(defn streaming-state
  "Returns in-progress assistant text/thinking accumulated for `session-id`."
  [system session-id]
  (when session-id
    (let [value (some-> system :chat-service :streaming-state deref (get session-id))]
      (when (map? value)
        (select-keys value [:content :thinking])))))

(defn clear-streaming!
  ([system session-id] (clear-streaming! system session-id nil))
  ([system session-id request-id]
   (when session-id
     (when-let [state (some-> system :chat-service :streaming-state)]
       (swap! state (fn [states]
                      (if (or (nil? request-id) (= request-id (get-in states [session-id :request-id])))
                        (dissoc states session-id) states)))))))
