(ns agent.cron.notification
  "Adapter-neutral cron notification staging and delivery."
  (:require
   [agent.channels.core :as channels]
   [agent.cron.store :as store]
   [agent.logging :as logging]
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.requests :as requests]
   [agent.telegram.outbound :as outbound]
   [agent.telegram.api :as tg-api]
   [agent.telegram.topics :as topics]
   [clojure.string :as str]))

(def policies #{:never :always :agent})

(defn- emit! [system type run-id payload]
  (when-let [sink (:event-sink system)]
    (sink {:event-type type :entity-type :cron-run :entity-id run-id :request-id run-id
           :payload payload})))

(defn normalize
  ([notification] (normalize notification nil))
  ([notification origin]
   (let [policy (keyword (or (:policy notification) :never))
         target0 (:target notification)
         target (if (= :origin (some-> (:kind target0) keyword))
                  (when (and (:adapter origin) (:recipient origin))
                    (assoc (select-keys origin [:adapter :recipient :thread-id]) :kind :channel))
                  target0)
         target* (when target
                   (cond-> {:kind :channel
                    :adapter (some-> (:adapter target) keyword)
                    :recipient (:recipient target)}
                     (:thread-id target) (assoc :thread-id (:thread-id target))))]
     (when-not (contains? policies policy)
       (throw (ex-info "notification policy must be never, always, or agent"
                       {:type :validation-failed :field :notification.policy :value policy})))
     (when (and (not= :never policy)
                (or (nil? (:adapter target*)) (nil? (:recipient target*))))
       (throw (ex-info "notification target is required for this policy"
                       {:type :validation-failed :field :notification.target})))
     {:policy policy
      :target target*
      :notify-on-error (if (or (contains? notification :notify-on-error)
                               (contains? notification :notify_on_error))
                         (boolean (if (contains? notification :notify-on-error)
                                    (:notify-on-error notification)
                                    (:notify_on_error notification)))
                         (boolean target*))})))

(defn stage! [system run-id content]
  (let [content* (str/trim (str content))
        run (store/get-run (:store system) run-id)]
    (when-not run
      (throw (ex-info "cron run not found" {:type :not-found :run-id run-id})))
    (when-not (= :agent (some-> run :snapshot :notification :policy keyword))
      (throw (ex-info "cron_notify is unavailable for this run"
                      {:type :tool-blocked :run-id run-id})))
    (when-not (= :not-requested (:notification-status run))
      (throw (ex-info "cron notification can no longer be staged"
                      {:type :notification-state-conflict :run-id run-id})))
    (when (str/blank? content*)
      (throw (ex-info "notification content must be non-blank"
                      {:type :validation-failed :field :content})))
    (let [saved (or (store/stage-notification! (:store system) run-id {:content content*})
                    (throw (ex-info "cron notification can no longer be staged"
                                    {:type :notification-state-conflict :run-id run-id})))]
      (emit! system :cron.notification.staged run-id {:content-chars (count content*)})
      saved)))

(defn deliver! [system run-id target content]
  (let [db (:store system)
        adapter-name (some-> (:adapter target) keyword)
        adapter (channels/get-adapter (:channel-adapter-registry system) adapter-name)
        token (get-in system [:config :channel-adapters :telegram :bot-token])
        payload (cond-> {:content content :target target}
                  (and token (= :telegram adapter-name))
                  (assoc :route (str (topics/session-key (tg-api/bot-id token)
                                                        (:recipient target) (:thread-id target)))))]
    (if adapter
      (let [owner (requests/new-owner)]
        (when (store/prepare-notification! db run-id :pending (assoc payload :delivery-owner owner))
          (let [error (try
                        (channels/send-channel-message!
                         adapter
                         (channels/create-send-message content (:recipient target)
                                                       :thread-id (:thread-id target)
                                                       :metadata {:format :markdown :source :cron :run-id run-id
                                                                  :delivery-id run-id}))
                        nil
                        (catch Exception e e))
                status (if error :unknown :succeeded)
                payload (cond-> payload error (assoc :error (.getMessage ^Throwable error)))]
            (when (store/settle-notification! db run-id (:owner_id owner) status payload)
              (emit! system (if error :cron.notification.unknown :cron.notification.succeeded)
                     run-id (assoc (select-keys payload [:error]) :adapter adapter-name)))
            (when error (throw error)))))
      (let [message "Notification adapter is unavailable"]
        (when (store/prepare-notification! db run-id :failed (assoc payload :error message))
          (emit! system :cron.notification.failed run-id {:adapter adapter-name :error message}))))))

(defn- destination-key [target]
  [(some-> (:adapter target) keyword) (str (:recipient target)) (some-> (:thread-id target) str)])

(defn- report-header [run heading]
  (str "**" heading " · " (get-in run [:snapshot :name]) "**\n\n"
       (when (= :manual (:trigger run))
         (str "Run: `" (:id run) "`\n\n"))))

(defn- queue-completion! [system run report-target]
  (when-let [{:keys [recipient thread-id] :as target} (get-in run [:snapshot :completion-target])]
    (when-not (= (destination-key target) (destination-key report-target))
      (when-let [token (get-in system [:config :channel-adapters :telegram :bot-token])]
        (outbound/enqueue! (:store system) token {:chat-id recipient :thread-id thread-id}
                           (str "cron-completion-" (:id run)) :reply
                           {:text (str (get-in run [:snapshot :name]) " — "
                                       (case (:status run) :succeeded "готово." :cancelled "остановлено."
                                             "не удалось завершить."))
                            :legacy-plain? true}
                           nil)))))

(defn- quiet? [run]
  (and (get-in run [:snapshot :owner-session]) (= :scheduled (:trigger run))
       (not (<= 9 (.getHour (java.time.ZonedDateTime/now (java.time.ZoneId/of "Europe/Moscow"))) 21))))

(defn- repeated? [store run content]
  (and (get-in run [:snapshot :owner-session])
       (db/with-connection store
         #(db/select-value % ["SELECT 1 FROM cron_runs WHERE job_id=? AND id<>?
                               AND notification_status IN ('succeeded','unknown','pending')
                               AND json_extract(notification_json,'$.content')=? LIMIT 1"
                              (:job-id run) (:id run) content]))))

