(ns iris2-check)
(require '[agent.config :as config] :reload
         '[agent.persistence.sqlite :as sqlite] :reload
         '[agent.cron.store :as jobs] :reload
         '[agent.cron.briefing :as briefing] :reload
         '[agent.tools.common.workspace :as workspace] :reload
         '[agent.ui.memory :as ui] :reload)
(let [[path overlay] *command-line-args*
      cfg (config/load-config overlay)
      ws (get-in cfg [:tools :workspace])]
  (assert (:root ws))
  (assert (false? (get-in cfg [:memory :notes :idle-extraction :enabled])))
  (assert (false? (get-in cfg [:memory :notes :extractor :enabled])))
  (assert (false? (get-in cfg [:memory :user-profile :enabled])))
  (dotimes [_ 2]
    (let [db (sqlite/create-store {:path path :evict-on-close? true})
          system {:store db :config cfg}]
      (try
        (assert (= 30 (sqlite/schema-version db)))
        (println "Schema" (sqlite/schema-version db))
        (doseq [job (jobs/list-jobs db {}) :when (#{:iris-dream :iris-research} (:tool-profile job))]
          (let [snapshot (briefing/snapshot system job)]
            (assert (:owner-session snapshot))
            (println (:id job) (count (:prompt snapshot)) (:skip-idle snapshot))))
        (assert (seq (workspace/call! ws {:action "list"})))
        (assert (seq (ui/memory-workspace-fragment system)))
        (finally (sqlite/close-store! db))))))
(shutdown-agents)
