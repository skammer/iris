(ns agent.ui.cron
  "Server-rendered Cron workspace."
  (:require
   [agent.cron.schedule :as schedule]
   [agent.cron.service :as cron]
   [agent.ui.render :as render])
  (:import
   (java.time DayOfWeek LocalDate YearMonth ZonedDateTime)
   (java.time.format DateTimeFormatter)
   (java.time.temporal TemporalAdjusters)
   (java.util Locale)))

(defn- schedule-label [{:keys [kind expression at every-seconds]}]
  (case (some-> kind keyword)
    :cron expression
    :at (str "once · " at)
    :interval (str "every " every-seconds "s")
    "-"))

(defn- target-label [notification]
  (let [target (:target notification)]
    (if target
      (str (name (keyword (:adapter target))) ":" (:recipient target))
      "local only")))

(def ^:private tabs [[:stats "Stats"] [:jobs "Jobs"] [:runs "Runs"] [:new "New job"]])

(def ^:private day-label-formatter
  (DateTimeFormatter/ofPattern "EEE dd" Locale/ENGLISH))
(def ^:private month-label-formatter
  (DateTimeFormatter/ofPattern "MMMM yyyy" Locale/ENGLISH))
(def ^:private time-label-formatter (DateTimeFormatter/ofPattern "HH:mm"))
(def ^:private max-exact-daily-occurrences 24)
(def ^:private max-visible-gantt-markers 10)

(defn- display-zone [system]
  (schedule/timezone! (get-in system [:config :cron :timezone] "UTC")))

(defn- parse-anchor-date [value zone]
  (try
    (if value (LocalDate/parse value) (LocalDate/now zone))
    (catch Exception _ (LocalDate/now zone))))

(defn- start-of-week [date]
  (.with date (TemporalAdjusters/previousOrSame DayOfWeek/MONDAY)))

(defn- day-window [date zone]
  (let [start (.toInstant (.atStartOfDay date zone))]
    [start (.toInstant (.atStartOfDay (.plusDays date 1) zone))]))

(defn- day-occurrences [job date zone]
  (let [[start end] (day-window date zone)]
    (loop [cursor (.minusNanos start 1)
           occurrences []]
      (if-let [fire (schedule/next-fire (:schedule job) (:timezone job) cursor)]
        (if (.isBefore fire end)
          (if (>= (count occurrences) max-exact-daily-occurrences)
            {:occurrences occurrences :overflow? true}
            (recur fire (conj occurrences (ZonedDateTime/ofInstant fire zone))))
          {:occurrences occurrences :overflow? false})
        {:occurrences occurrences :overflow? false}))))

(defn- occurrence-count [{:keys [occurrences overflow?]}]
  (str (count occurrences) (when overflow? "+")))

(defn- occurrence-label [{:keys [occurrences overflow?] :as summary}]
  (cond
    overflow? (str (occurrence-count summary) "×")
    (= 1 (count occurrences)) (.format time-label-formatter (first occurrences))
    :else (str (count occurrences) "×")))

(defn- gantt-marker [job occurrence]
  (let [second-of-day (.toSecondOfDay (.toLocalTime occurrence))
        left (* 100.0 (/ second-of-day 86400.0))]
    [:i.cron-gantt__marker
     {:style (String/format Locale/ROOT "left: %.4f%%" (object-array [left]))
      :title (str (:name job) " · " (.format time-label-formatter occurrence)
                  " · " (:timezone job))}]))

(defn- stats-url [view date limit]
  (str "/ui/cron?tab=stats&view=" (name view) "&date=" date "&limit=" limit))

