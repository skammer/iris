(ns agent.runtime.cancel
  "Cancellation helpers shared by runtime loop and tool execution.")

(defn cancelled-error []
  (ex-info "Chat stopped" {:type :chat-cancelled}))

(defn cancellation-token [value]
  (if (map? value)
    (or (:cancellation-token value) (:cancelled? value))
    value))

(defn cancelled? [value]
  (let [token (cancellation-token value)]
    (cond
      (nil? token) false
      (instance? clojure.lang.IDeref token) (true? @token)
      (fn? token) (true? (token))
      :else (true? token))))

(defn throw-if-cancelled! [value]
  (when (cancelled? value)
    (throw (cancelled-error))))

(defn sleep!
  "Wait for a retry deadline, checking for cancellation while asleep."
  [token delay-ms]
  (if-not token
    (Thread/sleep (long delay-ms))
    (let [deadline (+ (System/nanoTime) (* 1000000 (long delay-ms)))]
      (loop []
        (throw-if-cancelled! token)
        (let [remaining (- deadline (System/nanoTime))]
          (when (pos? remaining)
            (Thread/sleep (long (min 25 (quot (+ remaining 999999) 1000000))))
            (recur)))))))

(defn with-cancel-action
  "Run an owned cancel action when a blocking operation is cancelled."
  [token abort! f]
  (if-not token
    (f)
    (do
      (throw-if-cancelled! token)
      (let [watcher (future
                      (loop []
                        (if (cancelled? token)
                          (abort!)
                          (do (Thread/sleep 20) (recur)))))]
        (try
          (throw-if-cancelled! token)
          (let [result (f)]
            (throw-if-cancelled! token)
            result)
          (catch Exception e
            (throw-if-cancelled! token)
            (throw e))
          (finally
            (future-cancel watcher)))))))