(defn dispatch-success! [system run output]
  (let [{:keys [policy target]} (get-in run [:snapshot :notification])
        policy* (some-> policy keyword)
        db (:store system)
        staged (some-> (store/get-run db (:id run)) :notification :content)
        content (case policy*
                  :always output
                  :agent staged
                  nil)]
    (queue-completion! system run (when content target))
    (cond
      (and content target (repeated? db run content))
      (store/prepare-notification! db (:id run) :suppressed {:reason :duplicate})
      (and content target (quiet? run)) nil
      (and content target) (deliver! system (:id run) target
                                     (if (get-in run [:snapshot :owner-session]) content
                                       (str (report-header run "Cron") content)))
      (= :never policy*) (store/prepare-notification! db (:id run) :not-configured nil)
      :else (when (store/prepare-notification! db (:id run) :suppressed nil)
              (emit! system :cron.notification.suppressed (:id run) {:reason :not-requested})))))

(defn dispatch-error! [system run error-message]
  (let [{:keys [target notify-on-error]} (get-in run [:snapshot :notification])
        report-target (when (and notify-on-error (not (get-in run [:snapshot :owner-session])) (not= :abandoned (:status run))) target)]
    (queue-completion! system run report-target)
    (if report-target
      (deliver! system (:id run) target
                (str (report-header run (str "Cron " (name (:status run))))
                     (when-not (= :manual (:trigger run)) (str "Run: `" (:id run) "`\n"))
                     "Time: " (or (:finished-at run) (:scheduled-for run)) "\n"
                     "Error: " error-message))
      (when (store/prepare-notification! (:store system) (:id run) :suppressed nil)
        (emit! system :cron.notification.suppressed (:id run) {:reason :error-notification-disabled})))))

(defn recover-deliveries! [system limit]
  (let [db (:store system)]
    (doseq [{:keys [id notification]} (store/pending-notifications db)
            :let [owner (:delivery-owner notification)]
            :when (requests/process-owner-dead? owner)]
      (let [message "Iris stopped during delivery. Verify the recipient before resending."]
        (when (store/settle-notification! db id (:owner_id owner) :unknown
                                          (assoc (dissoc notification :delivery-owner) :error message))
          (emit! system :cron.notification.unknown id {:error message}))))
    (doseq [run (store/ready-notifications db limit)]
      (try
        (if (= :succeeded (:status run))
          (dispatch-success! system run (:output run))
          (dispatch-error! system run (:error run)))
        (catch Exception error
          (logging/log-error! :agent.cron/notification-failed error {:run-id (:id run)}))))))
