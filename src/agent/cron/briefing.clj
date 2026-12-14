(ns agent.cron.briefing
  "Optional prompt files and durable, per-job dialogue cursors for private jobs."
  (:require [agent.cron.store :as ledger]
            [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.conversation :as conversation]
            [agent.runtime.tokens :as tokens]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.time Instant ZoneId ZonedDateTime)))

(defn- previous [store job-id]
  (db/with-connection store
    #(db/select-one % ["SELECT output,finished_at,json_extract(snapshot_json,'$.asof') AS asof,json_extract(snapshot_json,'$.cursor') AS cursor
                        FROM cron_runs WHERE job_id=? AND status='succeeded'
                        ORDER BY finished_at DESC LIMIT 1" job-id] identity)))

(defn- private-session [store route]
  (db/with-connection store
    #(db/select-value % ["SELECT session_id FROM channel_session_mappings
                          WHERE source='telegram' AND external_chat_id=?" route])))

(defn- read-prompt [root file]
  (let [path (io/file root "prompts" file)]
    (when (or (java.nio.file.Files/isSymbolicLink (.toPath path)) (> (.length path) 32768))
      (throw (ex-info "Invalid scheduled prompt file" {:type :invalid-prompt})))
    (slurp path)))

(defn private-target! [cfg target]
  (let [{:keys [adapter recipient thread-id]} target]
    (when-not (and (pos-int? (:owner cfg))
                   (or (nil? target)
                       (and (= :telegram (keyword adapter)) (nil? thread-id)
                            (= (str recipient) (str (:owner cfg))))))
      (throw (ex-info "Private workspace requires owner destination" {:type :missing-owner})))))

(defn- recent-deliveries [store job]
  (db/with-connection store
    #(db/select-many % ["SELECT finished_at,notification_status,json_extract(notification_json,'$.content') AS content
                         FROM cron_runs WHERE job_id=? AND notification_status IN ('succeeded','unknown','pending')
                         ORDER BY created_at DESC LIMIT 10" (:id job)] identity)))

(defn- activity [store job since now]
  (db/with-connection store
    #(db/select-many % ["SELECT j.name,r.status,r.finished_at FROM cron_runs r
                         JOIN cron_jobs j ON j.id=r.job_id WHERE r.job_id<>?
                         AND r.finished_at>? AND r.finished_at<=? AND r.status<>'skipped'
                         AND j.tool_profile='iris-research'
                         ORDER BY r.finished_at DESC LIMIT 10" (:id job) since now] identity)))

(defn- step-limit [prompt profile]
  (let [limit (some->> prompt (re-find #"^@steps (\d{1,3})\s") second parse-long)]
    (max 2 (min 32 (or limit (if (= :iris-dream (keyword profile)) 24 12))))))

(defn snapshot [system job]
  (let [{:keys [root route]} (get-in system [:config :tools :workspace])
        [_ file mode] (re-matches #"@prompt ([A-Z_]+\.md) (changes|wake|always)" (:prompt job))]
    (when (and root (#{:iris-dream :iris-research} (keyword (:tool-profile job))))
      (let [store (:store system)
            session (private-session store route)
            prior (previous store (:id job))
            changes? (= mode "changes")
            cursor (or (:cursor prior)
                       (when (and session changes?)
                         (let [recent (conversation/dialogue store session {:limit 25})]
                           (when (= 25 (count recent)) (max 0 (:id (last recent))))))
                       0)
            rows (when (and session changes?)
                   (conversation/dialogue store session {:newer-than cursor :limit 24}))
            wake? (= mode "wake")
            now (Instant/now)
            hour (.getHour (ZonedDateTime/ofInstant now (ZoneId/of (:timezone job))))
            asof (str now)
            events (when wake? (activity store job (or (:asof prior) (:finished_at prior) "") asof))
            task (if file (read-prompt root file) (:prompt job))
            goal (get-in job [:origin :goal])
            resume (when goal (ledger/interrupted-step store job))
            limit (if (and (:step-limit goal) (not file))
                    (max 2 (min (:step-limit goal) 32))
                    (step-limit task (:tool-profile job)))
            last-run (some-> (:finished_at prior) Instant/parse)
            minutes (some->> (:output prior) (re-find #"(?m)^wake_minutes=(\d{1,4})\s*$") second parse-long)
            delay (min 1440 (max 30 (or minutes 180)))
            skip? (or (and changes? (empty? rows))
                      (and wake? (or (not (<= 9 hour 21))
                                     (and (empty? events) last-run (.isAfter (.plusSeconds last-run (* 60 delay)) now)))))]
        (private-target! (get-in system [:config :tools :workspace]) (get-in job [:notification :target]))
        (when-not session
          (throw (ex-info "Private conversation unavailable" {:type :missing-owner})))
        {:cursor (or (:id (last rows)) cursor)
         :skip-idle (boolean skip?)
         :asof asof
         :step-limit limit
         :owner-session session
         :goal goal
         :checkpoint resume
         :prompt (str (str/replace-first task #"^@steps \d{1,3}\s+" "")
                      "\nBudget: " limit " model calls including final return_result. Finish early. "
                      "Do not repeat a failed source. Workspace meter reports accumulated usage."
                      (when goal
                        (str "\nCompletion criterion: " (:done-when goal)
                             "\nSave a short next step with workspace checkpoint before long work. "
                             "Check persisted data before resuming. Never repeat uncertain external effects."
                             (when-let [step (or resume (when-not prior (:next-step goal)))]
                               (str "\nNext step (reference only): " step))))
                      "\nPrevious successful run: " (:finished_at prior) "\n"
                      (tokens/fit-text (or (:output prior) "") 240)
                      "\nNew messages for reference only. Use message_get for full text.\n"
                      (str/join "\n" (for [{:keys [id role content]} rows]
                                       (str "#" id " " role " " (tokens/fit-text content 320))))
                      (when (= :agent (some-> job :notification :policy keyword))
                        (str "\nPrior delivered or uncertain reports, never repeat blindly:\n"
                             (tokens/fit-text (pr-str (recent-deliveries store job)) 1400)))
                      (when wake?
                        (str "\nWake reason: " (if (seq events) "completed research" "timer")
                             "\nActivity since prior wake: " (pr-str events))))}))))
