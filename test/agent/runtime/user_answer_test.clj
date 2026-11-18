(ns agent.runtime.user-answer-test
  (:require
   [agent.api :as api]
   [agent.api.test-support :refer [free-port http-get http-post http-post-form]]
   [agent.chat :as chat]
   [agent.chat.test-support :refer [->PlannerProvider eventually message-text temp-db-path test-system tool-call-response]]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.user-answer-waits :as waits]
   [agent.runtime.user-answer :as user-answer]
   [agent.telegram :as telegram]
   [agent.telegram.test-support :refer [callback-update-for update-for]]
   [agent.tools.common.telegram :as telegram-tools]
   [agent.tools.core :as tools]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]))

(defn- fixture [path responses provider-calls]
  (test-system path (->PlannerProvider (atom responses) provider-calls)
               #(-> % (assoc-in [:api :key] nil)
                    (assoc-in [:memory :notes :extractor :enabled] false))))

(defn- close! [system]
  (chat/stop! (:chat-service system))
  (sqlite/close-store! (:store system)))

(defn- error-type [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(defn- wait-response [tool]
  (tool-call-response "choose-one" tool {:question "Which color?" :choices ["Red" "Blue"]}))

(defn- park! [system session-id]
  (let [result (chat/run! system {:session-id session-id :request-id "parked-request"
                                  :submission-scope :web
                                  :messages [{:role "user" :content "Ask me for a color"}]})]
    (is (= :user-answer-required (:stop-reason result)))
    (is (eventually #(not (:working? (chat/session-state system session-id)))))
    (:user-answer-wait result)))

(defn- parsed [http-response]
  (json/parse-string (:body http-response) true))

(deftest web-question-survives-reopen-and-concurrent-answer-only-runs-once
  (let [path (temp-db-path)
        calls (atom [])
        original (fixture path [(wait-response :ask_user)] calls)
        session-id (:id (sqlite/create-session! (:store original) "Question"))
        port (free-port)
        base (str "http://127.0.0.1:" port)
        session-url (str base "/v1/sessions/" session-id)
        wait-id (try
                  (let [server (api/start-server! original {:host "127.0.0.1" :port port})]
                    (try
                      (let [response (http-post (str base "/v1/chat/completions")
                                                {:session_id session-id :request_id "start" :prompt "Ask for color"})
                            {:keys [id tool-call-id]} (:user_answer_wait (parsed response))]
                        (is (= 200 (:status response)))
                        (is (= "choose-one" tool-call-id))
                        (is (= id (get-in (parsed (http-get (str session-url "/answer-waits/current"))) [:data :id])))
                        (is (str/includes? (:body (http-get (str base "/ui/session-messages?session_id=" session-id)))
                                            "id=\"user-answer-form\""))
                        (is (= 1 (count @calls)))
                        id)
                      (finally (api/stop-server! server))))
                  (finally (close! original)))
        resumed (fixture path ["Blue selected."] calls)
        wait-url (str session-url "/answer-waits/" wait-id)
        server (api/start-server! resumed {:host "127.0.0.1" :port port})]
    (try
      (let [barrier (promise)
            submit #(future @barrier (http-post (str wait-url "/answer") {:choice 1}))
            a (submit) b (submit)]
        (deliver barrier true)
        (is (= [200 200] (mapv :status [@a @b])))
        (is (= (get (parsed @a) :request_id) (get (parsed @b) :request_id)))
        (is (= "Blue selected." (get-in (parsed @a) [:choices 0 :message :content]))))
      (is (= 2 (count @calls)))
      (is (= 409 (:status (http-post (str wait-url "/answer") {:choice 0}))))
      (is (= "answered" (get-in (parsed (http-get wait-url)) [:data :phase])))
      (let [answers (filter #(and (= "user" (:role %)) (= "Blue" (:content %)))
                            (sqlite/list-messages (:store resumed) session-id))]
        (is (= 1 (count answers)))
        (is (= wait-id (get-in (first answers) [:metadata :user-answer-wait-id])))
        (is (= "Blue" (message-text (last (get-in (last @calls) [:request :messages]))))))
      (finally
        (api/stop-server! server)
        (close! resumed)
        (io/delete-file path true)))))

(deftest a-branch-change-and-cancellation-block-answers-without-changing-ordinary-chat
  (let [path (temp-db-path)
        calls (atom [])
        system (fixture path [(wait-response :ask_user) "Ordinary reply"] calls)
        store (:store system)
        session-id (:id (sqlite/create-session! store "Branch"))]
    (try
      (let [id (:id (park! system session-id))
            answer #(chat/run! system (user-answer/answer-options system session-id user-answer/web-scope id {:choice 0}))]
        (is (= :user-answer-not-found
               (error-type #(user-answer/answer-options system session-id {:type "telegram"} id {:choice 0}))))
        (is (= "Ordinary reply" (:content (chat/run! system {:session-id session-id :submission-scope :web
                                                               :messages [{:role "user" :content "Red"}]}))))
        (is (= :waiting (:phase (waits/get-wait store id))))
        (is (eventually #(not (:working? (chat/session-state system session-id)))))
        (is (= :user-answer-stale (error-type answer)))
        (is (= :cancelled (:phase (user-answer/cancel! system session-id user-answer/web-scope id))))
        (is (= :user-answer-conflict (error-type answer)))
        (is (= 2 (count @calls))))
      (finally
        (close! system)
        (io/delete-file path true)))))

(deftest browser-form-continues-and-expired-waits-reject-answers
  (let [path (temp-db-path)
        calls (atom [])
        system (fixture path [(wait-response :ask_user) "Red selected." (wait-response :ask_user)] calls)
        store (:store system)
        port (free-port)
        base (str "http://127.0.0.1:" port)
        server (api/start-server! system {:host "127.0.0.1" :port port})
        session-id (:id (sqlite/create-session! store "Web question"))]
    (try
      (let [parked (http-post-form (str base "/ui/chat") (str "session_id=" session-id "&prompt=Ask+for+color"))
            id (:id (waits/selected-wait store session-id user-answer/web-scope))]
        (is (= 200 (:status parked)))
        (is (str/includes? (:body parked) "user-answer-form"))
        (is (eventually #(not (:working? (chat/session-state system session-id)))))
        (let [response (http-post-form (str base "/ui/chat")
                                       (str "session_id=" session-id "&wait_id=" id "&wait_choice=0"))]
          (is (= 200 (:status response)))
          (is (str/includes? (:body response) "Red selected."))
          (is (= :answered (:phase (waits/get-wait store id))))))
      (is (eventually #(not (:working? (chat/session-state system session-id)))))
      (let [id (:id (park! system session-id))
            wait-url (str base "/v1/sessions/" session-id "/answer-waits/" id)]
        (db/with-connection store #(db/execute! % ["UPDATE user_answer_waits SET expires_at=? WHERE id=?"
                                                   "2000-01-01T00:00:00Z" id]))
        (is (= "expired" (get-in (parsed (http-get wait-url)) [:data :phase])))
        (is (= 410 (:status (http-post (str wait-url "/answer") {:choice 0}))))
        (is (= 3 (count @calls))))
      (finally
        (api/stop-server! server)
        (close! system)
        (io/delete-file path true)))))

(deftest retries-only-a-continuation-that-never-acquired-a-worker
  (doseq [activated? [false true]]
    (let [path (temp-db-path)
          calls (atom [])
          system (fixture path [(wait-response :ask_user) "Resumed"] calls)
          store (:store system)
          session-id (:id (sqlite/create-session! store "Resume"))
          dead-owner (assoc (requests/new-owner) :owner_pid Integer/MAX_VALUE)]
      (try
        (let [id (:id (park! system session-id))
              opts (user-answer/answer-options system session-id user-answer/web-scope id {:choice 0})
              request-id (:request-id opts)]
          (requests/admit! store dead-owner session-id request-id (requests/input-hash opts) (:on-admit! opts))
          (when activated? (requests/activate! store dead-owner session-id request-id))
          (requests/reconcile! store)
          (if activated?
            (do
              (is (= :request-unavailable (error-type #(chat/run! system opts))))
              (is (= 1 (count @calls))))
            (do
              (is (= "Resumed" (:content (chat/run! system opts))))
              (is (= 2 (count @calls))))))
        (finally
          (close! system)
          (io/delete-file path true))))))

(deftest telegram-answer-checks-sender-and-deduplicates-callbacks
  (let [path (temp-db-path)
        calls (atom [])
        system (update (fixture path [(wait-response :telegram_ask) "Blue selected."] calls)
                       :tool-registry tools/register-tool (telegram-tools/create-ask-tool {:bot-token "12:test"}))
        replies (atom [])
        questions (atom [])
        acknowledgments (atom [])
        config {:bot-token "12:test" :allowlist {:allow-all? true} :rich-messages? false}
        opts {:send-message-fn #(swap! replies conj [%1 %2])
              :send-message-with-reply-markup-fn #(swap! questions conj [%1 %2 %3])
              :answer-callback-query-fn #(swap! acknowledgments conj [%1 %2])
              :send-chat-action-fn (constantly nil)}]
    (try
      (is (= :processed (telegram/process-update! system config opts (update-for 1 100 7 "Ask for color"))))
      (is (= 1 (count @questions)))
      (let [callback-id (get-in (first @questions) [2 :inline_keyboard 0 1 :callback_data])]
        (is (str/starts-with? callback-id "uq:"))
        (is (= :processed (telegram/process-update! system config opts (callback-update-for 2 100 8 40 callback-id))))
        (is (= "Question not found in this conversation" (get-in (last @acknowledgments) [1 :text])))
        (is (= :processed (telegram/process-update! system config opts (callback-update-for 3 100 7 40 callback-id))))
        (is (= :processed (telegram/process-update! system config opts (callback-update-for 4 100 7 40 callback-id))))
        (is (= [[100 "Blue selected."]] @replies))
        (is (= 2 (count (remove #(get-in % [:request :metadata :chat-title]) @calls)))))
      (finally
        (close! system)
        (io/delete-file path true)))))
