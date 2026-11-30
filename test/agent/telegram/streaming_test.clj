(ns agent.telegram.streaming-test
  (:require
   [agent.telegram.streaming :as streaming]
   [agent.telegram.test-support :refer [eventually]]
   [clojure.test :refer [deftest is]]))

(def ^:private make-scheduler #'streaming/make-flush-scheduler)

(defn- with-fast-scheduler* [flush-ms keepalive-ms f]
  (with-redefs-fn {#'streaming/stream-flush-ms flush-ms
                   #'streaming/draft-keepalive-ms keepalive-ms
                   #'streaming/scheduler-tick-ms 20}
    f))

(deftest first-request-flushes-on-worker
  (with-fast-scheduler* 200 100000
    (fn []
      (let [flushes (atom 0)
            {:keys [request! stop!]} (make-scheduler (Object.) (constantly true)
                                                     (fn [] #(swap! flushes inc)))]
        (try
          (request!)
          (is (eventually #(= 1 @flushes)) "first content reaches the worker")
          (finally (stop!)))))))

(deftest trailing-flush-fires-without-further-requests
  (with-fast-scheduler* 200 100000
    (fn []
      (let [flushes (atom 0)
            {:keys [request! stop!]} (make-scheduler (Object.) (constantly true)
                                                     (fn [] #(swap! flushes inc)))]
        (try
          (request!)
          (is (eventually #(= 1 @flushes)))
          (request!)
          (Thread/sleep 400)
          (is (= 2 @flushes)
              "pending content is delivered when the window closes, not on the next delta")
          (finally (stop!)))))))

(deftest steady-cadence-under-rapid-requests
  (with-fast-scheduler* 150 100000
    (fn []
      (let [flushes (atom 0)
            {:keys [request! stop!]} (make-scheduler (Object.) (constantly true)
                                                     (fn [] #(swap! flushes inc)))]
        (try
          (dotimes [_ 50]
            (request!)
            (Thread/sleep 10))
          (Thread/sleep 250)
          (is (<= 2 @flushes 7)
              "50 rapid requests over ~500ms collapse to the throttled cadence")
          (finally (stop!)))))))

(deftest keepalive-reflushes-unchanged-content
  (with-fast-scheduler* 50 300
    (fn []
      (let [flushes (atom 0)
            {:keys [request! stop!]} (make-scheduler (Object.) (constantly true)
                                                     (fn [] #(swap! flushes inc)))]
        (try
          (request!)
          (is (eventually #(= 1 @flushes)))
          (Thread/sleep 600)
          (is (>= @flushes 2)
              "silent gaps re-send the draft before the preview TTL")
          (finally (stop!)))))))

(deftest keepalive-skipped-without-content
  (with-fast-scheduler* 50 200
    (fn []
      (let [flushes (atom 0)
            {:keys [request! stop!]} (make-scheduler (Object.) (constantly false)
                                                     (fn [] #(swap! flushes inc)))]
        (try
          (request!)
          (Thread/sleep 500)
          (is (= 1 @flushes))
          (finally (stop!)))))))

(deftest stop-halts-worker
  (with-fast-scheduler* 50 150
    (fn []
      (let [flushes (atom 0)
            {:keys [request! stop!]} (make-scheduler (Object.) (constantly true)
                                                     (fn [] #(swap! flushes inc)))]
        (request!)
        (is (eventually #(= 1 @flushes)))
        (stop!)
        (Thread/sleep 400)
        (is (= 1 @flushes) "no trailing or keepalive flushes after stop")))))

(deftest reset-restores-immediate-flush
  (with-fast-scheduler* 100000 1000000
    (fn []
      (let [flushes (atom 0)
            {:keys [request! reset! stop!]} (make-scheduler (Object.) (constantly true)
                                                            (fn [] #(swap! flushes inc)))]
        (try
          (request!)
          (is (eventually #(= 1 @flushes)))
          (request!)
          (is (= 1 @flushes) "second request is inside the huge window")
          (reset!)
          (request!)
          (is (eventually #(= 2 @flushes)) "reset reopens the window for the next turn segment")
          (finally (stop!)))))))

(deftest slow-preview-does-not-hold-state-lock
  (with-fast-scheduler* 30 100000
    (fn []
      (let [lock (Object.)
            started (promise)
            release (promise)
            {:keys [request! reset! stop!]}
            (make-scheduler lock (constantly true)
                            (fn [] #(do (deliver started true) @release)))]
        (try
          (request!)
          (is (true? (deref started 1000 false)))
          (is (= :available (deref (future (locking lock (request!) (reset!) :available)) 300 nil)))
          (finally (deliver release true) (stop!)))))))

(deftest tool-draft-timeout-keeps-the-queued-rich-summary
  (with-fast-scheduler* 30 100000
    (fn []
      (let [failed (promise)
            summary (atom nil)
            safe! (fn [_ _ operation send!]
                    (try (send!)
                         (catch Exception e (deliver failed [operation (:type (ex-data e))]))))
            controls (streaming/build-tool-call-controls
                      safe! {} {:bot-token "test" :rich-messages? true}
                      {:enqueue-summary-fn #(reset! summary %)
                       :send-rich-message-draft-fn (fn [& _]
                                                    (throw (ex-info "timeout" {:type :telegram-transport-error})))}
                      100 {:draft-id (atom 1)})]
        (try
          ((:on-start! controls) {:tool-call-id "c1" :tool-name "telegram_send_document"})
          (is (= [:tool-call-draft :telegram-transport-error] (deref failed 1000 nil)))
          ((:on-end! controls) {:receipt {:tool-call-id "c1" :tool-name "telegram_send_document"
                                        :status :ok :result {:delivery-status :queued}}})
          ((:flush! controls))
          (is (re-find #"<details>" (:rich @summary)))
          (is (re-find #"Queued" (:rich @summary)))
          (finally ((:stop! controls))))))))
