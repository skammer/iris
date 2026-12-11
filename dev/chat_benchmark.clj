(ns chat-benchmark
  "Local synthetic timings. Run with clojure -M:test dev/chat_benchmark.clj."
  (:require [agent.chat :as chat]
            [agent.chat.service :as service]
            [agent.chat.streaming :as streaming]
            [agent.chat.test-support :as support]
            [agent.llm.attachments :as attachments]
            [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.sessions.messages :as messages]
            [agent.runtime.context-pack :as pack]
            [agent.test-runner :as runner]))

(defn elapsed-ms [f]
  (let [start (System/nanoTime)]
    (f)
    (/ (- (System/nanoTime) start) 1e6)))

(defn measure [label warmup samples f]
  (dotimes [_ warmup] (f))
  (let [times (vec (sort (repeatedly samples #(elapsed-ms f))))]
    (println label samples "p50/p95 ms"
             (mapv #(format "%.3f" (times (dec (int (Math/ceil (* samples %)))))) [0.5 0.95]))))

(defn measure-pack [n]
  (let [projections (atom 0)
        ctx {:messages (mapv (fn [i] {:role (if (even? i) "user" "assistant")
                                      :content (str i (apply str (repeat 30 "Пример text. ")))})
                             (range n))
             :tools (mapv #(hash-map :name (str "tool" %) :description (apply str (repeat 40 "info ")))
                          (range 24))
             :system-prompt "Help the user."
             :project-for-budget (fn [ms]
                                   (swap! projections inc)
                                   (attachments/budget-messages ms {:supports-vision true}))
             :config {:max-context-tokens 131072}}
        run #(pack/pack-context ctx)]
    (println n (select-keys (run) [:tokens-before :tokens-after :decisions]) "projections" @projections)
    (measure (str "pack-" n) 30 100 run)))

(defn measure-chat []
  (let [provider (support/->PlannerProvider (atom (repeat "ok")) (atom []))
        titles (support/->PlannerProvider (atom (repeatedly #(delay (Thread/sleep 250) "Auto"))) (atom []))
        system (assoc (support/test-system ":memory:" provider identity) :note-llm-provider titles)
        {:keys [store chat-service]} system
        run (fn [title]
              (let [id (:id (sqlite/create-session! store title))]
                (chat/run! system {:session-id id :messages [{:role "user" :content "hello"}]})
                (assert (service/await-drained! chat-service 5000))))]
    (try
      (measure "first-delta" 2 20
               #(let [seen (promise)
                      flusher (streaming/stream-delta-flusher (fn [_] (deliver seen true))
                                                              (:stream-flush-scheduler chat-service))]
                  ((:emit! flusher) {:event-type :message-update :payload {:delta "a"}})
                  (assert (deref seen 2000 false))))
      (measure "named-chat" 5 20 #(run "Manual"))
      (dotimes [_ 6]
        (let [id (:id (sqlite/create-session! store nil))
              opts {:session-id id :messages [{:role "user" :content "hello"}]}]
          (println "new-chat ms" (format "%.3f" (elapsed-ms #(chat/run! system opts))))
          (assert (service/await-drained! chat-service 5000))
          (assert (= "Auto" (:title (sqlite/get-session store id))))))
      (let [id (:id (sqlite/create-session! store "History"))
            text (apply str (repeat 4096 "a"))]
        (let [first-id (:id (sqlite/append-message! store id "user" text))]
          (doseq [i (range 1 1000)]
            (sqlite/append-message! store id (if (even? i) "user" "assistant") text))
          (measure "idle-80" 3 20 #(sqlite/list-messages-after store id {:after-id (+ first-id 919) :limit 80})))
        (measure "count-via-full-history" 3 20 #(count (sqlite/list-messages store id)))
        (measure "count-sql" 3 20 #(sqlite/count-messages store id))
        (measure "transcript-80" 3 20 #(sqlite/recent-transcript store id {:limit 80}))
        (measure "history-1000" 3 20 #(sqlite/current-llm-context store id))
        (measure "ui-page-60-of-1000" 3 20 #(messages/active-message-page store id {:include-usage? true})))
      (finally
        (chat/stop! chat-service)
        (sqlite/close-store! store)))))

(try
  (runner/with-isolated-home
    (fn [] (measure-pack 12) (measure-pack 300) (measure-chat)))
  (finally (shutdown-agents)))
