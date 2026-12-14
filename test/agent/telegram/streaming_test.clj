(ns agent.telegram.streaming-test
  (:require [agent.telegram.streaming :as streaming]
            [agent.telegram.test-support :refer [eventually]]
            [clojure.test :refer [deftest is]]))

(deftest progress-is-one-ephemeral-draft-and-stops
  (doseq [rich? [true false]]
    (let [calls (atom [])
          stopped? (atom false)
          draft (streaming/draft-id {:type "private"})
          send! (fn [cid id text] (swap! calls conj [cid id text]))
          opts {:stopped? stopped? :send-chat-action-fn (constantly nil)
                :send-message-draft-fn send! :send-rich-message-draft-fn send!}]
      (is (nil? (streaming/draft-id {:type "group"})))
      (is (pos? @draft))
      (with-redefs [streaming/progress-delay-ms 10 streaming/progress-refresh-ms 20]
        (let [stop! (streaming/start-typing-indicator!
                     (fn [_ _ _ f] (f)) {} {:rich-messages? rich?} opts 100 draft)]
          (try
            (is (eventually #(>= (count @calls) 2)))
            (is (every? (fn [[cid id text]] (and (= 100 cid) (= @draft id)
                                                 (re-matches #"Работаю над запросом… \d+ с" text)))
                        @calls))
            (reset! stopped? true)
            (finally (stop!))))
        (let [n (count @calls)]
          (Thread/sleep 60)
          (is (= n (count @calls))))))))

(deftest unavailable-draft-resumes-typing
  (let [calls (atom [])]
    (with-redefs [streaming/progress-delay-ms 0]
      (let [stop! (streaming/start-typing-indicator!
                   (fn [_ _ op _] (swap! calls conj op) nil)
                   {} {} {:stopped? (atom false)} 100 (atom 3))]
        (try
          (is (eventually #(= [:draft-update :typing] @calls)))
          (finally (stop!)))))))
