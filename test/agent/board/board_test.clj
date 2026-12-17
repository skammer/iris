(ns agent.board.board-test
  (:require [agent.board.jobs :as jobs]
            [agent.runtime.loop :as runtime]
            [agent.ui.sessions :as ui]
            [agent.board.store :as board]
            [agent.board.worker :as worker]
            [agent.chat.queue :as queue]
            [agent.chat.test-support :as support]
            [agent.persistence.sqlite :as sqlite]
            [agent.system :as system]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(defn- eventually [sys f]
  (loop [left 160]
    (worker/tick! sys)
    (or (f) (when (pos? left) (Thread/sleep 25) (recur (dec left))))))

(deftest round-trip
  (let [path (support/temp-db-path)
        requests (atom [])
        responses (atom [(support/tool-call-response :spawn_agent {:agent "reader" :task "check"})
                         (support/tool-call-response :wait_for {})
                         "verified evidence" "summary"])
        sys (support/test-system path (support/->PlannerProvider responses requests) identity)
        store (:store sys)
        sid (:id (sqlite/create-session! store "test"))]
    (try
      (is (= :agent-wait (:stop-reason (queue/run! sys {:session-id sid :submission-scope :web
                                                         :messages [{:role "user" :content "research"}]}))))
      (is (eventually sys #(= "summary" (:content (last (sqlite/list-messages store sid))))))
      (let [snap (board/snapshot store sid)
            calls (filter #(= :invoke (:mode %)) @requests)
            names (fn [n] (set (map #(get-in % [:function :name]) (get-in (nth calls n nil) [:request :tools]))))]
        (is (= "completed" (:state (first (:tasks snap)))))
        (is (= ["result" "task"] (mapv :kind (:posts snap))))
        (is (= 4 (count calls)))
        (is (contains? (names 2) "send_message"))
        (is (not-any? (names 2) ["spawn_agent" "bash" "cronjob" "write"]))
        (is (re-find #"verified evidence" (pr-str (get-in (last calls) [:request :messages])))))
      (finally (system/close-system! sys) (io/delete-file path true)))))

(deftest durable-claims
  (let [path (support/temp-db-path)
        store (sqlite/create-store {:path path})
        root (:id (sqlite/create-session! store "team"))
        other (:id (sqlite/create-session! store "other"))
        ctx {:session-id root :request-id "r" :tool-step 1}
        call (fn [id op args] (board/invoke! store nil op args (assoc ctx :tool-call-id id)))
        spawn #(call "a" :spawn_agent {:agent "a" :task "first"})
        a (spawn)
        b (call "b" :spawn_agent {:agent "b" :task "second" :needs [(:task-id a)]})
        jobs (jobs/pending! store 0)
        job (first jobs)]
    (try
      (is (= a (spawn)))
      (is (= [(:session-id a)] (mapv :sid jobs)))
      (is (= jobs (jobs/pending! store 10)))
      (is (thrown? Exception (board/invoke! store nil :send_message {:to "a" :text "outside"} (assoc ctx :session-id other))))
      (is (thrown? Exception (call "cycle" :task {:action "create" :agent "a" :task "cycle" :needs [999]})))
      (jobs/finish! store job {:stop-reason :completed :content "ready"})
      (jobs/finish! store job {:stop-reason :completed :content "duplicate"})
      (let [next-job (first (jobs/pending! store 20))]
        (is (= (:session-id b) (:sid next-job)))
        (is (re-find #"ready" (:prompt next-job)))
        (call "stop" :stop_agent {:agent "b"})
        (jobs/finish! store next-job {:stop-reason :completed :content "late"})
        (is (= "cancelled" (:state (first (:tasks (board/snapshot store root)))))))
      (is (= 1 (count (:posts (call "read" :inbox {})))))
      (is (empty? (:posts (call "read2" :inbox {}))))
      (finally (sqlite/close-store! store) (io/delete-file path true)))))

(deftest peer-question-survives-reopen-and-early-reply
  (let [path (support/temp-db-path)
        initial (sqlite/create-store {:path path})
        root (:id (sqlite/create-session! initial "team"))
        ctx {:session-id root :request-id "r" :tool-step 1}
        spawn (fn [h] (board/invoke! initial nil :spawn_agent {:agent h :task "research"}
                                     (assoc ctx :tool-call-id h)))
        a (spawn "alice")
        b (spawn "bob")
        now (System/currentTimeMillis)
        claims (jobs/pending! initial now)
        job (first (filter #(= "alice" (:handle %)) claims))
        bjob (first (filter #(= "bob" (:handle %)) claims))
        alice {:session-id (:session-id a) :request-id (:request job) :delegated? true
               :tool-call-id "ask" :tool-step 1}]
    (try
      (jobs/finish! initial bjob {:content "initial" :stop-reason :completed})
      (is (thrown? Exception (board/invoke! initial nil :spawn_agent {:agent "nested" :task "wrong"} alice)))
      (is (thrown? Exception (board/invoke! initial nil :send_message {:to "@bob" :text "bad"}
                                            (assoc alice :request-id "stale"))))
      (board/invoke! initial nil :send_message {:to "@bob" :kind "info" :text "FYI"} alice)
      (is (= 1 (count (jobs/pending! initial now))))
      (board/invoke! initial nil :send_message {:to "@bob" :kind "question" :text "verify?"}
                     (assoc alice :tool-call-id "q"))
      (finally (sqlite/close-store! initial)))
    (let [store (sqlite/create-store {:path path})]
      (try
        (let [pending (jobs/pending! store now)
              wake (first (filter #(= "bob" (:handle %)) pending))]
          (is (= 2 (count pending)))
          (is (= (:session-id b) (:sid wake)))
          (is (re-find #"verify\?" (:prompt wake)))
          (board/invoke! store nil :send_message {:to "@alice" :kind "answer" :text "yes"}
                         {:session-id (:sid wake) :request-id (:request wake) :delegated? true
                          :tool-call-id "answer" :tool-step 2})
          (is (= ["yes"] (mapv :body (:posts (board/invoke! store nil :inbox {} (assoc alice :tool-call-id "read"))))))
          (is (re-find #"@alice" (ui/session-status-fragment {:store store} root))))
        (finally (sqlite/close-store! store) (io/delete-file path true))))))

(deftest progress-is-explicit-or-fixed
  (let [call (support/tool-call-response :web_search {})]
    (is (= "🔎 Ищу информацию…" (runtime/public-progress call)))
    (is (= "🧑‍💻 Проверяю…" (runtime/public-progress (assoc call :content "<progress>🧑‍💻 Проверяю…</progress>private"))))
    (is (nil? (runtime/public-progress {:content "<progress>secret</progress>"})))
    (is (nil? (runtime/public-progress (assoc (support/tool-call-response :read {}) :content "<progress><b>secret</b></progress>"))))))
