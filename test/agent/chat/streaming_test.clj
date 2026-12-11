(ns agent.chat.streaming-test
  (:require
   [agent.chat.service :as service]
   [agent.chat.streaming :as streaming]
   [agent.chat.subscribers :as subscribers]
   [clojure.test :refer [deftest is]])
  (:import
   (java.util.concurrent Executors)))

(defn- eventually
  [pred]
  (loop [remaining 20]
    (if (pred)
      true
      (when (pos? remaining)
        (Thread/sleep 25)
        (recur (dec remaining))))))

(deftest stream-delta-flusher-uses-scheduler-test
  (let [events (atom [])
        scheduler (Executors/newSingleThreadScheduledExecutor)
        flusher (streaming/stream-delta-flusher #(swap! events conj %) scheduler)
        event {:event-type :message-update
               :payload {:delta "a"}}]
    (try
      ((:emit! flusher) (assoc-in event [:payload :delta] "first"))
      (is (= ["first"] (mapv #(get-in % [:payload :delta]) @events)))
      ((:emit! flusher) event)
      ((:emit! flusher) (assoc-in event [:payload :delta] "b"))
      (is (eventually #(= 2 (count @events))))
      (is (= "ab" (get-in @events [1 :payload :delta])))
      (finally
        (.shutdownNow scheduler)))))

(deftest stream-delta-flusher-falls-back-when-scheduler-stopped-test
  (let [events (atom [])
        scheduler (Executors/newSingleThreadScheduledExecutor)
        flusher (streaming/stream-delta-flusher #(swap! events conj %) scheduler)
        event {:event-type :message-update
               :payload {:delta "a"}}]
    (.shutdownNow scheduler)
    ((:emit! flusher) (assoc-in event [:payload :delta] "first"))
    (is (= ["first"] (mapv #(get-in % [:payload :delta]) @events)))
    ((:emit! flusher) event)
    ((:emit! flusher) (assoc-in event [:payload :delta] "b"))
    (is (eventually #(= 2 (count @events))))
    (is (= "ab" (get-in @events [1 :payload :delta])))))

(deftest stream-delta-flusher-coalesces-thinking-separately-test
  (let [events (atom [])
        scheduler (Executors/newSingleThreadScheduledExecutor)
        flusher (streaming/stream-delta-flusher #(swap! events conj %) scheduler)
        thinking {:event-type :message-update
                  :payload {:thinking-delta "a"}}
        content {:event-type :message-update
                 :payload {:delta "c"}}]
    (try
      ((:emit! flusher) thinking)
      ((:emit! flusher) (assoc-in thinking [:payload :thinking-delta] "b"))
      ((:emit! flusher) content)
      ((:flush! flusher))
      (is (= ["ab" nil]
             (mapv #(get-in % [:payload :thinking-delta]) @events)))
      (is (= [nil "c"]
             (mapv #(get-in % [:payload :delta]) @events)))
      (finally
        (.shutdownNow scheduler)))))

(deftest stream-delta-flusher-finishes-after-in-flight-delta-test
  (let [events (atom [])
        tail-entered (promise)
        release-tail (promise)
        terminal-started (promise)
        scheduler (Executors/newSingleThreadScheduledExecutor)
        prefix "Проверенные и стабильные вариан"
        suffix "ты - Qwen3, GigaEmbeddings, BGE-M3, e5."
        flusher (streaming/stream-delta-flusher
                 (fn [event]
                   (when (= suffix (get-in event [:payload :delta]))
                     (deliver tail-entered true)
                     (deref release-tail 5000 nil))
                   (swap! events conj event))
                 scheduler)
        terminal (atom nil)]
    (try
      ((:emit! flusher) {:event-type :message-update :payload {:delta prefix}})
      ((:flush! flusher))
      ((:emit! flusher) {:event-type :message-update :payload {:delta suffix}})
      (is (deref tail-entered 2000 false))
      (reset! terminal
              (future
                (deliver terminal-started true)
                ((:emit! flusher) {:event-type :message-end
                                  :payload {:final? true :content (str prefix suffix)}})
                ((:emit! flusher) {:event-type :agent-end
                                  :payload {:stop-reason :completed}})
                :finished))
      (is (deref terminal-started 2000 false))
      (is (= :waiting (deref @terminal 100 :waiting))
          "completion must wait for a delta already being published")
      (deliver release-tail true)
      (is (= :finished (deref @terminal 2000 :timeout)))
      (is (eventually #(= 4 (count @events))))
      (is (= [:message-update :message-update :message-end :agent-end]
             (mapv :event-type @events)))
      (is (= (str prefix suffix)
             (apply str (keep #(get-in % [:payload :delta])
                              (take-while #(not= :message-end (:event-type %)) @events)))))
      (finally
        (deliver release-tail true)
        (when-let [task @terminal] (deref task 2000 nil))
        (.shutdownNow scheduler)))))

(deftest first-content-follows-thinking-and-resets-for-each-message
  (let [events (atom [])
        emit! (:emit! (streaming/stream-delta-flusher #(swap! events conj %)))
        thinking {:event-type :message-update :payload {:thinking-delta "why"}}
        start {:event-type :message-start}
        content {:event-type :message-update :payload {:delta "answer"}}]
    (doseq [event [start thinking content start content]] (emit! event))
    (is (= [start thinking content start content] (mapv #(dissoc % :timestamp) @events)))))

(deftest callback-does-not-lock-other-chats-or-revive-cancelled-streams
  (let [svc (service/create-service)
        system {:chat-service svc :event-sink identity}
        token (atom false)
        calls (atom [])
        accept (subscribers/streaming-subscriber
                system "a" #(swap! calls conj [% (Thread/holdsLock (:manager-lock svc))]))
        event {:event-type :message-update :request-id "r" :payload {:delta "a"}}]
    (try
      (reset! (:session-runtimes svc) {"a" {:active {:request-id "r" :cancelled? token}}})
      (accept event)
      (is (= {:content "a"} (service/streaming-state system "a")))
      (service/cancel-session! system "a")
      (accept event)
      (is (= [["a" false]] @calls))
      (is (nil? (service/streaming-state system "a")))
      (finally (service/stop! svc)))))

(deftest turn-timing-excludes-thinking-and-synthetic-status
  (let [start (System/nanoTime)
        sink (subscribers/with-turn-timing identity nil start)]
    (sink {:event-type :message-update :payload {:thinking-delta "thinking"}})
    (sink {:event-type :message-update :payload {:synthetic? true :delta "status"}})
    (let [timing (get-in (sink {:event-type :agent-end :payload {}}) [:payload :timing-ms])]
      (is (zero? (:turn-start timing)))
      (is (not (contains? timing :first-content)))
      (is (<= 0 (:agent-end timing))))))
