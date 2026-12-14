(ns agent.cron.runner
  "Executes a claimed cron run through the normal persisted chat path."
  (:require
   [agent.chat :as chat]
   [agent.cron.store :as store]
   [agent.llm.service :as llm-service]
   [agent.logging :as logging]
   [agent.tools.authority :as authority]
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
        approval-ids (keep :id (:approvals result))
        denied (some (fn [receipt]
                       (when (= :cron-action-not-authorized (:error-type receipt))
                         (:reason receipt)))
                     (mapcat :receipts (rseq (vec (:trace result)))))]
    (when-not (= :completed reason)
      (or denied
          (when (= :doom-loop reason) (:content result))
          (str "agent stopped with " (name (or reason :error))
               (when (seq approval-ids)
                 (str "; approval IDs: " (str/join ", " approval-ids))))))))

(defn- contextual-prompt [run snapshot]
  (str "Cron execution context:\n"
       "- reference-time-utc: " (:scheduled-for run) "\n"
       "- timezone: " (:timezone snapshot) "\n"
       "- trigger: " (name (:trigger run)) "\n\n"
       "Task:\n" (:prompt snapshot) "\n\n"
       "Delivery protocol:\n"
       "- Call return_result with the COMPLETE final Markdown in md. This ends the task immediately; there is no next turn.\n"
       (case (some-> snapshot :notification :policy keyword)
         :agent "- Only cron_notify sends to the owner. return_result is private.\n"
         :never "- The report stays local.\n"
         "- Only md is delivered; ordinary assistant text is not delivered.\n")
       "- A single call must contain the entire result. Split only if ALL parts are calls in the SAME response; they are joined in call order with a blank line.\n"
       "- Do not mix return_result with other tools. Do not add delivery markers or wrappers."))

(defn- run-agent! [system run provider cancellation]
  (let [snapshot (:snapshot run)
        allowed-tools (set (map keyword (:allowed-tools snapshot)))
        allowed-actions (into {} (map (fn [[k v]] [(keyword k) (set (map keyword v))]))
                              (:allowed-actions snapshot))]
    (chat/run! system
               {:messages [{:role "user" :content (contextual-prompt run snapshot)}]
                :session-id (:session-id run)
                :request-id (:request-id run)
                :cancellation-token cancellation
                :model (:model snapshot)
                :provider-config provider
                :max-steps (when (:owner-session snapshot) (or (:step-limit snapshot) 12))
                :permission-profile :cron
                :allowed-tools allowed-tools
                :allowed-actions allowed-actions
                :context {:cron-run-id (:id run)
                          :scheduled-scope (authority/run-scope run)
                          :goal-run? (boolean (:goal snapshot))
                          :owner-session (:owner-session snapshot)
                          :private-worker? (boolean (:owner-session snapshot))
                          :permissions (set (map keyword (:permissions snapshot)))
                          :allowed-tools allowed-tools
                          :allowed-actions allowed-actions}})))

(defn- finish! [system run status details]
  (let [finished (store/finish-run! (:store system) (:id run) status details)
        payload (cond-> {:run-id (:id run) :job-id (:job-id run) :status status
                         :finished-at (:finished-at finished)}
                  (:output details) (assoc :output-chars (count (:output details)))
                  (:error details) (assoc :error (:error details))
                  (:usage details) (assoc :usage (:usage details)))]
    (emit! system (keyword (str "cron.run." (name status))) run payload)
    finished))

(defn execute! [system run]
  (let [snapshot (:snapshot run)
        timeout-ms (* 1000 (long (get-in system [:config :cron :run-timeout-seconds] 1800)))
        cancellation (atom false)
        provider (llm-service/create-llm-provider-with-override
                  (:llm (:config system))
                  {:provider (some-> (:provider snapshot) keyword)
                   :model (:model snapshot)})
        max-chars (long (get-in system [:config :cron :output-max-chars] 200000))]
    (when-not (store/mark-run-started! (:store system) (:id run))
      (throw (ex-info "Cron run could not acquire execution" {:type :run-not-active :run-id (:id run)})))
    (emit! system :cron.run.started run {:job-id (:job-id run) :session-id (:session-id run)})
    (let [task (future (try
                         (run-agent! system run provider cancellation)
                         (catch Exception e e)))
          result (deref task timeout-ms ::timeout)]
      (cond
        (= ::timeout result)
        (do
          (reset! cancellation true)
          (future-cancel task)
          (chat/cancel-request! system (:session-id run) (:request-id run))
          (finish! system run :failed
                   {:error (str "run timed out after " (quot timeout-ms 1000) " seconds")}))

        (instance? Exception result) (throw result)

        :else
        (if-let [error (terminal-error result)]
          (finish! system run (if (= :cancelled (:stop-reason result)) :cancelled :failed)
                   {:output (bounded (:content result) max-chars) :error (bounded error 4000) :usage (:usage result)})
          (let [output (final-output result)]
            (finish! system run :succeeded
                     (cond-> {:output (bounded output max-chars) :usage (:usage result)}
                       (and (= :never (some-> snapshot :notification :policy keyword))
                            (not (:completion-target snapshot)))
                       (assoc :notification-status :not-configured)))))))))

(defn execute-safely! [system run]
  (try
    (execute! system run)
    (catch Throwable e
      (let [message (bounded (.getMessage e) 4000)]
        (when (and (not= :run-not-active (:type (ex-data e)))
                   (try
                     (finish! system run :failed {:error message})
                     (catch Exception _ nil)))
          nil)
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
