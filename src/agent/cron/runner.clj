(ns agent.cron.runner
  "Executes a claimed cron run through the normal persisted chat path."
  (:require
   [agent.chat :as chat]
   [agent.cron.store :as store]
   [agent.llm.service :as llm-service]
   [agent.logging :as logging]
   [agent.util :as util]
   [clojure.string :as str]))

(defn- emit! [system event-type run payload]
  (when-let [sink (:event-sink system)]
    (sink {:event-type event-type :entity-type :cron-run :entity-id (:id run)
           :request-id (:request-id run) :payload payload})))

(defn- bounded [value max-chars]
  (util/truncate (or value "") max-chars #(str "\n[truncated " % " chars]")))

(defn- final-output [result]
  (when-not (and (:result-submitted? result)
                 (string? (:content result))
                 (not (str/blank? (:content result))))
    (throw (ex-info "cron completion missing return_result submission"
                    {:type :cron-result-missing})))
  (:content result))

(defn- terminal-error [result]
  (let [reason (:stop-reason result)
        approval-ids (keep :id (:approvals result))]
    (when-not (= :completed reason)
      (str "agent stopped with " (name (or reason :error))
           (when (seq approval-ids)
             (str "; approval IDs: " (str/join ", " approval-ids)))))))

(defn- contextual-prompt [run snapshot]
  (str "Cron execution context:\n"
       "- reference-time-utc: " (:scheduled-for run) "\n"
       "- timezone: " (:timezone snapshot) "\n"
       "- trigger: " (name (:trigger run)) "\n\n"
       "Task:\n" (:prompt snapshot) "\n\n"
       "Delivery protocol:\n"
       "- Call return_result with the COMPLETE final Markdown in md. This ends the task immediately; there is no next turn.\n"
       "- Only md is delivered; ordinary assistant text is not delivered.\n"
       "- A single call must contain the entire result. Split only if ALL parts are calls in the SAME response; they are joined in call order with a blank line.\n"
       "- Do not mix return_result with other tools. Do not add delivery markers or wrappers."))

(defn execute! [system run]
  (let [snapshot (:snapshot run)
        timeout-ms (* 1000 (long (get-in system [:config :cron :run-timeout-seconds] 1800)))
        cancellation (atom false)
        provider (llm-service/create-llm-provider-with-override
                  (:llm (:config system))
                  {:provider (some-> (:provider snapshot) keyword)
                   :model (:model snapshot)})
        allowed-tools (set (map #(if (keyword? %) % (keyword %)) (:allowed-tools snapshot)))
        allowed-actions (into {} (map (fn [[k v]] [(keyword k) (set (map keyword v))]))
                              (:allowed-actions snapshot))
        max-chars (long (get-in system [:config :cron :output-max-chars] 200000))]
    (when-not (store/mark-run-started! (:store system) (:id run))
      (throw (ex-info "Cron run could not acquire execution" {:type :run-not-active :run-id (:id run)})))
    (emit! system :cron.run.started run {:job-id (:job-id run) :session-id (:session-id run)})
    (let [task (future
                 (chat/run! system
                   {:messages [{:role "user" :content (contextual-prompt run snapshot)}]
                    :session-id (:session-id run)
                    :request-id (:request-id run)
                    :cancellation-token cancellation
                    :model (:model snapshot)
                    :provider-config provider
                    :permission-profile :cron
                    :allowed-tools allowed-tools
                    :allowed-actions allowed-actions
                    :context {:cron-run-id (:id run)
                              :permissions (set (map keyword (:permissions snapshot)))
                              :allowed-tools allowed-tools
                              :allowed-actions allowed-actions}}))
          result (deref task timeout-ms ::timeout)]
      (if (= ::timeout result)
        (do
          (reset! cancellation true)
          (future-cancel task)
          (chat/cancel-request! system (:session-id run) (:request-id run))
          (let [message (str "run timed out after " (quot timeout-ms 1000) " seconds")]
            (store/finish-run! (:store system) (:id run) :failed {:error message})
            (emit! system :cron.run.failed run {:error message})))
        (let [usage (:usage result)
              terminal-error* (terminal-error result)
              output (bounded (if terminal-error*
                                (:content result)
                                (final-output result))
                              max-chars)]
          (if terminal-error*
            (let [status (if (= :cancelled (:stop-reason result)) :cancelled :failed)]
              (store/finish-run! (:store system) (:id run) status
                                 {:output output :error terminal-error* :usage usage})
              (emit! system (if (= :cancelled status) :cron.run.cancelled :cron.run.failed)
                     run {:error terminal-error* :usage usage}))
            (do
              (store/finish-run! (:store system) (:id run) :succeeded
                                 (cond-> {:output output :usage usage}
                                   (= :never (some-> snapshot :notification :policy keyword))
                                   (assoc :notification-status :not-configured)))
              (emit! system :cron.run.succeeded run {:output-chars (count output) :usage usage})))))
      (store/get-run (:store system) (:id run)))))

(defn execute-safely! [system run]
  (try
    (execute! system run)
    (catch Throwable e
      (let [message (bounded (.getMessage e) 4000)]
        (when (and (not= :run-not-active (:type (ex-data e)))
                   (try
                     (store/finish-run! (:store system) (:id run) :failed {:error message})
                     (catch Exception _ nil)))
          (emit! system :cron.run.failed run {:error message}))
        (logging/log-error! :agent.cron/run-failed e {:run-id (:id run) :job-id (:job-id run)})
        (store/get-run (:store system) (:id run))))))

(defn recover-settled-output! [store config]
  (let [max-chars (long (or (:output-max-chars config) 200000))]
    (doseq [{:keys [run result]} (store/recoverable-results store)
            :when (and (= "completed" (:stop-reason result)) (not (str/blank? (:content result))))]
      (try
        (store/finish-run! store (:id run) :succeeded
                           {:output (bounded (:content result) max-chars) :usage (:usage result)})
        (catch clojure.lang.ExceptionInfo error
          (when-not (= :run-not-active (:type (ex-data error))) (throw error)))))))
