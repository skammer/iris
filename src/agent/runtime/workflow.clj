(ns agent.runtime.workflow
  "Run only missing, restartable phases and commit their outputs before returning."
  (:require
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.workflows :as workflows]
   [agent.runtime.cancel :as cancel]
   [clojure.java.io :as io]))

(def ^:private tool-scope-keys
  [:permission-profile :permissions :allowed-tools :workspace-root :working-dir
   :tool-scopes :scopes :user :delegated?])

(defn workspace-path [context]
  (some-> (:workspace-root context) io/file .getCanonicalPath))

(defn for-tool!
  [store kind input context scope]
  (when (and (requests/durable-store? store)
             (:session-id context) (:request-id context) (:request-attempt-id context)
             (some? (:tool-step context)) (:tool-call-id context))
    (let [recovery (::recovery context)
          saved-scope (assoc (merge (select-keys context tool-scope-keys) scope)
                             :workspace-path (workspace-path context))]
      (when (and recovery (or (not= kind (:kind recovery)) (not= input (:input recovery))))
        (throw (ex-info "Recovered workflow no longer matches the recorded call" {:type :claim-conflict})))
      {:store store
       :row (or recovery (workflows/begin! store kind context input saved-scope))
       :recovering? (boolean recovery)
       :with-recovery-claim (::with-recovery-claim context)
       :cancellation-token (:cancellation-token context)})))

(defn run-phase!
  [{:keys [store row cancellation-token recovering? with-recovery-claim] :as workflow} phase run!]
  (cancel/throw-if-cancelled! cancellation-token)
  (if-not workflow
    (run!)
    (let [id (:id row)
          recovery-claim? (and recovering? (= :result phase))
          claim! #(workflows/claim! store id phase recovery-claim?)
          {:keys [status claim-token result]} (if (and recovery-claim? with-recovery-claim)
                                               (with-recovery-claim claim!)
                                               (claim!))]
      (case status
        :completed result
        :cancelled (throw (cancel/cancelled-error))
        :claimed
        (let [output (try
                       (let [result (run!)]
                         (cancel/throw-if-cancelled! cancellation-token)
                         result)
                       (catch Exception e
                         (if (or (cancel/cancelled? cancellation-token) (= :chat-cancelled (:type (ex-data e))))
                           (workflows/settle! store id phase claim-token :cancelled nil)
                           (workflows/release! store id phase claim-token))
                         (cancel/throw-if-cancelled! cancellation-token)
                         (throw e)))]
          (workflows/settle! store id phase claim-token :completed output))))))