(defn- schedule-view-controls [view anchor limit zone]
  (let [month? (= :calendar view)
        previous (if month? (.minusMonths anchor 1) (.minusWeeks anchor 1))
        next (if month? (.plusMonths anchor 1) (.plusWeeks anchor 1))]
    [:div.cron-schedule-controls
     [:div.ui-segmented {:role "group" :aria-label "Schedule view"}
      (for [[candidate label] [[:week "Gantt"] [:calendar "Calendar"]]]
        [:button {:type "button"
                  :class (when (= candidate view) "active")
                  :aria-pressed (str (= candidate view))
                  "data-on:click" (str "@get('" (stats-url candidate anchor limit) "')")}
         label])]
     [:div.cron-schedule-nav
      [:button.btn-small {:type "button"
                          :aria-label (if month? "Previous month" "Previous week")
                          "data-on:click" (str "@get('" (stats-url view previous limit) "')")}
       "←"]
      [:button.btn-small {:type "button"
                          "data-on:click" (str "@get('" (stats-url view (LocalDate/now zone) limit) "')")}
       "Today"]
      [:button.btn-small {:type "button"
                          :aria-label (if month? "Next month" "Next week")
                          "data-on:click" (str "@get('" (stats-url view next limit) "')")}
       "→"]]]))

