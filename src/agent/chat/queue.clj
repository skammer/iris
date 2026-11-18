(ns agent.chat.queue
  "Per-session chat turn queue. Serializes turns for each session, supports
   cancellation, emits queue/session status events, and runs queued prompts
   through agent.chat.turn."
  (:refer-clojure :exclude [run!])
  (:require
   [agent.chat.history :as history]
   [agent.chat.queue-state :as state]
   [agent.runtime.cancel :as cancel]
   [agent.logging :as logging]
   [agent.chat.loop-control :as loop-control]
   [agent.chat.service :as service]
   [agent.chat.turn :as turn]
   [agent.chat.util :as chat-util]
   [agent.loop :as loop-support]
   [agent.util :as util]))

(declare run! run-active-item!)

(defn- empty-queue []
  clojure.lang.PersistentQueue/EMPTY)

(defn- active-turn [item]
  (assoc item :started-at (util/now-str)))

(defn- enqueue-item [state item]
  (update (or state {:queue (empty-queue)})
          :queue
          (fnil conj (empty-queue))
          item))

(defn- settle-discarded-item! [system {:keys [queued-message request-id] :as item} outcome]
  (try
    (history/mark-queued-message-cancelled! system queued-message request-id)
    (catch Exception error
      (logging/log-error! :agent.chat/queued-message-cancel-failed error {:request-id request-id})))
  (service/settle-item! item outcome))

(defn- submit-active! [system {:keys [request-id opts] :as item}]
  (let [service (service/require-service system)
        session-id (:session-id opts)]
    (locking (:manager-lock service)
      (when (= request-id (get-in @(:session-runtimes service) [session-id :active :request-id]))
        (try
          (let [future (service/submit! service #(run-active-item! system item))]
            (swap! (:session-runtimes service) assoc-in [session-id :active :future] future))
          (catch Exception error
            (doseq [pending (cons item (get-in @(:session-runtimes service) [session-id :queue]))]
              (settle-discarded-item! system pending {:error error}))
            (swap! (:session-runtimes service) dissoc session-id)
            (service/emit-session-state! system session-id :error)
            (.notifyAll (:manager-lock service))))))))

(defn- start-next-queued! [system session-id request-id terminal-reason]
  (let [service (service/require-service system)
        {:keys [item cleared?]} (locking (:manager-lock service)
                                  (let [transition (state/advance @(:session-runtimes service)
                                                                  session-id request-id (service/stopping? service)
                                                                  active-turn)]
                                    (reset! (:session-runtimes service) (:runtimes transition))
                                    transition))]
    (cond
      item
      (do
        (service/emit-session-state! system session-id :drain)
        (submit-active! system item))

      cleared?
      (service/emit-session-state! system session-id terminal-reason))))

(defn- terminal-state-reason [result]
  (cond
    (:cancelled? result) :cancel
    (:error? result) :error
    :else :complete))

(defn- run-active-item! [system {:keys [opts request-id cancelled? queued-message] :as item}]
  (let [terminal-reason (volatile! :complete)
        activated? (volatile! false)]
    (try
      (let [outcome (try
                      (cancel/throw-if-cancelled! cancelled?)
                      (when-let [start! (:start! opts)]
                        (when-not (start!) (throw (cancel/cancelled-error))))
                      (let [activated-message (history/activate-queued-message! system item)]
                        (vreset! activated? true)
                        {:result (turn/run-turn! system
                                                 (cond-> (assoc opts :request-id request-id
                                                                     :cancellation-token cancelled?)
                                                   queued-message (assoc :persist-user? false
                                                                         :user-message activated-message)))})
                      (catch Throwable error
                        (if (or (cancel/cancelled? cancelled?) (= :chat-cancelled (:type (ex-data error))))
                          (try
                            (if @activated?
                              (history/append-message! system (:session-id opts) "assistant" service/stopped-content
                                                       {:metadata {:request-id request-id}})
                              (history/mark-queued-message-cancelled! system queued-message request-id))
                            {:result (service/stopped-result request-id)}
                            (catch Throwable persistence-error {:error persistence-error}))
                          {:error error})))
            {:keys [result error]} (service/settle-item! item outcome)]
        (vreset! terminal-reason (if error :error (terminal-state-reason result))))
      (finally
        (when-let [session-id (:session-id opts)]
          (start-next-queued! system session-id request-id @terminal-reason))))))

(defn- begin-managed-run! [system {:keys [opts request-id] :as item}]
  (let [service (service/require-service system)
        session-id (:session-id opts)]
    (when (state/full? @(:session-runtimes service) session-id (:limits service))
      (throw (ex-info "Chat queue is full" {:type :chat-overloaded :session-id session-id})))
    (if (get-in @(:session-runtimes service) [session-id :active])
      (let [queued-message (or (when (false? (:persist-user? opts))
                                 (:user-message opts))
                               (history/persist-queued-user-turn!
                                system session-id (:messages opts) request-id))
            queued-item (assoc item :queued-message queued-message)]
        (swap! (:session-runtimes service) update session-id enqueue-item queued-item)
        (try
          (chat-util/emit! system {:event-type :turn-queued
                                 :entity-type :session
                                 :entity-id session-id
                                 :request-id request-id
                                 :payload {:message-id (:id queued-message)
                                           :queued-count (get-in (service/session-state system session-id)
                                                                 [:queued-count])}})
          (catch Exception e
            (logging/log-error! :agent.chat/queue-notification-failed e {:session-id session-id})))
        (service/emit-session-state! system session-id :queued))
      (do
        (swap! (:session-runtimes service) assoc-in [session-id :active]
               (active-turn item))
        (service/emit-session-state! system session-id :start)
        (submit-active! system item)))))

(defn- await-result! [result]
  (let [{:keys [result error]} @result]
    (if error
      (throw error)
      result)))

(defn- cancel-queued! [system {:keys [request-id] :as item}]
  (settle-discarded-item! system item {:result (service/stopped-result request-id)}))

(defn cancel-session! [system session-id]
  (service/cancel-session! system session-id #(cancel-queued! system %)))

(defn cancel-request! [system session-id request-id]
  (service/cancel-request! system session-id request-id #(cancel-queued! system %)))

(defn with-admission! [system f]
  (service/with-admission! (service/require-service system) f))

(defn submit-turn!
  "Admit a turn synchronously and return a promise of its persisted outcome."
  [system {:keys [session-id] :as opts}]
  (with-admission!
    system
    (fn []
      (let [request-id (or (:request-id opts) (service/request-id))
            result (promise)
            item {:opts opts :request-id request-id :result result :cancelled? (atom false)}
            prompt (history/latest-user-prompt (:messages opts))]
        (cond
          (and (not (:loop-turn? opts)) (loop-support/control-command prompt))
          (service/settle-item! item {:result (loop-control/loop-command! system session-id prompt run! cancel-session!)})

          (and (not (:loop-turn? opts)) (loop-support/active? (get-in system [:chat-service :loop-state]) session-id))
          (service/settle-item! item {:result (loop-control/block-while-loop-active! system session-id prompt)})

          :else (begin-managed-run! system item))
        result))))

(defn run!
  "Run or queue a chat turn for `session-id`."
  [system {:keys [session-id] :as opts}]
  (if session-id
    (await-result! (submit-turn! system opts))
    (try
      (.get (with-admission! system #(service/submit! (service/require-service system)
                                                      (fn [] (turn/run-turn! system opts)))))
      (catch java.util.concurrent.ExecutionException error (throw (.getCause error))))))
