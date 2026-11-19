(ns agent.telegram.transport
  (:require [agent.persistence.sqlite.telegram-inbox :as inbox])
  (:import (java.nio.channels FileChannel OverlappingFileLockException)
           (java.nio.file Path StandardOpenOption)
           (java.time Instant)))

(defn acquire-poller! [bot-id]
  (let [path (Path/of (System/getProperty "java.io.tmpdir")
                     (into-array String [(str "iris-telegram-" bot-id ".lock")]))
        channel (FileChannel/open path (into-array StandardOpenOption
                                                   [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (try
      (if-let [lease (try (.tryLock channel) (catch OverlappingFileLockException _ nil))]
        (fn [] (try (.release lease) (finally (.close channel))))
        (do (.close channel) nil))
      (catch Exception e
        (.close channel)
        (throw e)))))

(defn retry-delay-ms [backoff-ms error]
  (let [data (ex-data error)
        retry-after (get-in data [:body :parameters :retry_after])]
    (max backoff-ms
         (if (pos-int? retry-after) (* 1000 (long retry-after)) 0)
         (if (#{401 404 409} (:status data)) 30000 0))))

(def ^:private cursor-max-age-seconds (* 6 24 60 60))

(defn poll!
  [{:keys [store source running? last-offset status fetch! poll-options accept! report!]}]
  (loop [backoff-ms 1000]
    (when @running?
      (let [operation (volatile! :get-updates)
            error (try
                    (let [now (Instant/now)
                          cutoff (.minusSeconds now cursor-max-age-seconds)]
                      (when-let [cursor-at (:cursor-at @status)]
                        (when (.isBefore ^Instant cursor-at cutoff)
                          (inbox/clear-stale-offset! store source (str cutoff))
                          (reset! last-offset nil)
                          (swap! status dissoc :cursor-at)))
                      (swap! status assoc :state :polling :poll-started-at now)
                      (let [updates (fetch! (assoc poll-options :offset @last-offset))]
                        (when @running?
                          (vreset! operation :enqueue-updates)
                          (when-let [offset (accept! updates)]
                            (reset! last-offset offset)
                            (swap! status assoc :cursor-at (Instant/now)))
                          (swap! status dissoc :last-error :retry-at)
                          (swap! status assoc :last-success-at (Instant/now))
                          (when (empty? updates) (Thread/sleep 10)))))
                    nil
                    (catch InterruptedException e (throw e))
                    (catch Exception e e))]
        (if error
          (let [delay-ms (retry-delay-ms backoff-ms error)
                data (ex-data error)]
            (when @running?
              (swap! status assoc :state :backoff
                     :retry-at (.plusMillis (Instant/now) delay-ms)
                     :last-error (merge (select-keys data [:type :status]) {:operation @operation}))
              (report! @operation delay-ms error)
              (Thread/sleep delay-ms))
            (recur (min 30000 (* 2 backoff-ms))))
          (recur 1000))))))

(def ^:private retryable
  #{:chat-draining :chat-service-stopped :chat-overloaded :session-busy :request-in-progress})

(defn- run-batch!
  [store source updates cancelled? process! report!]
  (let [error (try
                (process! updates)
                nil
                (catch InterruptedException e (throw e))
                (catch Exception e e))
        type (some-> error ex-data :type)]
    (when-not @cancelled?
      (if (or (instance? java.sql.SQLException error) (retryable type))
        (do (report! :retry-update 1000 error)
            (Thread/sleep 1000))
        (do (inbox/finish! store source updates (when error (or type :handler-error)))
            (when error (report! :process-update nil error)))))))

(defn- launch! [workers key f]
  (let [registered (promise)
        done (promise)
        cancelled? (atom false)
        worker (future
                 @registered
                 (try
                   (f cancelled?)
                   (finally
                     (deliver done true)
                     (swap! workers dissoc key))))]
    (swap! workers assoc key {:future worker :done done :cancelled? cancelled?})
    (deliver registered true)))

(defn dispatch!
  [{:keys [store source running? workers status process! report!]}]
  (while @running?
    (try
      (let [busy (keys @workers)
            active-controls (count (filter #(.startsWith ^String % "!") busy))
            active-regular (- (count busy) active-controls)]
        ;; Keep slots for STOP even if all conversation workers are busy.
        (doseq [[control? available] [[true (- 2 active-controls)] [false (- 8 active-regular)]]
                :when (pos? available)
                :let [remaining (volatile! available)]
                head (inbox/heads store source busy control? (+ available 16))
                :while (and @running? (pos? @remaining))]
          (when-let [updates (inbox/batch! store source head (Instant/now))]
            (vswap! remaining dec)
            (launch! workers (:partition_key head)
                     #(try
                        (run-batch! store source updates % (partial process! %) report!)
                        (catch InterruptedException e (throw e))
                        (catch Exception e
                          (report! :finish-update 1000 e)
                          (Thread/sleep 1000)))))))
      (when (:dispatcher-error @status) (swap! status dissoc :dispatcher-error))
      (Thread/sleep 100)
      (catch InterruptedException e (throw e))
      (catch Exception e
        (swap! status assoc :dispatcher-error (or (:type (ex-data e)) :dispatch-failed))
        (report! :dispatch-updates 1000 e)
        (Thread/sleep 1000)))))