(defn- gantt-view [jobs anchor zone]
  (let [week-start (start-of-week anchor)
        days (mapv #(.plusDays week-start %) (range 7))
        today (LocalDate/now zone)
        header (into
                [:div.cron-gantt {:style "--cron-gantt-days: 7"}
                 [:div.cron-gantt__corner "Job"]]
                (map (fn [date]
                       [:div.cron-gantt__day-heading
                        {:class (when (= date today) "is-today")}
                        [:strong (.format day-label-formatter date)]])
                     days))
        rows (if (seq jobs)
               (mapcat
                (fn [job]
                  (into
                   [[:div.cron-gantt__job
                     {:class (str "is-" (name (:status job))) :title (:name job)}
                     [:strong (:name job)]
                     [:span (schedule-label (:schedule job))]]]
                   (map
                    (fn [date]
                      (let [summary (day-occurrences job date zone)
                            occurrences (:occurrences summary)]
                        [:div.cron-gantt__day
                         {:class (str "is-" (name (:status job)))
                          :aria-label (str (:name job) ", " date ", "
                                           (occurrence-count summary) " scheduled runs")}
                         (for [occurrence (take max-visible-gantt-markers occurrences)]
                           (gantt-marker job occurrence))
                         (when (> (+ (count occurrences) (if (:overflow? summary) 1 0))
                                  max-visible-gantt-markers)
                           [:span.cron-gantt__count
                            (str (occurrence-count summary) "×")])]))
                    days)))
                jobs)
               [[:div.cron-schedule-empty "No schedules."]])]
    [:div.cron-gantt-wrap
     (into header rows)]))

(defn- calendar-entry [job summary]
  [:div.cron-calendar__event
   {:class (str "is-" (name (:status job)))
    :title (str (:name job) " · " (schedule-label (:schedule job)) " · " (:timezone job))}
   [:span.cron-calendar__event-time (occurrence-label summary)]
   [:span.cron-calendar__event-name (:name job)]])

(defn- calendar-view [jobs anchor zone]
  (let [month (YearMonth/from anchor)
        first-day (.atDay month 1)
        leading (dec (.getValue (.getDayOfWeek first-day)))
        day-count (.lengthOfMonth month)
        total (+ leading day-count)
        cell-count (* 7 (long (Math/ceil (/ total 7.0))))
        dates (vec (concat (repeat leading nil)
                           (map #(.atDay month %) (range 1 (inc day-count)))
                           (repeat (- cell-count total) nil)))
        today (LocalDate/now zone)]
    [:div.cron-calendar-wrap
     [:div.cron-calendar
      (for [label ["Mon" "Tue" "Wed" "Thu" "Fri" "Sat" "Sun"]]
        [:div.cron-calendar__weekday label])
      (for [date dates]
        (if-not date
          [:div.cron-calendar__day.cron-calendar__day--outside]
          (let [events (keep (fn [job]
                               (let [summary (day-occurrences job date zone)]
                                 (when (or (seq (:occurrences summary)) (:overflow? summary))
                                   [job summary])))
                             jobs)]
            [:div.cron-calendar__day {:class (when (= date today) "is-today")}
             [:time {:datetime (str date)} (.getDayOfMonth date)]
             [:div.cron-calendar__events
              (for [[job summary] events]
                (calendar-entry job summary))]])))]]))

(defn- schedule-panel [system jobs view anchor limit]
  (let [zone (display-zone system)
        view* (if (= :calendar view) :calendar :week)
        anchor* (parse-anchor-date anchor zone)
        week-start (start-of-week anchor*)
        title (if (= :calendar view*)
                (.format month-label-formatter (YearMonth/from anchor*))
                (str (.format day-label-formatter week-start) " — "
                     (.format day-label-formatter (.plusDays week-start 6))))]
    [:section.panel.cron-schedule-panel
     [:div.panel-head.cron-schedule-head
      [:div [:h2 title]
       [:small (str "Displayed in " zone)]]
      (schedule-view-controls view* anchor* limit zone)]
     (if (= :calendar view*)
       (calendar-view jobs anchor* zone)
       (gantt-view jobs anchor* zone))]))

(defn- tab-link [tab label active-tab limit]
  [:button.cron-tab
   {:type "button"
    :class (when (= tab active-tab) "cron-tab--active")
    :role "tab"
    :aria-selected (str (= tab active-tab))
    "data-on:click" (str "@get('/ui/cron?tab=" (name tab) "&limit=" limit "')")}
   label])

(defn- action-form [job action label]
  [:form.cron-inline-form
   {:method "post"
    "data-on:submit" "@post('/ui/cron/action', {contentType: 'form', retry: 'never'})"}
   [:input {:type "hidden" :name "id" :value (:id job)}]
   [:input {:type "hidden" :name "revision" :value (:revision job)}]
   [:input {:type "hidden" :name "action" :value action}]
   [:input {:type "hidden" :name "cron_tab" :value "jobs"}]
   [:button.btn-small {:type "submit"} label]])

(defn- edit-job-button [job label class]
  [:button {:type "button" :class class
            :aria-haspopup "dialog" :aria-controls "cron-editor"
            :data-edit-job (:id job) :data-job-name (:name job)
            "data-on:click" (str "@get('/ui/cron/jobs/" (:id job) "/detail', {retry: 'never'})")}
   label])

(defn- editor-dialog []
  [:dialog#cron-editor.cron-dialog {:aria-labelledby "cron-editor-title"}
   [:header.cron-dialog__header
    [:h2#cron-editor-title "Edit job"]
    [:button {:type "button" :data-close-editor true :aria-label "Close editor"} "Close"]]
   [:div.cron-dialog__body]])

(defn- jobs-table [jobs limit]
  (if (empty? jobs)
    [:div.cron-empty
     [:strong "No cron jobs."]
     [:button {:type "button" "data-on:click" (str "@get('/ui/cron?tab=new&limit=" limit "')")}
      "Create first job"]]
    [:div.cron-table-wrap
     [:table.ui-table.cron-table.cron-jobs
      [:thead [:tr (for [title ["Job" "Status" "Schedule" "Next" "Last" "Delivery" "Actions"]]
                     [:th title])]]
      [:tbody
       (for [job jobs]
         [:tr {:class (when (= :active (:status job)) "cron-row--active")}
          [:td (edit-job-button job (:name job) "cron-job-link")
           [:small {:title (:id job)} (str "r" (:revision job) " · " (subs (:id job) 0 (min 8 (count (:id job)))))]]
          [:td [:span.status-badge {:class (str "status-badge--" (name (:status job)))}
                (name (:status job))]]
          [:td {:data-label "Schedule"} [:span (schedule-label (:schedule job))] [:small (:timezone job)]]
          [:td {:data-label "Next"} (or (:next-run-at job) "—")]
          [:td {:data-label "Last"} [:span (or (some-> (:last-run-status job) name) "—")]
           [:small (or (:last-run-at job) "never")]]
          [:td {:data-label "Delivery"} [:span (name (keyword (get-in job [:notification :policy] :never)))]
           [:small (target-label (:notification job))]]
          [:td
           [:div.cron-actions
            (edit-job-button job "Edit" "btn-small cron-primary")
            (if (= :active (:status job))
              (action-form job "pause" "Pause")
              (action-form job "resume" "Resume"))
            (action-form job "run" "Run now")]]])]]]))

(defn- configured-model-pairs [system]
  (for [[provider {:keys [models]}] (get-in system [:llm-registry :providers])
        model models]
    [(str (name provider) "|" (:model-id model))
     (str (name provider) "/" (:model-id model))]))

(defn- default-model-label [system]
  (let [cron-cfg (get-in system [:config :cron])
        llm-cfg (get-in system [:config :llm])
        provider (or (:provider cron-cfg) (:active-provider llm-cfg))
        model (or (:model cron-cfg) (get-in llm-cfg [:providers provider :model]))]
    (str "Cron default (" (name provider) "/" model ")")))

(defn- job-fields [system job]
  (let [schedule (:schedule job)
        kind (keyword (or (:kind schedule) :cron))
        policy (keyword (get-in job [:notification :policy] :never))
        pinned (when (:provider job) (str (name (:provider job)) "|" (:model job)))
        pairs (configured-model-pairs system)
        profiles (keys (get-in system [:config :tools :profiles]))]
    [:div.cron-fields
     [:label [:span "Name"]
      [:input {:name "name" :value (:name job) :required true :placeholder "Daily report"}]]
     [:label [:span "Prompt"]
      [:textarea {:name "prompt" :required true :rows 5 :placeholder "What should Iris do?"} (:prompt job)]]
     [:fieldset.cron-form-grid
      [:legend "Schedule"]
      [:label [:span "Schedule type"]
       [:select {:name "schedule_kind"}
        (for [[value label] [[:cron "Cron"] [:at "Once"] [:interval "Every"]]]
          [:option {:value (name value) :selected (= kind value)} label])]]
      [:label [:span "Timezone"]
       [:input {:name "timezone" :required true :value (or (:timezone job) (get-in system [:config :cron :timezone]) "UTC")}]]
      [:label {:data-schedule "cron" :hidden (not= kind :cron)} [:span "Preset"]
       [:select {:name "cron_preset" :disabled (not= kind :cron)}
        [:option {:value ""} "Custom"]
        [:option {:value "0 9 * * *"} "Daily · 09:00"]
        [:option {:value "0 9 * * 1-5"} "Weekdays · 09:00"]
        [:option {:value "0 9 * * 1"} "Weekly · Monday 09:00"]]]
      [:label {:data-schedule "cron" :hidden (not= kind :cron)} [:span "Cron expression"]
       [:input {:name "cron_expression" :required true :disabled (not= kind :cron)
                :value (or (:expression schedule) "0 9 * * 1-5")}]]
      [:label {:data-schedule "at" :hidden (not= kind :at)} [:span "Once at (UTC)"]
       [:input {:name "at" :required true :disabled (not= kind :at) :value (:at schedule)
                :placeholder "YYYY-MM-DDThh:mm:ssZ"}]]
      (when (= :interval kind)
        [:input {:type "hidden" :name "anchor_at" :value (:anchor-at schedule)}])
      [:label {:data-schedule "interval" :hidden (not= kind :interval)} [:span "Every (seconds)"]
       [:input {:name "every_seconds" :type "number" :required true :disabled (not= kind :interval)
                :min "60" :value (or (:every-seconds schedule) "3600")}]]
      [:label {:data-schedule "cron interval" :hidden (= kind :at)} [:span "Occurrence limit"]
       [:input {:name "max_occurrences" :type "number" :min "1" :placeholder "Unlimited"
                :disabled (= kind :at) :value (when-not (= kind :at) (:max-occurrences job))}]]]
     [:fieldset.cron-form-grid
      [:legend "Execution & delivery"]
      [:label [:span "Tool profile"]
       [:select {:name "tool_profile"}
        [:option {:value "" :selected (nil? (:tool-profile job))} "Cron default"]
        (for [profile profiles]
          [:option {:value (name profile) :selected (= profile (:tool-profile job))} (name profile)])]]
      [:label [:span "Model"]
       [:select {:name "model_pair"}
        [:option {:value "" :selected (nil? pinned)} (default-model-label system)]
        (when (and pinned (not-any? #(= pinned (first %)) pairs))
          [:option {:value pinned :selected true} pinned])
        (for [[value label] pairs]
          [:option {:value value :selected (= value pinned)} label])]]
      [:label [:span "Notify"]
       [:select {:name "notify_policy"}
        (for [[value label] [[:never "Local only"] [:always "Telegram · always"] [:agent "Telegram · agent decides"]]]
          [:option {:value (name value) :selected (= value policy)} label])]]
      [:label {:data-telegram true :hidden (= :never policy)} [:span "Telegram chat ID"]
       [:input {:name "telegram_recipient" :required true :disabled (= :never policy)
                :value (get-in job [:notification :target :recipient])}]]]
     [:p.cron-delivery-help "Results are saved in Runs. Agent delivery sends only messages requested via cron_notify."]]))

(defn job-editor-detail-fragment [system job]
  (render/render
   (if job
     [:div.cron-job-editor__detail {:id (str "cron-job-detail-" (:id job))}
      [:form.cron-edit-form
       {:id (str "cron-edit-form-" (:id job)) :method "post"
        "data-on:submit" "@post('/ui/cron/action', {contentType: 'form', retry: 'never'})"}
       [:input {:type "hidden" :name "id" :value (:id job)}]
       [:input {:type "hidden" :name "revision" :value (:revision job)}]
       (job-fields system job)
       [:footer.cron-editor__actions
        [:div.form-error {:role "alert" :hidden true}]
        [:button.cron-primary {:type "submit" :name "action" :value "update"} "Save"]
        [:button {:type "submit" :name "action" :value "update-run"} "Save & run"]
        [:button.cron-delete-button {:type "submit" :name "action" :value "delete"} "Delete"]]]]
     [:div#cron-job-detail-missing.cron-job-editor__detail "Cron job not found."])))

(defn- duration-label [run]
  (when (and (:started-at run) (:finished-at run))
    (str (.toSeconds (java.time.Duration/between
                      (java.time.Instant/parse (:started-at run))
                      (java.time.Instant/parse (:finished-at run)))) "s")))

(defn- runs-table [runs jobs]
  (let [names (into {} (map (juxt :id :name) jobs))]
    [:div.cron-table-wrap.scroll-fade
     [:table.ui-table.cron-table
      [:thead [:tr [:th "Run"] [:th "Job"] [:th "Trigger"] [:th "Status"]
               [:th "Duration"] [:th "Notification"] [:th "Audit"]]]
      [:tbody
       (if (seq runs)
         (mapcat
          (fn [run]
            (let [result? (or (:error run) (:output run))]
              (cond->
               [[:tr.cron-run-row {:class (when result? "cron-run-row--has-result")}
                 [:td [:strong (subs (:id run) 0 8)] [:small (:scheduled-for run)]]
                 [:td (or (names (:job-id run)) (:job-id run))]
                 [:td (name (:trigger run))]
                 [:td [:span.status-badge
                       {:class (str "status-badge--" (name (:status run)))}
                       (name (:status run))]]
                 [:td (or (duration-label run) "—")]
                 [:td (name (:notification-status run))]
                 [:td.cron-audit-links
                  [:a {:href (str "/chat/" (:session-id run))} "Transcript"]
                  [:span "·"]
                  [:a {:href "/logs" :title (:request-id run)} "Logs"]]]]
                result?
                (conj
                 [:tr.cron-run-result-row
                  [:td {:colspan 7}
                   [:details.cron-run-result
                    {:id (str "cron-run-result-" (:id run))
                     "data-preserve-attr" "open"}
                    [:summary
                     {"data-on:click" (render/detail-request (str "/ui/cron/runs/" (:id run) "/detail"))}
                     "Result"]
                    [:div.cron-run-result__content
                     {:id (str "cron-run-detail-" (:id run))}
                     "Loading result…"]]]]))))
          runs)
         [:tr [:td {:colspan 7} "No runs yet."]])]]]))

(defn run-detail-fragment [run]
  (render/render
   (if run
     [:div.cron-run-result__content {:id (str "cron-run-detail-" (:id run)) :data-loaded "true"}
      (if-let [text (or (:error run) (:output run))]
        [:pre (subs text 0 (min 12000 (count text)))]
        [:span "No output."])]
     [:div#cron-run-detail-missing "Cron run not found."])))

(defn- create-form [system]
  [:form#cron-create-form.cron-editor.panel
   {:method "post"
    "data-on:submit" "@post('/ui/cron/jobs', {contentType: 'form', retry: 'never'})"}
   [:h2 "Create job"]
   (job-fields system nil)
   [:div#cron-preview.cron-preview "Preview schedule before saving."]
   [:footer.cron-editor__actions
    [:div.form-error {:role "alert" :hidden true}]
    [:button {:type "button"
              "data-on:click" "@post('/ui/cron/preview', {contentType: 'form', selector: '#cron-create-form'})"}
     "Preview next runs"]
    [:button.cron-primary {:type "submit"} "Create job"]]])

(defn- summary-node
  ([health limit tab] (summary-node health limit tab :week nil))
  ([health limit tab view anchor]
  [:section#cron-summary.panel.cron-summary
   {"data-on-interval__duration.15s" (str "@get('/ui/cron/status?tab=" (name tab)
                                               "&limit=" limit
                                               (when (= :stats tab)
                                                 (str "&view=" (name (or view :week))
                                                      (when anchor (str "&date=" anchor))))
                                               "')")}
   [:div.panel-head
    [:div [:h2 "Cron jobs"]]
    [:div.panel-head__form
     [:span.status-badge {:class (if (:running health) "status-badge--active" "status-badge--paused")}
      (if (:running health) "running" "stopped")]
     [:button {:type "button"
               "data-on:click" (str "@get('/ui/cron?tab=" (name tab) "&limit=" limit
                                    (when (= :stats tab)
                                      (str "&view=" (name (or view :week))
                                           (when anchor (str "&date=" anchor))))
                                    "')")}
      "Refresh"]]]
   [:div.overview-metrics
    (for [[label value] [["Active jobs" (:active-jobs health)]
                         ["Running" (:running-runs health)]
                         ["Failures / 24h" (:recent-failures health)]
                         ["Workers" (:worker-count health)]]]
      [:div.overview-metric [:span.label label] [:strong (str (or value 0))]])]
   (when-let [error (:last-error health)] [:p.value--warn error])]))

(defn status-fragment
  ([system limit tab] (status-fragment system limit tab :week nil))
  ([system limit tab view anchor]
   (render/render (summary-node (cron/health-check (:cron-service system))
                                limit tab view anchor))))

(defn fragment
  ([system] (fragment system {:limit 20 :tab :jobs}))
  ([system {:keys [limit tab view date] :or {limit 20 tab :jobs view :week}}]
   (let [service (:cron-service system)
         tab* (if (contains? (set (map first tabs)) tab) tab :jobs)
         view* (if (= :calendar view) :calendar :week)
         health (when (= :stats tab*) (cron/health-check service))
         jobs (when (contains? #{:stats :jobs :runs} tab*)
                (cron/list-jobs service {:limit (if (= :stats tab*) 200 limit)}))
         runs (when (= :runs tab*) (cron/list-runs service nil limit))]
     (render/render
      [:section#cron-workspace.cron-workspace.scroll-fade
      (if (= :new tab*)
        {}
        (render/refresh-on-return
         (str "/ui/cron?tab=" (name tab*) "&limit=" limit "&view=" (name view*)
              (when date (str "&date=" (render/url-encode date))))))
      [:nav.cron-tabs {:role "tablist" :aria-label "Cron sections"}
       (for [[tab label] tabs] (tab-link tab label tab* limit))]
      (case tab*
        :stats [:div.cron-stats
                (summary-node health limit tab* view* date)
                (schedule-panel system jobs view* date limit)]
        :runs [:section.panel.cron-tab-panel
               [:div.panel-head
                [:div [:h2 "Recent runs"]]
                [:button {:type "button"
                          "data-on:click" (str "@get('/ui/cron?tab=runs&limit=" limit "')")}
                 "Refresh"]]
               (runs-table runs jobs)]
        :new (create-form system)
        [:section.panel.cron-tab-panel
         [:div.panel-head [:div [:h2 "Jobs"]]]
         (jobs-table jobs limit)
         (editor-dialog)])
      (when (or (= (count jobs) limit) (= (count runs) limit))
        [:button.chat-history-more
         {:type "button"
          "data-on:click" (str "@get('/ui/cron?tab=" (name tab*) "&limit="
                               (min 100 (+ limit 20)) "')")}
         "Load 20 older"])]))))
