(ns agent.telegram.workflow-test
  (:require [agent.chat :as chat]
            [agent.board.worker :as board-worker]
            [agent.chat.service :as service]
            [agent.chat.test-support :as support]
            [agent.loop :as loop]
            [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.approval-waits :as waits]
            [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.telegram-outbox :as outbox]
            [agent.telegram :as telegram]
            [agent.telegram.test-support :refer [callback-update-for eventually photo-update-for update-for]]
            [agent.tools.core :as tools]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- call [value]
  (support/tool-call-response value :bash {:value value :purpose "local fixture"}))

(defn- with-workflow [responses execute! f]
  (let [path (support/temp-db-path)
        model (atom [])
        tool (tools/create-tool
              {:description (tools/create-tool-description :bash "Test action"
                                                           :required-permissions #{:shell-exec}
                                                           :input-schema [:map [:value :string]]
                                                           :operation :act :sensitive true)
               :execute-fn execute!})
        system (-> (support/test-system path (support/->PlannerProvider (atom responses) model)
                                        #(-> %
                                             (assoc-in [:loop :max-iterations] 2)
                                             (assoc-in [:memory :notes :extractor :enabled] false)
                                             (assoc-in [:tools :permissions :chat] [:shell-exec])))
                   (update :tool-registry tools/register-tool tool))
        cfg {:bot-token "401:test" :rich-messages? false :allowlist {:chat-ids [100]}}
        messages (atom [])
        cards (atom [])
        send! (fn [_ text] (swap! messages conj text))
        opts {:active-tasks (atom {})
              :tool-summary-title-fn (constantly "Activity")
              :send-message-fn send!
              :send-html-message-with-reply-markup-fn
              (fn [_ _ keyboard] {:message_id (+ 40 (count (swap! cards conj keyboard)))})
              :send-message-with-reply-markup-fn
              (fn [id text markup]
                (if (:inline_keyboard markup)
                  (swap! cards conj markup)
                  (send! id text)))
              :edit-message-reply-markup-fn (constantly nil)
              :answer-callback-query-fn (constantly nil)
              :send-chat-action-fn (constantly nil)}
        store (:store system)]
    (try
      (with-redefs [service/submit-title! (constantly nil)]
        (f {:system system :store store :config cfg :opts opts :cards cards :messages messages :model model
          :session #(-> (sqlite/get-channel-session-mapping store :telegram "bot:401:100") :session-id)
          :send #(telegram/process-update! system cfg opts %)}))
      (finally
        (chat/stop! (:chat-service system))
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(defn- callback [cards index user choice]
  (callback-update-for (+ 10 index) 100 user (+ 41 index)
                       (get-in @cards [index :inline_keyboard 0 choice :callback_data])))

(defn- approval-id [cards index]
  (last (str/split (get-in @cards [index :inline_keyboard 0 0 :callback_data]) #":")))

(defn- two-calls []
  (update (call "a") :tool-calls into (:tool-calls (call "b"))))

(deftest step-continues-once-with-real-tool-results
  (let [actions (atom [])]
    (with-workflow
      [(two-calls) "complete"]
      (fn [{:keys [value]} _]
        (swap! actions conj value)
        {:exit (if (= "a" value) 7 0) :stdout (str "output-" value)})
      (fn [{:keys [send model cards messages session store]}]
        (send (update-for 1 100 7 "run two"))
        (is (= 2 (count @cards)))
        (let [catalog (set (map #(get-in % [:function :name]) (get-in (first @model) [:request :tools])))]
          (is (contains? catalog "bash"))
          (is (not-any? catalog ["http" "todo_write" "message_search" "web_search"])))
        (is (= :blocked (send (callback cards 0 8 0))))
        (is (= :blocked (send (assoc-in (callback cards 0 7 0) [:callback_query :message :message_id] 99))))
        (is (empty? @actions))
        (send (callback cards 0 7 0))
        (is (= ["a"] @actions))
        (is (= 1 (count @model)))
        (is (some #(str/includes? % "failed (process-exit) · exit 7") @messages))
        (send (callback cards 1 7 0))
        (send (callback cards 1 7 0))
        (is (= ["a" "b"] @actions))
        (is (= 2 (count @model)))
        (is (some #{"complete"} @messages))
        (let [context (sqlite/current-llm-context store (session))
              prompt (get-in (last @model) [:request :messages])]
          (is (= ["run two"] (mapv :content (filter #(= "user" (:role %)) (sqlite/list-messages store (session))))))
          (is (= 2 (count (filter #(= "tool" (:role %)) context))))
          (is (str/includes? (pr-str prompt) "Exit code 7"))
          (is (str/includes? (pr-str prompt) "output-b")))))))

(deftest reset-closes-cards-and-standalone-approvals-cannot-use-telegram
  (with-workflow
    [(call "old")] (fn [& _] (throw (AssertionError. "stale call ran")))
    (fn [{:keys [store send cards session]}]
      (send (update-for 1 100 7 "act"))
      (let [old (session)
            id (approval-id cards 0)]
        (send (update-for 2 100 7 "/reset"))
        (is (not= old (session)))
        (is (= :session-reset (:error-type (waits/get-wait store id))))
        (is (= :blocked (send (callback cards 0 7 0))))
        (is (= :blocked (send (callback-update-for 3 100 7 41 "ta:run:unrelated"))))))))

(deftest stop-during-download-prevents-a-late-turn
  (let [started (promise) release (promise)]
    (with-workflow
      ["unwanted"] (constantly nil)
      (fn [{:keys [send system config opts model messages]}]
        (let [work (future (telegram/process-update!
                            system config
                            (assoc opts :get-file-fn (fn [& _] {:file_path "photo.jpg"})
                                   :download-file-fn (fn [& _] (deliver started true) @release (byte-array 1)))
                            (photo-update-for 1 100 7 "photo")))]
          (try
            (is (true? (deref started 3000 false)))
            (send (update-for 2 100 7 "/stop"))
            (deliver release true)
            (is (= :processed (deref work 3000 nil)))
            (is (empty? @model))
            (is (= ["Stopping."] @messages))
            (finally (deliver release true))))))))

(deftest stop-reaches-an-approved-tool-and-suppresses-continuation
  (let [started (promise) release (promise)]
    (with-workflow
      [(call "long") "unwanted"]
      (fn [_ context] (deliver started (:cancellation-token context)) @release {:exit 0})
      (fn [{:keys [send cards model messages session system]}]
        (send (update-for 1 100 7 "start"))
        (let [work (future (send (callback cards 0 7 0)))]
          (try
            (is (some? (deref started 3000 nil)))
            (is (:working? (chat/session-state system (session))))
            (send (update-for 2 100 7 "/stop"))
            (is (true? (some-> (deref started 3000 nil) deref)))
            (deliver release true)
            (is (= :processed (deref work 3000 nil)))
            (is (= 1 (count @model)))
            (is (= "Stopping." (last @messages)))
            (finally (deliver release true))))))))

(deftest approval-after-question-and-status-error
  (with-workflow
    [(support/tool-call-response :ask_user {:question "Proceed?" :choices ["Yes" "No"]})
     (call "one") "finished"]
    (fn [& _] {:exit 0})
    (fn [{:keys [send cards system config opts messages]}]
      (send (update-for 1 100 7 "ask and act"))
      (send (callback cards 0 7 0))
      (is (= 2 (count @cards)))
      (is (str/starts-with? (get-in @cards [1 :inline_keyboard 0 0 :callback_data]) "ta:run:"))
      (telegram/process-update!
       system config
       (assoc opts :send-message-fn (fn [id text]
                                      (if (str/includes? text "status: ok")
                                        (throw (ex-info "rate limited" {:type :telegram-api-error :status 429}))
                                        ((:send-message-fn opts) id text))))
       (callback cards 1 7 0))
      (is (= "finished" (last @messages))))))

(deftest direct-answer-can-retry-a-rejected-send-without-repeating-the-turn
  (with-workflow
    [(support/tool-call-response :ask_user {:question "Proceed?" :choices ["Yes" "No"]}) "confirmed"]
    (constantly nil)
    (fn [{:keys [system send config opts model cards messages]}]
      (send (update-for 1 100 7 "ask"))
      (let [answer (callback cards 0 7 0)
            fail! (fn [& _] (throw (ex-info "rate limited" {:type :telegram-api-error :status 429})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"rate limited"
                              (telegram/process-update! system config (assoc opts :send-message-fn fail!) answer)))
        (dotimes [_ 2] (send answer))
        (is (= ["confirmed"] @messages))
        (is (= 2 (count @model)))))))

(deftest recovered-request-recovers-the-missing-approval-card
  (with-workflow
    [(call "one")] (constantly nil)
    (fn [{:keys [system store config opts model]}]
      (let [request (update-for 1 100 7 "run")
            fail! (fn [& _] (throw (ex-info "card lost" {:type :telegram-api-error :status 429})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"card lost"
                              (telegram/process-update! system config
                                                        (assoc opts :send-html-message-with-reply-markup-fn fail!)
                                                        request)))
        ;; Recovery after a crash can reconstruct only the terminal text and reason.
        (db/with-connection store
          #(db/execute! % ["UPDATE chat_requests SET result_json=json_remove(result_json, '$.approvals')
                            WHERE request_id='telegram:401:1'"]))
        (telegram/process-update! system config (assoc opts :durable-delivery? true) request)
        (let [job (outbox/claim! store "401")]
          (is (= "approval" (:kind job)))
          (is (get-in (db/parse-json-string (:payload_json job)) [:markup :inline_keyboard])))
        (is (= 1 (count @model)))))))

(deftest durable-approval-card-survives-replay
  (with-workflow
    [(call "one")] (constantly nil)
    (fn [{:keys [system store config opts model]}]
      (dotimes [_ 2]
        (telegram/process-update! system config (assoc opts :durable-delivery? true) (update-for 1 100 7 "run")))
      (let [jobs (loop [rows []]
                   (if-let [job (outbox/claim! store "401")]
                     (do (outbox/settle! store (:id job) :sent {}) (recur (conj rows job)))
                     rows))
            cards (filter #(= "approval" (:kind %)) jobs)]
        (is (= 1 (count @model)))
        (is (= 1 (count cards)))
        (is (get-in (db/parse-json-string (:payload_json (first cards))) [:markup :inline_keyboard]))
        (is (not-any? #(= "reply" (:kind %)) jobs))))))

(deftest telegram-loop-yields-to-approval
  (with-workflow
    [(call "step") "resumed"] (fn [& _] {:exit 0})
    (fn [{:keys [send system session model cards messages]}]
      (send (update-for 1 100 7 "/loop do task"))
      (is (eventually #(and (= 1 (count @cards))
                            (not (loop/active? (get-in system [:chat-service :loop-state]) (session))))))
      (is (= 1 (count @model)))
      (send (callback cards 0 7 0))
      (is (= "resumed" (last @messages))))))

(deftest mixed-decisions-complete-a-single-step
  (doseq [decision [:deny :expire :timeout]]
    (let [calls (atom [])]
      (with-workflow
        [(two-calls) "one executed"]
        (fn [input _] (swap! calls conj (:value input)) {:exit 0})
        (fn [{:keys [store send model cards messages system config opts]}]
          (send (update-for 1 100 7 "two"))
          (send (callback cards 0 7 0))
          (let [id (approval-id cards 1)]
            (when (not= :deny decision)
              (db/with-connection store
                #(db/execute! % ["UPDATE tool_approvals SET expires_at=? WHERE id=?" "2000-01-01T00:00:00Z" id])))
            (if (= :timeout decision)
              (do
                (is (empty? (waits/expire-telegram! store "402")))
                (dotimes [_ 2] (#'telegram/expire-approvals! system config opts)))
              (send (callback cards 1 7 (if (= :expire decision) 0 1))))
            (is (= :failed (:phase (waits/get-wait store id))))
            (is (= ["a"] @calls))
            (is (= 2 (count @model)))
            (is (= "one executed" (last @messages)))))))))

(deftest explicit-reviewers-and-revoked-permissions
  (with-workflow
    [(call "protected")]
    (fn [& _] (throw (AssertionError. "revoked action ran")))
    (fn [{:keys [store send system config opts cards model]}]
      (send (update-for 1 100 7 "review"))
      (let [id (approval-id cards 0)
            reviewers (assoc-in config [:allowlist :approver-user-ids] [9])
            revoked (assoc-in system [:config :tools :permissions :chat] [])]
        (is (= :blocked (telegram/process-update! system reviewers opts (callback cards 0 7 0))))
        (is (= :waiting (:phase (waits/get-wait store id))))
        (is (= :processed (telegram/process-update! revoked reviewers opts (callback cards 0 9 0))))
        (is (= :permission-denied (:error-type (waits/get-wait store id))))
        (is (= :failed (:phase (waits/get-wait store id))))
        (is (= 1 (count @model)))))))

(deftest durable-question-and-answer-are-idempotent
  (with-workflow
    [(support/tool-call-response :ask_user {:question "Proceed?" :choices ["Yes" "No"]}) "confirmed"]
    (constantly nil)
    (fn [{:keys [system store config opts model]}]
      (let [process! #(telegram/process-update! system config (assoc opts :durable-delivery? true) %)]
        (dotimes [_ 2] (process! (update-for 1 100 7 "ask")))
        (let [question (outbox/claim! store "401")
              button (get-in (db/parse-json-string (:payload_json question)) [:markup :inline_keyboard 0 0 :callback_data])]
          (is (= "question" (:kind question)))
          (outbox/settle! store (:id question) :sent {:message-ids [40]})
          (dotimes [_ 2] (process! (callback-update-for 2 100 7 40 button)))
          (let [answer (outbox/claim! store "401")]
            (is (= "reply" (:kind answer)))
            (is (= "confirmed" (:text (db/parse-json-string (:payload_json answer)))))
            (outbox/settle! store (:id answer) :sent {})
            (is (nil? (outbox/claim! store "401"))))
          (is (= 2 (count @model))))))))

(deftest model-progress-updates-one-draft-before-tool-finishes
  (let [drafts (atom [])
        sent (atom [])
        updated (promise)
        status "<tg-thinking>Сверяю показания</tg-thinking>"]
    (with-workflow
      [(assoc (call "one") :content "<progress>Сверяю показания</progress>private") "Готово"]
      (fn [& _]
        (is (true? (deref updated 3000 false)))
        {:exit 0})
      (fn [{:keys [system config opts model]}]
        (telegram/process-update!
         (assoc-in system [:config :tools :yolo?] true)
         (assoc config :rich-messages? true)
         (assoc opts
                :send-rich-message-draft-fn (fn [_ id text]
                                              (swap! drafts conj [id text])
                                              (when (= status text) (deliver updated true)))
                :send-rich-message-fn (fn [_ text] (swap! sent conj text))
                :send-rich-message-with-reply-markup-fn (fn [_ text _] (swap! sent conj text)))
         (update-for 1 100 7 "сверь показания"))
        (is (str/includes? (pr-str (get-in (first @model) [:request :messages])) "<progress>"))
        (is (= 1 (count (set (map first @drafts)))))
        (is (= status (second (last @drafts))))
        (is (= ["Готово"] @sent))))))

(deftest private-team-returns-once-through-original-chat
  (with-workflow
    [(support/tool-call-response :spawn_agent {:agent "reader" :task "verify"})
     (support/tool-call-response :wait_for {})
     "Evidence." "Report."]
    (constantly nil)
    (fn [{:keys [system store config send messages]}]
      (let [sys (assoc-in system [:config :channel-adapters :telegram] config)]
        (send (update-for 1 100 7 "delegate"))
        (is (some #(str/includes? % "/agents") @messages))
        (send (update-for 2 100 7 "/agents"))
        (is (str/includes? (last @messages) "@reader"))
        (let [reply (loop [left 160]
                      (board-worker/tick! sys)
                      (or (outbox/claim! store "401")
                          (when (pos? left) (Thread/sleep 25) (recur (dec left)))))]
          (is (= "Report." (:text (db/parse-json-string (:payload_json reply)))))
          (is (= "100" (:chat_id reply)))
          (when reply (outbox/settle! store (:id reply) :sent {}))
          (board-worker/tick! sys)
          (is (nil? (outbox/claim! store "401"))))))))
