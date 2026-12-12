(ns agent.persistence.sqlite-test
  (:require
   [agent.persistence.sqlite.common :as sqlite-common]
   [agent.persistence.sqlite.events :as sqlite-events]
   [agent.persistence.sqlite.migrations :as migrations]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.requests :as requests]
   [agent.util :as util]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]])
  (:import
   (java.sql DriverManager)))

(defn temp-db-path []
  (.getAbsolutePath (java.io.File/createTempFile "iris-" ".db")))

(deftest dashboard-activity-counts-seven-utc-days
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        today (java.time.LocalDate/parse "2026-09-06")]
    (try
      (is (= (repeat 7 0) (map :logs (sqlite-events/dashboard-activity store today))))
      (doseq [[event-type created-at]
              [[:turn-start "2026-08-30T23:59:59.999Z"]
               [:turn-start "2026-08-31T00:00:00.000Z"]
               [:message-update "2026-08-31T00:00:00.001Z"]
               [:cron.run.started "2026-09-02T12:00:00Z"]
               [:tool.approval.requested "2026-09-02T12:01:00Z"]
               [:memory.vault.note_updated "2026-09-06T23:59:59.999Z"]
               [:turn-start "2026-09-07T00:00:00.000Z"]]]
        (sqlite/log-event! store {:event-type event-type :created-at created-at}))
      (let [days (sqlite-events/dashboard-activity store today)]
        (is (= ["2026-08-31" "2026-09-01" "2026-09-02" "2026-09-03"
                "2026-09-04" "2026-09-05" "2026-09-06"] (mapv :day days)))
        (is (= [2 0 2 0 0 0 1] (mapv :logs days)))
        (is (= [1 0 0 0 0 0 0] (mapv :chat days)))
        (is (= [0 0 1 0 0 0 0] (mapv :cron days)))
        (is (= [0 0 1 0 0 0 0] (mapv :tools days)))
        (is (= [0 0 0 0 0 0 1] (mapv :memory days))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest recent-events-use-type-index-and-bound-the-magi-window
  (let [store (sqlite/create-store {:path ":memory:"})]
    (try
      (doseq [[tool id] [["magi" "1"] ["magi" "2"] ["bash" "3"]]]
        (sqlite/log-event! store {:event-type :tool-execution-end :entity-id id
                                  :payload {:tool-name tool}}))
      (is (= ["3" "2"] (mapv :entity-id (sqlite/list-events store {:event-type :tool-execution-end :limit 2}))))
      (is (= ["1"] (mapv :entity-id (sqlite/list-events store {:event-type :tool-execution-end :entity-id "1"}))))
      (is (= ["2"] (mapv :entity-id (sqlite/recent-magi-tools store 2))))
      (doseq [query [(sqlite-events/recent-events-by-type-sqlvec {:event_type "missing" :limit 25})
                     (sqlite-events/recent-magi-tools-sqlvec {:limit 125})]]
        (let [plan (sqlite-common/with-connection
                    store
                    #(sqlite-common/select-many % (update query 0 (partial str "EXPLAIN QUERY PLAN ")) :detail))]
          (is (some #(re-find #"SEARCH agent_events USING INDEX idx_agent_events_type_id" %) plan))))
      (finally (sqlite/close-store! store)))))

(deftest sqlite-session-flow-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "test")
        _ (sqlite/append-message! store (:id session) "user" "hello")
        _ (sqlite/append-message! store (:id session) "assistant" "world")
        _ (sqlite/log-event! store {:event-type :session.created
                                    :entity-type :session
                                    :entity-id (:id session)
                                    :payload {:title "test"}})
        _ (sqlite/log-completion! store {:session-id (:id session)
                                         :provider :ollama
                                         :model "llama3.2:3b"
                                         :prompt "hello"
                                         :response "world"})
        sessions (sqlite/list-sessions store)
        messages (sqlite/list-messages store (:id session))
        events (sqlite/list-events store {:entity-type :session
                                          :entity-id (:id session)})
        health (sqlite/health-check store)
        history (sqlite/migration-history store)]
    (is (= 1 (count sessions)))
    (is (= 2 (count messages)))
    (is (= 1 (count events)))
    (is (= "session.created" (:event-type (first events))))
    (is (= "hello" (:content (first messages))))
    (is (= sqlite/latest-schema-version (sqlite/schema-version store)))
    (is (= (vec (range 1 (inc sqlite/latest-schema-version))) (mapv :version history)))
    (is (false? (sqlite-common/with-connection
                  store
                  #(sqlite-common/table-exists? % "agent_runs"))))
    (is (true? (:healthy health)))
    (is (= 1 (get-in health [:details :event-count])))
    (is (= 0 (get-in health [:details :tool-approval-count])))
    (is (true? (get-in health [:details :up-to-date?])))
    (io/delete-file path true)))

(deftest additive-upgrade-reopens-existing-transcript-and-preserves-rollback-snapshot
  (let [path (temp-db-path)
        snapshot (temp-db-path)
        old-descriptors (filterv #(<= (:version %) 19) migrations/migration-descriptors)]
    (try
      (let [session-id (with-redefs [migrations/migration-descriptors old-descriptors
                                     migrations/latest-schema-version 19]
                         (let [store (sqlite/create-store {:path path})]
                           (try
                             (let [id (:id (sqlite/create-session! store "Before upgrade"))]
                               (sqlite/append-message! store id "user" "Keep this request")
                               (sqlite/append-message! store id "assistant" "Keep this response")
                               (is (= 19 (sqlite/schema-version store)))
                               id)
                             (finally (sqlite/close-store! store)))))
            _ (io/copy (io/file path) (io/file snapshot))
            next-store (sqlite/create-store {:path path})]
        (try
          (is (= migrations/latest-schema-version (sqlite/schema-version next-store)))
          (is (= ["Keep this request" "Keep this response"]
                 (mapv :content (sqlite/list-messages next-store session-id))))
          (is (sqlite-common/with-connection next-store
                #(every? (partial sqlite-common/table-exists? %)
                         ["user_answer_waits" "chat_workflows" "tool_effect_recovery"])))
          (finally (sqlite/close-store! next-store)))
        (with-redefs [migrations/migration-descriptors old-descriptors
                      migrations/latest-schema-version 19]
          (let [store (sqlite/create-store {:path snapshot})]
            (try
              (is (= 19 (sqlite/schema-version store)))
              (is (= ["Keep this request" "Keep this response"]
                     (mapv :content (sqlite/list-messages store session-id))))
              (finally (sqlite/close-store! store))))))
      (finally
        (io/delete-file path true)
        (io/delete-file snapshot true)))))

(deftest sqlite-tool-approval-decision-is-pending-cas-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        approval (sqlite/create-tool-approval! store
                                               {:tool-name :shell
                                                :input {:argv ["printf" "ok"]}
                                                :input-hash "hash"
                                                :requested-permissions #{:shell-exec}
                                                :requested-by "tester"
                                                :reason "test"
                                                :expires-at nil})]
    (try
      (is (= "approved"
             (:status (sqlite/decide-tool-approval! store (:id approval) :approved "tester" "ok"))))
      (let [err (try
                  (sqlite/decide-tool-approval! store (:id approval) :denied "tester" "late")
                  nil
                  (catch clojure.lang.ExceptionInfo e
                    e))]
        (is (some? err))
        (is (re-find #"not pending" (.getMessage err))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest sqlite-chat-task-flow-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "tasks")
        task (sqlite/create-task! store
                                  {:session-id (:id session)
                                   :request-id "request-1"
                                   :idempotency-key "idem-1"
                                   :message-id "message-1"
                                   :prompt "work"
                                   :request {:message {:parts [{:text "work"}]}}})]
    (try
      (is (= "TASK_STATE_SUBMITTED" (:status task)))
      (is (= (:id task) (:id (sqlite/get-task-by-idempotency-key store "idem-1"))))
      (is (= "TASK_STATE_WORKING" (:status (sqlite/mark-task-started! store (:id task)))))
      (is (= "TASK_STATE_COMPLETED"
             (:status (sqlite/finish-task! store
                                           (:id task)
                                           {:status "TASK_STATE_COMPLETED"
                                            :result {:content "done"}}))))
      (is (= "done" (get-in (sqlite/get-task store (:id task)) [:result :content])))
      (is (nil? (sqlite/try-cancel-task! store (:id task))))
      (let [canceled-id (:id (sqlite/create-task! store
                                                {:session-id (:id session)
                                                 :request-id "request-2"
                                                 :idempotency-key "idem-2"
                                                 :message-id "message-2"
                                                 :prompt "cancel me"}))
            canceled (sqlite/try-cancel-task! store canceled-id)]
        (is (= "TASK_STATE_CANCELED" (:status canceled)))
        (is (nil? (sqlite/try-cancel-task! store canceled-id)))
        (is (= canceled (sqlite/mark-task-started! store canceled-id)))
        (is (= canceled (sqlite/finish-task! store canceled-id
                                             {:status "TASK_STATE_COMPLETED"
                                              :result {:content "late"}}))))
      (is (= 2 (count (sqlite/list-tasks store {:session-id (:id session)}))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest sqlite-chat-request-reconciles-only-abandoned-work
  (let [path (temp-db-path)
        live (requests/new-owner)
        old (assoc (requests/new-owner) :owner_started_at "1970-01-01T00:00:00Z")
        store (sqlite/create-store {:path path})
        waiting (:id (sqlite/create-session! store "waiting"))
        answered (:id (sqlite/create-session! store "answered"))
        unknown (:id (sqlite/create-session! store "unknown"))
        running (:id (sqlite/create-session! store "running"))]
    (try
      (try
        (is (:new? (requests/admit! store old waiting "queued" "input")))
        (is (false? (:new? (requests/admit! store old waiting "queued" "input"))))
        (is (= :request-id-conflict
               (try (requests/admit! store old waiting "queued" "changed")
                    (catch Exception error (:type (ex-data error))))))
        (sqlite/append-message! store waiting "user" "queued input"
                                {:metadata {:request-id "queued" :queued true}
                                 :excluded-from-context? true :select-leaf? false})
        (doseq [[session request-id owner] [[answered "answered" old]
                                           [unknown "unknown" old]
                                           [running "running" live]]]
          (requests/admit! store owner session request-id "input")
          (is (string? (requests/activate! store owner session request-id))))
        (doseq [[session request-id] [[unknown "unknown"] [running "running"]]]
          (let [attempt-id (:attempt-id (requests/get-request store request-id))]
            (sqlite-common/with-connection
             store #(sqlite-common/execute! %
                                            ["INSERT INTO tool_effects
                                               (session_id, request_id, attempt_id, step, call_id, tool_name, input_hash, replay, phase, started_at)
                                             VALUES (?, ?, ?, 0, 'once', 'write', 'probe', 'unsafe', 'intent', ?)"
                                             session request-id attempt-id (sqlite-common/now-str)]))))
        (sqlite/create-task! store {:id "a2a-answered" :session-id answered :request-id "answered"})
        (sqlite/create-task! store {:id "a2a-unknown" :session-id unknown :request-id "unknown"})
        (sqlite/append-message! store answered "assistant" "committed answer"
                                {:metadata {:request-id "answered" :request-terminal :completed}})
        (sqlite/append-message! store unknown "assistant" "tool narration"
                                {:metadata {:request-id "unknown"}})
        (finally (sqlite/close-store! store)))
      (let [reopened (sqlite/create-store {:path path})]
        (try
          (requests/reconcile! reopened)
          (is (= :interrupted (:phase (requests/get-request reopened "queued"))))
          (let [message (first (sqlite/list-messages reopened waiting))]
            (is (true? (get-in message [:metadata :interrupted?])))
            (is (nil? (get-in message [:metadata :queued])))
            (is (:excluded-from-context? message)))
          (is (= :completed (:phase (requests/get-request reopened "answered"))))
          (is (= "committed answer" (get-in (sqlite/get-task reopened "a2a-answered") [:result :content])))
          (is (= :unknown (:phase (requests/get-request reopened "unknown"))))
          (is (= "TASK_STATE_FAILED" (:status (sqlite/get-task reopened "a2a-unknown"))))
          (is (= :active (:phase (requests/get-request reopened "running"))))
          (is (= [{:phase "intent" :request_id "running"}
                  {:phase "unknown" :request_id "unknown"}]
                 (sqlite-common/with-connection
                  reopened #(sqlite-common/select-many % ["SELECT phase, request_id FROM tool_effects ORDER BY request_id"] identity))))
          (is (zero? (requests/settle! reopened old "unknown" {:result {:content "late"}})))
          (finally (sqlite/close-store! reopened))))
      (finally (io/delete-file path true)))))

(deftest sqlite-restart-handoff-survives-reopen-and-reuses-message-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "restart handoff")
        first-handoff (sqlite/schedule-restart-handoff!
                       store
                       {:session-id (:id session)
                        :message "obsolete"
                        :permission-profile :chat})
        replacement (sqlite/schedule-restart-handoff!
                     store
                     {:session-id (:id session)
                      :message "verify after restart"
                      :permission-profile :admin})]
    (is (not= (:id first-handoff) (:id replacement)))
    (is (= (:id replacement)
           (:id (sqlite/get-session-restart-handoff store (:id session)))))
    (sqlite/close-store! store)
    (let [reopened (sqlite/create-store {:path path})]
      (try
        (let [[claimed] (sqlite/claim-restart-handoffs! reopened)
              first-message (sqlite/ensure-restart-handoff-message! reopened claimed)
              same-message (sqlite/ensure-restart-handoff-message! reopened claimed)]
          (is (= "verify after restart" (:message claimed)))
          (is (= :admin (:permission-profile claimed)))
          (is (= :running (:status claimed)))
          (is (= 1 (:attempts claimed)))
          (is (= (:id first-message) (:id same-message)))
          (is (= 1 (sqlite/count-messages reopened (:id session))))
          (is (= :succeeded
                 (:status (sqlite/finish-restart-handoff!
                           reopened (:id claimed) :succeeded nil))))
          (is (empty? (sqlite/claim-restart-handoffs! reopened))))
        (finally
          (sqlite/close-store! reopened)
          (io/delete-file path true))))))

(deftest sqlite-session-active-mode-flow-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "mode")]
    (try
      (is (nil? (:active-mode session)))
      (is (nil? (:active-mode (sqlite/get-session store (:id session)))))
      (is (nil? (:active-mode (first (sqlite/list-sessions store)))))
      (is (= "code"
             (:active-mode (sqlite/set-session-active-mode! store (:id session) "code"))))
      (is (= "code" (:active-mode (sqlite/get-session store (:id session)))))
      (is (nil? (:active-mode (sqlite/set-session-active-mode! store (:id session) nil))))
      (finally
        (io/delete-file path true)))))

(deftest sqlite-session-metadata-update-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "project" {:metadata {:project-id "alpha"
                                                                     :keep true}})]
    (try
      (is (= {:project-id "alpha" :keep true} (:metadata session)))
      (is (= {:project-id "beta" :keep true}
             (:metadata (sqlite/update-session-metadata!
                         store (:id session) {:project-id "beta" :keep true}))))
      (is (= "beta" (get-in (sqlite/get-session store (:id session))
                             [:metadata :project-id])))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest sqlite-session-title-update-only-when-blank-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        blank-session (sqlite/create-session! store nil)
        titled-session (sqlite/create-session! store "Manual")]
    (try
      (is (= "Generated"
             (:title (sqlite/set-session-title-if-blank!
                      store
                      (:id blank-session)
                      "Generated"))))
      (is (= "Manual"
             (:title (sqlite/set-session-title-if-blank!
                      store
                      (:id titled-session)
                      "Generated"))))
      (finally
        (io/delete-file path true)))))

(deftest sqlite-session-list-follows-latest-message-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        first-session (sqlite/create-session! store "first")
        second-session (sqlite/create-session! store "second")]
    (try
      (sqlite/append-message! store (:id first-session) "user" "latest activity")
      (is (= [(:id first-session) (:id second-session)]
             (mapv :id (sqlite/list-sessions store))))
      (finally
        (io/delete-file path true)))))

(deftest sqlite-rejects-unversioned-existing-schema-test
  (let [path (temp-db-path)]
    (Class/forName "org.sqlite.JDBC")
    (with-open [conn (DriverManager/getConnection (sqlite/jdbc-url path))]
      (with-open [stmt (.createStatement conn)]
        (.execute stmt "CREATE TABLE sessions (
                          id TEXT PRIMARY KEY,
                          title TEXT,
                          created_at TEXT NOT NULL
                        );")
        (.execute stmt "CREATE TABLE messages (
                          id INTEGER PRIMARY KEY AUTOINCREMENT,
                          session_id TEXT NOT NULL,
                          role TEXT NOT NULL,
                          content TEXT NOT NULL,
                          created_at TEXT NOT NULL
                        );")
        (.execute stmt "CREATE TABLE completions (
                          id INTEGER PRIMARY KEY AUTOINCREMENT,
                          session_id TEXT,
                          provider TEXT NOT NULL,
                          model TEXT,
                          prompt TEXT,
                          response TEXT,
                          created_at TEXT NOT NULL
                        );")))
    (let [err (try
                (sqlite/create-store {:path path})
                nil
                (catch clojure.lang.ExceptionInfo e
                  e))]
      (is (some? err))
      (is (= :migration-drift (:type (ex-data err))))
      (is (= :unversioned-schema (:reason (ex-data err)))))
    (io/delete-file path true)))

(deftest sqlite-migration-drift-reports-reset-files-test
  (let [path (temp-db-path)]
    (Class/forName "org.sqlite.JDBC")
    (with-open [conn (DriverManager/getConnection (sqlite/jdbc-url path))
                stmt (.createStatement conn)]
      (.execute stmt "CREATE TABLE schema_migration_meta (
                        version INTEGER PRIMARY KEY,
                        name TEXT NOT NULL,
                        checksum TEXT NOT NULL,
                        irreversible INTEGER NOT NULL,
                        applied_at TEXT NOT NULL
                      );")
      (.execute stmt "INSERT INTO schema_migration_meta
                      (version, name, checksum, irreversible, applied_at)
                      VALUES (999, 'drift', 'bad', 1, '2026-01-01T00:00:00Z');"))
    (let [err (try
                (sqlite/create-store {:path path})
                nil
                (catch clojure.lang.ExceptionInfo e
                  e))]
      (is (some? err))
      (is (re-find #"SQLite migration drift detected" (.getMessage err)))
      (is (= :migration-drift (:type (ex-data err))))
      (is (some #(= path %) (:files-to-delete (ex-data err)))))
    (io/delete-file path true)))

(deftest sqlite-migration-drift-can-reset-destructively-test
  (let [path (temp-db-path)]
    (Class/forName "org.sqlite.JDBC")
    (with-open [conn (DriverManager/getConnection (sqlite/jdbc-url path))
                stmt (.createStatement conn)]
      (.execute stmt "CREATE TABLE schema_migration_meta (
                        version INTEGER PRIMARY KEY,
                        name TEXT NOT NULL,
                        checksum TEXT NOT NULL,
                        irreversible INTEGER NOT NULL,
                        applied_at TEXT NOT NULL
                      );")
      (.execute stmt "INSERT INTO schema_migration_meta
                      (version, name, checksum, irreversible, applied_at)
                      VALUES (999, 'drift', 'bad', 1, '2026-01-01T00:00:00Z');"))
    (let [store (sqlite/create-store {:path path
                                      :destructive-reset-on-drift? true})]
      (is (= sqlite/latest-schema-version (sqlite/schema-version store)))
      (is (true? (:healthy (sqlite/health-check store))))
      (sqlite/close-store! store))
    (io/delete-file path true)))

(deftest sqlite-foreign-keys-are-enforced-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})]
    (try
      (let [err (try
                  (sqlite/append-message! store "missing-session" "user" "hello")
                  nil
                  (catch java.sql.SQLException e
                    e))]
        (is (some? err)))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest sqlite-select-value-returns-first-column-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})]
    (try
      (is (= 42
             (sqlite-common/with-connection
               store
               #(sqlite-common/select-value % ["SELECT 42 AS n"]))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest sqlite-memory-search-uses-fts-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        session (sqlite/create-session! store "fts")]
    (try
      (sqlite/append-message! store (:id session) "user" "alpha gap beta")
      (sqlite/log-event! store {:event-type :memory.marker
                                :entity-type :session
                                :entity-id (:id session)
                                :payload {:text "gamma gap delta"}})
      (is (= ["alpha gap beta"]
             (mapv :content (sqlite/search-messages store "alpha beta"))))
      (is (= ["memory.marker"]
             (mapv :event-type (sqlite/search-events store "gamma delta"))))
      (finally
        (io/delete-file path true)))))

(deftest sqlite-message-search-filters-time-and-gets-full-message-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        chat-session (sqlite/create-session! store "chat-title")
        cron-session (sqlite/create-session! store "cron-title" {:kind :cron})]
    (try
      (let [first-message (with-redefs [util/now-instant (constantly (java.time.Instant/parse "2026-09-06T00:00:01Z"))]
                            (sqlite/append-message! store (:id chat-session) "user" "first full message"))
            second-message (with-redefs [util/now-instant (constantly (java.time.Instant/parse "2026-09-06T00:00:02Z"))]
                             (sqlite/append-message! store (:id cron-session) "assistant" "second full message"))
            tool-message (sqlite/append-message! store (:id chat-session) "tool" "private tool payload")
            rows (sqlite/search-messages store ""
                                         {:since (:created-at first-message)
                                          :until (:created-at second-message)
                                          :session-kind :chat
                                          :include-tool-results? false
                                          :limit 100})]
        (is (= [(:id first-message)] (mapv :id rows)))
        (is (= {:session-id (:id chat-session)
                :session-kind :chat
                :session-title "chat-title"
                :role "user"
                :content "first full message"}
               (select-keys (first rows)
                            [:session-id :session-kind :session-title :role :content])))
        (is (= "first full message"
               (:content (sqlite/get-search-message store (:id first-message)))))
        (is (nil? (sqlite/get-search-message store (:id first-message)
                                             {:session-id (:id cron-session)})))
        (is (nil? (sqlite/get-search-message store (:id tool-message)))))
      (finally
        (io/delete-file path true)))))

(deftest sqlite-todo-list-flow-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})]
    (try
      (let [saved (sqlite/save-todo-list!
                   store
                   {:thread-id "thread-1"
                    :description "Implementation checklist"
                    :todos [{:content "Add migration"
                             :description "Include FTS for item notes"
                             :status :pending
                             :priority :high}]
                    :metadata {:source "test"}})
            before-updated-at (:updated-at saved)
            _ (Thread/sleep 2)
            updated (sqlite/save-todo-list!
                     store
                     {:thread-id "thread-1"
                      :slug "default"
                      :description "Updated checklist"
                      :todos [{:content "Add migration"
                               :description "FTS note retained"
                               :status "completed"
                               :priority "high"}]
                      :metadata {:source "updated"}})
            found (sqlite/get-todo-list store {:thread-id "thread-1"
                                               :slug "default"})
            search-results (sqlite/search-todo-lists store "retained" {:thread-id "thread-1"})]
        (is (:created? saved))
        (is (false? (:created? updated)))
        (is (= (:id saved) (:id updated)))
        (is (not= before-updated-at (:updated-at updated)))
        (is (= "FTS note retained" (get-in found [:todos 0 :description])))
        (is (= ["default"] (mapv :slug search-results)))
        (is (= 1 (sqlite/count-todo-lists store)))
        (with-open [conn (DriverManager/getConnection (sqlite/jdbc-url path))
                    stmt (.createStatement conn)
                    rs (.executeQuery stmt "SELECT count(*) FROM todo_items")]
          (.next rs)
          (is (= 1 (.getInt rs 1)))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest private-memory-store-keeps-one-database-throughout-its-lifetime
  (let [store (sqlite/create-store {:path ":memory:" :maximum-pool-size 2 :evict-on-close? true})]
    (try
      (let [session (sqlite/create-session! store "in memory")
            started (promise)
            reader (sqlite-common/with-connection
                    store
                    (fn [_]
                      (let [task (future (deliver started true) (sqlite/get-session store (:id session)))]
                        (is (deref started 2000 false))
                        (is (= :waiting (deref task 100 :waiting)))
                        task)))]
        (is (= session (deref reader 2000 nil))))
      (finally (sqlite/close-store! store)))))

(deftest bounded-transcript-and-idle-reads-preserve-display-order
  (let [store (sqlite/create-store {:path ":memory:"})
        sid (:id (sqlite/create-session! store "timeline"))]
    (try
      (sqlite/append-message! store sid "user" "old")
      (let [queued (sqlite/append-message! store sid "user" "queued"
                                           {:metadata {:activated-at "2100-01-01T00:00:00Z"}})
            answer (sqlite/append-message! store sid "assistant" "answer"
                                           {:content-blocks [{:type :text :text "answer"}]})]
        (sqlite/append-message! store sid "tool" "tool")
        (sqlite/append-message! store (:id (sqlite/create-session! store "other")) "user" "other")
        (is (= ["tool" "queued"] (mapv :content (sqlite/recent-transcript store sid {:limit 2}))))
        (is (= ["answer" "queued"]
               (mapv :content (sqlite/recent-transcript store sid {:limit 2 :dialogue-only? true}))))
        (let [page (sqlite/list-messages-after store sid {:after-id (:id queued) :through-id (:id answer)})]
          (is (= ["answer"] (mapv :content page)))
          (is (= "answer" (get-in page [0 :content-blocks 0 :text]))))
        (is (empty? (sqlite/list-messages-after store sid {:after-id 100000}))))
      (finally (sqlite/close-store! store)))))

(deftest transcript-order-with-mixed-fractional-precision
  (let [store (sqlite/create-store {:path ":memory:"})
        sid (:id (sqlite/create-session! store "precision"))]
    (try
      (doseq [[stamp text] [["2026-12-12T01:02:03Z" "first"]
                            ["2026-12-12T01:02:03.123Z" "second"]
                            ["2026-12-12T01:02:03.123001Z" "third"]
                            ["2026-12-12T01:02:03.123001010Z" "fourth"]]]
        (with-redefs [util/now-instant (constantly (java.time.Instant/parse stamp))]
          (sqlite/append-message! store sid "assistant" text)))
      (is (= ["third" "fourth"]
             (mapv :content (sqlite/recent-transcript store sid {:limit 2}))))
      (doseq [query ["" "second"]]
        (is (= ["second"]
               (mapv :content
                     (sqlite/search-messages store query
                                             {:since "2026-12-12T01:02:03.123Z"
                                              :until "2026-12-12T01:02:03.123001Z"})))))
      (finally (sqlite/close-store! store)))))

(deftest telegram-upgrade-keeps-only-unambiguous-history-with-the-original-bot
  (let [path (temp-db-path)
        old (filterv #(<= (:version %) 28) migrations/migration-descriptors)]
    (try
      (let [sessions (with-redefs [migrations/migration-descriptors old
                                   migrations/latest-schema-version 28]
                       (let [store (sqlite/create-store {:path path})]
                         (try
                           (mapv (fn [[key requests]]
                                   (let [id (:session-id (sqlite/ensure-channel-session!
                                                          store {:source :telegram :external-chat-id key
                                                                 :title "Legacy Telegram"}))]
                                     (doseq [request requests]
                                       (requests/admit! store (requests/new-owner) id request "input"))
                                     id))
                                 [["100:4" ["telegram:321:1" "telegram:321:2"]]
                                  ["200" ["telegram:321:3" "telegram:789:4"]]
                                  ["300" []]])
                           (finally (sqlite/close-store! store)))))
            upgraded (sqlite/create-store {:path path})]
        (try
          (is (= sessions (mapv #(:session-id (sqlite/get-channel-session-mapping upgraded :telegram %))
                                ["bot:321:100:4" "200" "300"])))
          (is (nil? (sqlite/get-channel-session-mapping upgraded :telegram "100:4")))
          (is (nil? (sqlite/get-channel-session-mapping upgraded :telegram "bot:789:200")))
          (finally (sqlite/close-store! upgraded))))
      (finally (io/delete-file path true)))))
