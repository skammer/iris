(ns agent.telegram.streaming-test
  (:require [agent.telegram.streaming :as streaming]
            [agent.telegram.test-support :refer [eventually]]
            [clojure.test :refer [deftest is]]))

(deftest progress-is-one-immediate-ephemeral-draft-and-stops
  (let [calls (atom [])
        first-call (promise)
        stopped? (atom false)
        draft (streaming/draft-id {:type "private"})
        opts {:stopped? stopped? :send-chat-action-fn (fn [& _] (swap! calls conj :typing))
              :send-rich-message-draft-fn (fn [cid id text]
                                            (swap! calls conj [cid id text])
                                            (deliver first-call true))}]
    (is (nil? (streaming/draft-id {:type "group"})))
    (is (pos? @draft))
    (with-redefs [streaming/progress-refresh-ms 20]
      (let [stop! (streaming/start-typing-indicator!
                   (fn [_ _ _ f] (f)) {} {:rich-messages? true} opts 100 draft)]
        (try
          (is (true? (deref first-call 500 false)))
          (is (eventually #(>= (count @calls) 2)))
          (is (every? #{[100 @draft "<tg-thinking>Думаю…</tg-thinking>"]} @calls))
          (reset! stopped? true)
          (finally (stop!))))
      (let [n (count @calls)]
        (Thread/sleep 60)
        (is (= n (count @calls)))))))

(deftest unavailable-draft-resumes-typing
  (doseq [[rich? draft expected] [[true (atom 3) [:draft-update :typing]]
                                  [false (atom 3) [:typing]] [true nil [:typing]]]]
    (let [calls (atom [])
          stop! (streaming/start-typing-indicator!
                 (fn [_ _ op _] (swap! calls conj op) nil)
                 {} {:rich-messages? rich?} {:stopped? (atom false)} 100 draft)]
      (try
        (is (eventually #(= expected @calls)))
        (finally (stop!))))))
