(ns iris2-smoke)
;; Run on a verified rehearsal copy only, without starting API, polling, MCP or scheduler.
(require '[agent.system :as system] :reload
         '[agent.config :as config] :reload
         '[agent.tools.core :as tools] :reload
         '[agent.tools.service :as service] :reload
         '[agent.cron.service :as cron] :reload
         '[agent.cron.runner :as runner] :reload
         '[agent.cron.store :as jobs] :reload
         '[agent.tools.common.workspace :as workspace] :reload)
(let [dir (first *command-line-args*)
      _ (assert (re-matches #".*/backups/iris2-rehearsal\.[^/]+/verify\.[^/]+" dir))
      overlay (str dir "/workspace/iris2.edn")
      cfg (-> (config/load-config overlay)
              (assoc-in [:storage :sqlite :path] (str dir "/agent.db"))
              (assoc-in [:tools :mcp :enabled] false)
              (assoc-in [:channel-adapters :telegram :enabled] false)
              (assoc-in [:cron :run-timeout-seconds] 180))
      ws (get-in cfg [:tools :workspace])
      _ (assert (= (:root ws) (str dir "/workspace")))
      s (with-redefs [config/load-config (constantly cfg) service/start-mcp! (constantly nil)]
          (system/create-system))]
  (try
    (let [registry (:tool-registry s)
          names (set (map :name (tools/list-tools registry)))
          c (:cron-service s)
          ctx {:permissions (set (get-in cfg [:tools :permissions :chat]))
               :telegram-chat-id (:owner ws) :permission-profile :chat}
          job (tools/execute-tool registry :cronjob
                                  {:action "create" :name (str "smoke-" (random-uuid))
                                   :prompt "Read culture_calendar with workspace sql_query. Choose one upcoming city. Use workspace sql_execute to CREATE TABLE IF NOT EXISTS smoke(city TEXT PRIMARY KEY), then INSERT OR IGNORE that city into smoke. Call return_result with just the count. No web, no messages."
                                   :schedule {:kind "at" :at "in 30s"}
                                   :tool-profile "iris-research"
                                   :notification {:policy "never"}} ctx)
          _ (println "TOOLS" (filter names [:workspace :web_search :web_extract :cronjob :message_search :memory_propose_create]))
          run (cron/run-now! c (:id job))]
      (assert (not (names :memory_propose_create)))
      (assert (every? names [:workspace :cronjob :web_search :web_extract]))
      (assert (not-any? #{:bash :cronjob :cron_notify :subagent} (map keyword (get-in run [:snapshot :allowed-tools]))))
      (runner/execute-safely! s run)
      (let [result (jobs/get-run (:store s) (:id run))]
        (println "RESULT" (:status result) (:notification-status result) (:usage result))
        (assert (= :succeeded (:status result)))
        (assert (= :not-configured (:notification-status result)))
        (assert (= [[1]] (:rows (workspace/call! ws {:action "sql_query" :sql "select count(*) from smoke"}))))
        (println "AI verified")))
    (finally (system/close-system! s))))
(shutdown-agents)
