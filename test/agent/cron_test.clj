(ns agent.cron-test
  (:require
   [agent.api.handlers.ui :as ui-handlers]
   [agent.channels.core :as channels]
   [agent.chat :as chat]
   [agent.chat.kernel-ops :as kernel-ops]
   [agent.chat.turn :as chat-turn]
   [agent.cron.briefing :as briefing]
   [agent.cron.notification :as cron-notification]
   [agent.cron.schedule :as schedule]
   [agent.cron.runner :as cron-runner]
   [agent.cron.service :as cron-service]
   [agent.cron.store :as cron-store]
   [agent.llm.registry :as llm-registry]
   [agent.llm.service :as llm-service]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.telegram-outbox :as telegram-outbox]
   [agent.security :as security]
   [agent.tools.authority :as authority]
   [agent.tools.common.cron :as cron-tool]
   [agent.tools.core :as tools]
   [agent.ui.cron :as ui-cron]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]])
  (:import (java.time Instant)
           (org.jsoup Jsoup)))

(defn- temp-store []
  (let [path (.getAbsolutePath (java.io.File/createTempFile "iris-cron-" ".db"))]
    {:path path :store (sqlite/create-store {:path path})}))

(defn- test-system [store]
  (let [llm-cfg {:active-provider :deepseek
                 :providers {:deepseek {:type :deepseek
                                        :model "deepseek-v4-flash"
                                        :models {"deepseek-v4-flash" {}}}}}
        config {:llm llm-cfg
                :cron {:timezone "UTC" :provider nil :model nil :tool-profile :cron-observe}
                :tools {:profiles {:cron-observe {:permissions [:filesystem-read]
                                                  :allowed-tools [:read]}}}}
        system-ref (atom nil)
        service (cron-service/create-service system-ref store (:cron config))
        system {:config config
                :store store
                :cron-service service
                :llm-registry (llm-registry/create-registry llm-cfg)
                :tool-registry (tools/create-registry)}]
    (reset! system-ref system)
    system))

(deftest cron-run-prompt-includes-reference-time-test
  (is (= (str "Cron execution context:\n"
              "- reference-time-utc: 2026-08-20T15:44:04Z\n"
              "- timezone: UTC+03:00\n"
              "- trigger: manual\n\n"
              "Task:\nSearch the last 48 hours\n\n"
              "Delivery protocol:\n"
              "- Call return_result with the COMPLETE final Markdown in md. This ends the task immediately; there is no next turn.\n"
              "- Only md is delivered; ordinary assistant text is not delivered.\n"
              "- A single call must contain the entire result. Split only if ALL parts are calls in the SAME response; they are joined in call order with a blank line.\n"
              "- Do not mix return_result with other tools. Do not add delivery markers or wrappers.")
         (#'cron-runner/contextual-prompt
          {:scheduled-for "2026-08-20T15:44:04Z" :trigger :manual}
          {:timezone "UTC+03:00" :prompt "Search the last 48 hours"}))))

(deftest cron-final-output-requires-submission-test
  (is (= "final report" (#'cron-runner/final-output
                         {:result-submitted? true :content "final report"})))
  (doseq [result [{:content "plain output"}
                  {:content "<iris-cron-final>old result</iris-cron-final>"}
                  {:result-submitted? true :content "  "}]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"missing return_result"
                         (#'cron-runner/final-output result)))))

(deftest telegram-cron-start-returns-id-and-enqueues-one-completion-with-local-report
  (let [{:keys [path store]} (temp-store)
        system (assoc-in (test-system store) [:config :channel-adapters :telegram :bot-token] "123:fixture")
        service (:cron-service system)
        tool (cron-tool/create-cronjob-tool service)
        job (cron-service/create-job! service
                                      {:name "Local-only report" :prompt "Produce a report"
                                       :schedule {:kind :cron :expression "0 9 * * *"}} {})]
    (try
      (let [result ((:execute-fn tool) {:action :run :id (:id job)}
                    {:permissions #{:cron-manage} :telegram-chat-id 345 :telegram-thread-id 67})
            run-id (:id result)]
        (is (:terminate result))
        (is (= "Запустил в фоне." (:content result)))
        (is (= :telegram (:completion result)))
        (cron-store/finish-run! store run-id :succeeded {:output "PRIVATE REPORT"})
        (cron-notification/recover-deliveries! system 32)
        (cron-notification/recover-deliveries! system 32)
        (let [delivery (telegram-outbox/claim! store "123")]
          (is (= (str "cron-completion-" run-id) (:id delivery)))
          (is (= "345" (:chat_id delivery)))
          (is (= 67 (:thread_id delivery)))
          (is (not (str/includes? (:payload_json delivery) run-id)))
          (is (not (str/includes? (:payload_json delivery) "PRIVATE REPORT"))))
        (is (nil? (telegram-outbox/claim! store "123"))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-run-persists-and-delivers-only-submitted-output-test
  (let [{:keys [path store]} (temp-store)
        system (test-system store)
        snapshot {:name "digest"
                  :prompt "Report"
                  :timezone "UTC"
                  :notification {:policy :always
                                 :target {:kind :channel :adapter :telegram :recipient "123"}}
                  :allowed-tools []
                  :allowed-actions {}
                  :permissions []}
        job (cron-store/create-job!
             store
             {:name "digest" :prompt "Report"
              :schedule {:kind :cron :expression "0 9 * * *"}
              :timezone "UTC" :status :active :notification (:notification snapshot)
              :next-run-at "2026-09-01T09:00:00Z" :created-by "test"})
        run (cron-store/claim-manual! store job {:snapshot snapshot})
        delivered (atom nil)]
    (try
      (with-redefs [llm-service/create-llm-provider-with-override (fn [& _] ::provider)
                    chat/run! (fn [& _]
                                {:content "final report"
                                 :result-submitted? true
                                 :usage {:tokens 10}
                                 :stop-reason :completed})
                    cron-notification/dispatch-success! (fn [_ _ output]
                                                          (reset! delivered output))]
        (let [finished (cron-runner/execute! system run)]
          (is (= :succeeded (:status finished)))
          (is (= "final report" (:output finished)))
          (is (nil? @delivered))
          (cron-notification/recover-deliveries! system 32)
          (is (= "final report" @delivered))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-reconciles-delivery-once-and-preserves-unknown-outcomes
  (let [{:keys [path store]} (temp-store)
        system (test-system store)
        target {:kind :channel :adapter :telegram :recipient "123"}
        snapshot {:name "delivery" :notification {:policy :always :target target}}
        job (cron-store/create-job! store {:name "delivery" :prompt "Report"
                                          :schedule {:kind :cron :expression "0 9 * * *"}
                                          :timezone "UTC" :status :active :notification (:notification snapshot)
                                          :created-by "test"})
        settled! (fn [output]
                   (let [run (cron-store/claim-manual! store job {:snapshot snapshot})]
                     (cron-store/finish-run! store (:id run) :succeeded {:output output})))
        sent (atom [])]
    (try
      (with-redefs [channels/get-adapter (constantly :telegram)
                    channels/send-channel-message! (fn [_ message]
                                                     (swap! sent conj message)
                                                     (when (str/includes? (:content message) "transport fault")
                                                       (throw (ex-info "transport fault" {}))))]
        (let [ready (cron-store/claim-manual! store job {:snapshot snapshot})
              owner (requests/new-owner)
              _ (cron-store/mark-run-started! store (:id ready))
              _ (requests/admit! store owner (:session-id ready) (:request-id ready) "probe")
              _ (requests/activate! store owner (:session-id ready) (:request-id ready))
              _ (requests/settle! store owner (:request-id ready)
                                  {:result {:content "persisted report", :result-submitted? true, :stop-reason :completed}})
              _ (cron-runner/recover-settled-output! store {})
              orphan (settled! "prior send uncertain")
              live (settled! "sending elsewhere")
              ambiguous (settled! "transport fault")
              old-owner (assoc (requests/new-owner) :owner_started_at "1970-01-01T00:00:00Z")]
          (is (cron-store/prepare-notification! store (:id orphan) :pending
                                                {:content (:output orphan) :target target :delivery-owner old-owner}))
          (is (cron-store/prepare-notification! store (:id live) :pending
                                                {:content (:output live) :target target :delivery-owner (requests/new-owner)}))
          (cron-notification/recover-deliveries! system 32)
          (cron-notification/recover-deliveries! system 32)
          (is (= {(:id ready) 1 (:id ambiguous) 1} (frequencies (map #(get-in % [:metadata :delivery-id]) @sent))))
          (is (= [:succeeded :unknown :pending :unknown]
                 (mapv #(:notification-status (cron-store/get-run store (:id %))) [ready orphan live ambiguous])))
          (is (= [:succeeded :succeeded :succeeded :succeeded]
                 (mapv #(:status (cron-store/get-run store (:id %))) [ready orphan live ambiguous])))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-ui-tabs-and-delivery-controls-test
  (let [{:keys [path store]} (temp-store)
        system (test-system store)
        job (cron-store/create-job!
             store
             {:name "daily" :prompt "Report" :schedule {:kind :cron :expression "0 9 * * *"}
              :timezone "UTC" :status :active :notification {:policy :never}
              :next-run-at "2026-08-11T09:00:00Z" :created-by "test"})
        run (cron-store/claim-manual! store job {:snapshot job})
        _ (cron-store/finish-run! store (:id run) :succeeded
                                  {:output "Full result"
                                   :notification-status :not-requested})]
    (try
      (let [jobs (Jsoup/parse (ui-cron/fragment system {:tab :jobs :limit 20}))
            runs (Jsoup/parse (ui-cron/fragment system {:tab :runs :limit 20}))
            editor (Jsoup/parse (ui-cron/job-editor-detail-fragment system job))
            actions (.select jobs "form.cron-inline-form")
            field (fn [doc field-name]
                    (.attr (.selectFirst doc (str "[name=" field-name "]")) "value"))]
        (is (= "Jobs" (.text (.select jobs "[role=tab][aria-selected=true]"))))
        (is (every? #{"true" "false"}
                    (map #(.attr % "aria-selected") (.select jobs "[role=tab]"))))
        (is (= #{"pause" "run"} (set (map #(field % "action") actions))))
        (is (every? #(= (:id job) (field % "id")) actions))
        (is (every? #(= (str (:revision job)) (field % "revision")) actions)
            "actions must carry optimistic-concurrency revisions")
        (is (empty? (.select jobs "details.cron-job-editor")))
        (is (= 1 (count (.select jobs "dialog#cron-editor"))))
        (is (= 2 (count (.select jobs "button[data-edit-job]"))))
        (is (= (str (:revision job)) (field editor "revision")))
        (is (= (:id job) (field editor "id")))
        (is (= "update" (field editor "action")))
        (is (= "cron" (.attr (.selectFirst editor "select[name=schedule_kind] option[selected]") "value")))
        (is (= "0 9 * * *" (field editor "cron_expression")))
        (is (= #{"never" "always" "agent"}
               (set (map #(.attr % "value") (.select editor "select[name=notify_policy] option")))))
        (is (= "never" (.attr (.selectFirst editor "select[name=notify_policy] option[selected]") "value")))
        (is (= "succeeded" (.text (.select runs ".cron-run-row .status-badge"))))
        (is (some? (.getElementById runs (str "cron-run-detail-" (:id run))))
            "lazy result target must correspond to the persisted run"))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-stats-renders-week-gantt-and-month-calendar-test
  (let [{:keys [path store]} (temp-store)
        system (test-system store)]
    (try
      (doseq [job [{:name "Daily report"
                    :schedule {:kind :cron :expression "0 9 * * *"}
                    :next-run-at "2026-08-10T09:00:00Z"}
                   {:name "Monthly archive"
                    :schedule {:kind :cron :expression "0 7 1 * *"}
                    :next-run-at "2026-09-01T07:00:00Z"}]]
        (cron-store/create-job!
         store
         (merge job {:prompt "Run" :timezone "UTC" :status :active
                     :notification {:policy :never} :created-by "test"})))
      (let [week-html (ui-cron/fragment system {:tab :stats :view :week
                                                 :date "2026-08-10" :limit 20})
            calendar-html (ui-cron/fragment system {:tab :stats :view :calendar
                                                     :date "2026-08-10" :limit 20})]
        (is (= "Gantt" (.text (.select (Jsoup/parse week-html) "[aria-pressed=true]"))))
        (is (= "Calendar" (.text (.select (Jsoup/parse calendar-html) "[aria-pressed=true]"))))
        (is (str/includes? week-html "cron-gantt"))
        (is (= 7 (count (re-seq #"cron-gantt__day-heading" week-html))))
        (is (str/includes? week-html "Mon 10"))
        (is (str/includes? week-html "Sun 16"))
        (is (str/includes? week-html "Daily report"))
        (is (str/includes? week-html "left: 37.5000%"))
        (is (str/includes? calendar-html "cron-calendar"))
        (is (str/includes? calendar-html "August 2026"))
        (is (str/includes? calendar-html "Monthly archive"))
        (is (str/includes? calendar-html "07:00"))
        (is (str/includes? calendar-html "view=calendar&amp;date=2026-07-10"))
        (is (str/includes? calendar-html "view=calendar&amp;date=2026-09-10")))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-ui-run-action-claims-manual-run-test
  (let [{:keys [path store]} (temp-store)
        system (test-system store)
        job (cron-store/create-job!
             store
             {:name "manual-report" :prompt "Report" :schedule {:kind :cron :expression "0 9 * * *"}
              :timezone "UTC" :status :active :notification {:policy :never}
              :next-run-at "2026-08-11T09:00:00Z" :created-by "test"})]
    (try
      (let [response (ui-handlers/cron-action
                      system
                      {:form-params {"id" (:id job)
                                     "revision" (str (:revision job))
                                     "action" "run"
                                     "cron_tab" "jobs"}})
            run (first (cron-store/list-runs store (:id job) 1))]
        (is (= 200 (:status response)))
        (is (= :manual (:trigger run)))
        (is (= :claimed (:status run)))
        (is (str/includes? (:body response) "Recent runs")))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-ui-edit-actions-use-submitter-value-test
  (let [{:keys [path store]} (temp-store)
        system (test-system store)
        job (cron-store/create-job!
             store
             {:name "editable" :prompt "Before" :schedule {:kind :cron :expression "0 9 * * *"}
              :timezone "UTC" :status :active :notification {:policy :never}
              :next-run-at "2026-09-02T09:00:00Z" :created-by "test"})
        form (fn [revision action prompt]
               {:form-params {"id" (:id job)
                              "revision" (str revision)
                              "action" action
                              "name" "editable"
                              "prompt" prompt
                              "timezone" "UTC"
                              "schedule_kind" "cron"
                              "cron_expression" "0 10 * * *"
                              "max_occurrences" ""
                              "tool_profile" ""
                              "model_pair" ""
                              "notify_policy" "never"
                              "telegram_recipient" ""}})]
    (try
      (let [save-response (ui-handlers/cron-action system (form (:revision job) "update" "Saved"))
            saved (cron-store/get-job store (:id job))
            run-response (ui-handlers/cron-action system (form (:revision saved) "update-run" "Saved and run"))
            updated (cron-store/get-job store (:id job))
            run (first (cron-store/list-runs store (:id job) 1))]
        (is (= 200 (:status save-response)))
        (is (= "Saved" (:prompt saved)))
        (is (= "0 10 * * *" (get-in saved [:schedule :expression])))
        (is (= 200 (:status run-response)))
        (is (= "Saved and run" (:prompt updated)))
        (is (= :manual (:trigger run)))
        (is (= :claimed (:status run)))
        (is (str/includes? (:body run-response) "Recent runs")))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest typed-schedule-next-fire-test
  (testing "five-field cron and timezone"
    (is (= ["2026-08-10T07:00:00Z" "2026-08-11T07:00:00Z"]
           (schedule/next-fires {:kind :cron :expression "0 9 * * 1-5"}
                                "Europe/Berlin" (Instant/parse "2026-08-07T07:00:00Z") 2))))
  (testing "anchored interval never drifts"
    (is (= "2026-08-07T04:00:00Z"
           (str (schedule/next-fire {:kind :interval :every-seconds 7200
                                     :anchor-at "2026-08-07T00:00:00Z"}
                                    "UTC" (Instant/parse "2026-08-07T02:00:01Z"))))))
  (testing "missing expression names the required field"
    (let [error (try
                  (schedule/normalize {:kind :cron :cron "0 9 * * *"})
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= "cron schedule requires schedule.expression" (.getMessage error)))
      (is (= :expression (:field (ex-data error))))))
  (testing "one shot exhausts"
    (is (nil? (schedule/next-fire {:kind :at :at "2026-08-07T01:00:00Z"}
                                  "UTC" (Instant/parse "2026-08-07T01:00:00Z"))))))

(deftest cron-tool-publishes-and-validates-typed-schedule-test
  (let [tool (cron-tool/create-cronjob-tool nil)
        validate-input (:validate-fn tool)
        description (tools/describe tool)
        schedule-json-schema (get-in description [:input-schema :properties :schedule])
        valid {:action "preview"
               :name "weekday-report"
               :prompt "Report"
               :schedule {:kind "cron" :expression "0 9 * * 1-5"}}]
    (is (= (assoc valid :action :preview) (validate-input valid)))
    (is (re-find #"expression" (pr-str schedule-json-schema)))
    (is (re-find #"Five-field UNIX cron" (pr-str schedule-json-schema)))
    (is (re-find #"inherit configured cron defaults" (:description description)))
    (is (re-find #"kind.*origin" (:description description)))
    (is (re-find #"cron_notify" (pr-str (get-in description [:input-schema :properties :notification]))))
    (let [error (try
                  (validate-input (assoc-in valid [:schedule :cron] "0 9 * * 1-5"))
                  nil
                  (catch clojure.lang.ExceptionInfo e e))]
      (is (= :validation-failed (:type (ex-data error)))))))

(deftest cron-job-defaults-and-string-overrides-test
  (let [llm-cfg {:active-provider :deepseek
                 :providers {:deepseek {:type :deepseek
                                        :model "deepseek-v4-flash"
                                        :models {"deepseek-v4-flash" {}}}}}
        system {:config {:llm llm-cfg
                         :tools {:profiles {:cron-observe {:permissions [:filesystem-read]
                                                          :allowed-tools [:read]}}}}
                :llm-registry (llm-registry/create-registry llm-cfg)
                :tool-registry (tools/create-registry)}
        service (cron-service/create-service
                 (atom system) nil
                 {:timezone "UTC" :provider nil :model nil :tool-profile :cron-observe})
        base {:name "daily" :prompt "Inspect"
              :schedule {:kind :cron :expression "0 9 * * *"}}
        inherited (cron-service/preview service base)
        overridden (cron-service/preview
                    service
                    (assoc base :provider "deepseek" :model "deepseek-v4-flash"
                                :tool-profile "cron-observe"))]
    (is (= {:provider :deepseek :model "deepseek-v4-flash"}
           (:resolved-model inherited)))
    (is (= :cron-observe (get-in inherited [:resolved-tools :tool-profile])))
    (is (= {:provider :deepseek :model "deepseek-v4-flash"}
           (:resolved-model overridden)))
    (is (= :cron-observe (get-in overridden [:resolved-tools :tool-profile])))))

(deftest cron-agent-notification-snapshot-allows-notify-tool-test
  (let [{:keys [path store]} (temp-store)
        system (test-system store)
        service (:cron-service system)
        job (cron-service/create-job!
             service
             {:name "notify" :prompt "Report"
              :schedule {:kind :cron :expression "0 9 * * *"}
              :notification {:policy :agent
                             :target {:kind :channel :adapter :telegram :recipient "123"}}}
             {:created-by "test"})]
    (try
      (let [persisted (cron-service/get-job service (:id job))
            snapshot (#'cron-service/snapshot service persisted)]
        (is (= "agent" (get-in persisted [:notification :policy])))
        (is (some #{:cron_notify} (:allowed-tools snapshot))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-claim-session-and-overlap-test
  (let [{:keys [path store]} (temp-store)
        job (cron-store/create-job!
             store
             {:name "logs" :prompt "inspect" :schedule {:kind :cron :expression "0 * * * *"}
              :timezone "UTC" :status :active :notification {:policy :never}
              :next-run-at "2026-08-07T01:00:00Z" :created-by "test"})
        claim (cron-store/claim-scheduled!
               store job {:owner-id "owner-a" :snapshot {:name "logs"}
                          :next-run-at "2026-08-07T02:00:00Z"})]
    (try
      (is (= :claimed (:status claim)))
      (is (= :cron (:kind (sqlite/get-session store (:session-id claim)))))
      (is (empty? (sqlite/list-sessions store)))
      (is (= [(:session-id claim)] (mapv :id (sqlite/list-sessions store {:kind :cron}))))
      (is (nil? (cron-store/claim-scheduled!
                 store job {:owner-id "owner-b" :snapshot {}
                            :next-run-at "2026-08-07T02:00:00Z"})))
      (is (= :active-overlap
             (:type (ex-data
                     (try
                       (cron-store/claim-manual! store job {:owner-id nil :snapshot {}})
                       (catch clojure.lang.ExceptionInfo e e))))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest cron-tool-action-policy-is-visible-and-enforced-test
  (let [http-tool (tools/create-tool
                   {:description (tools/create-tool-description
                                  :http "HTTP"
                                  :input-schema [:map {:closed true}
                                                 [:method [:enum :get :post]]]
                                  :required-permissions #{:http-request})
                    :execute-fn (fn [_ _] {:ok true})})
        registry (tools/register-tool (tools/create-registry) http-tool)
        options (#'chat-turn/runtime-loop-options
                 {:tool-registry registry}
                 {:history [] :context-injectors [] :model "test" :provider-config ::provider
                  :permission-profile :cron :tool-context {:permissions #{:http-request}}
                  :allowed-tools #{:http} :allowed-actions {:http #{:get :head}}
                  :chat-profile {} :max-steps 1 :stream-content? false
                  :max-parallelism 1 :yolo? false :cancelled? (atom false)}
                 {:event-sink nil :ops nil :on-thinking-delta nil})]
    (is (true? (:result-tool? options)))
    (is (= #{"get" "head"}
           (set (get-in options [:tools 0 :input-schema :properties :method :enum]))))
    (is (nil? (#'kernel-ops/enforce-action! :http {}
                                                   {:allowed-actions {:http #{:get}}})))
    (is (= :tool-blocked
           (:type (ex-data
                   (try
                     (#'kernel-ops/enforce-action! :http {:method :post}
                                                   {:allowed-actions {:http #{:get}}})
                     (catch clojure.lang.ExceptionInfo e e))))))))

(deftest queued-manual-run-survives-startup-reconciliation-test
  (let [{:keys [path store]} (temp-store)
        job (cron-store/create-job!
             store
             {:name "queued" :prompt "inspect" :schedule {:kind :at :at "2026-08-08T00:00:00Z"}
              :timezone "UTC" :status :active :notification {:policy :never}
              :next-run-at "2026-08-08T00:00:00Z" :created-by "test"})
        run (cron-store/claim-manual! store job {:owner-id nil :snapshot {}})]
    (try
      (cron-store/abandon-active! store nil)
      (is (= :claimed (:status (cron-store/get-run store (:id run)))))
      (is (= (:id run) (:id (cron-store/adopt-run! store (:id run) "owner"))))
      (cron-store/abandon-active! store "owner")
      (is (= :abandoned (:status (cron-store/get-run store (:id run)))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest editing-cron-prompt-preserves-telegram-topic-and-error-preference
  (let [{:keys [path store]} (temp-store)
        system (test-system store)
        job (cron-store/create-job!
             store {:name "topic" :prompt "Before" :schedule {:kind :interval :every-seconds 7200
                                                              :anchor-at "2026-08-10T09:00:00Z"}
                    :timezone "UTC" :status :active
                    :notification {:policy :always :notify-on-error false
                                   :target {:kind :channel :adapter :telegram :recipient "123" :thread-id "456"}}
                    :next-run-at "2026-08-10T09:00:00Z" :created-by "test"})]
    (try
      (ui-handlers/cron-action
       system {:form-params {"id" (:id job) "revision" (str (:revision job)) "action" "update"
                             "name" "topic" "prompt" "After" "timezone" "UTC"
                             "schedule_kind" "interval" "every_seconds" "7200"
                             "anchor_at" "2026-08-10T09:00:00Z"
                             "notify_policy" "always" "telegram_recipient" "123"}})
      (let [saved (cron-store/get-job store (:id job))]
        (is (= "After" (:prompt saved)))
        (is (= "456" (get-in saved [:notification :target :thread-id])))
        (is (false? (get-in saved [:notification :notify-on-error])))
        (is (= "2026-08-10T09:00:00Z" (get-in saved [:schedule :anchor-at]))))
      (finally (sqlite/close-store! store) (io/delete-file path true)))))

(deftest private-goal-resumes-from-its-own-checkpoint
  (let [{:keys [path store]} (temp-store)
        cfg {:owner 42 :route "bot:1:42" :root "/unused"}
        system (-> (test-system store)
                   (assoc-in [:config :tools :workspace] cfg)
                   (assoc-in [:config :tools :profiles :iris-research]
                             {:permissions [:workspace] :allowed-tools [:workspace :bash :cronjob :browser]}))
        service (:cron-service system)
        _ (reset! (:system-ref service) system)
        tool (:execute-fn (cron-tool/create-cronjob-tool service))
        context {:request-id "request-1" :telegram-chat-id 42 :permissions #{:cron-manage}}
        create {:action :create :name "New task" :tool-profile "iris-research"
                :prompt "Find news" :done-when "Check dates" :next-step "Read feed" :step-limit 7
                :schedule {:kind :at :at "in 2h"} :notification {:policy :never}}]
    (try
      (is (thrown? Exception (tool create (assoc context :delegated? true))))
      (is (thrown? Exception (tool create (assoc context :telegram-chat-id 45))))
      (with-redefs-fn {#'briefing/private-session (constantly "owner")}
        (fn []
          (let [job (tool create context)
                id (:id job)
                snapshot (#'cron-service/snapshot service job)
                run (cron-store/claim-scheduled! store job {:snapshot snapshot :owner-id "first" :terminal-status :completed})
                rid (:id run)]
            (is (= "request-1" (get-in snapshot [:goal :request-id])))
            (is (= 7 (:step-limit snapshot)))
            (is (= [:workspace] (:allowed-tools snapshot)))
            (is (str/includes? (:prompt snapshot) "Read feed"))
            (is (str/includes? (:prompt snapshot) "Check dates"))
            (cron-store/mark-run-started! store rid)
            (is (:saved (cron-store/checkpoint! store rid "Continue at page 3")))
            (is (empty? (cron-store/private-activity store 45)))
            (is (nil? (#'chat-turn/private-activity system cfg (assoc context :telegram-thread-id 1))))
            (is (str/includes? (#'chat-turn/private-activity system cfg context) "Continue at page 3"))
            (is (zero? (cron-store/abandon-stale! store "2099" "first")))
            (is (= 1 (cron-store/abandon-stale! store "2099" "second")))
            (is (thrown? Exception (cron-store/checkpoint! store rid "Too late")))
            (let [retry (cron-service/run-now! service id)]
              (is (str/includes? (get-in retry [:snapshot :prompt]) "Continue at page 3"))
              (cron-store/finish-run! store (:id retry) :succeeded {:output "Verified dates"})
              (is (nil? (cron-store/interrupted-step store job)))
              (is (thrown? Exception (cron-service/run-now! service id)))
              (is (str/includes? (#'chat-turn/private-activity system cfg context) "Verified dates"))))))
      (finally (sqlite/close-store! store) (io/delete-file path true)))))

(deftest direct-owner-prompt-edit-preserves-only-bound-commands
  (let [{:keys [path store]} (temp-store)
        service (:cron-service (test-system store))
        job (cron-service/create-job! service
                                      {:name "Sensor" :prompt "first"
                                       :schedule {:kind :cron :expression "0 9 * * *"}} {})
        id (:id job)
        script (java.io.File/createTempFile "sensor" ".txt")
        policy {:owner 42 :owner-admin? true
                :grants {id {:revision 1 :prompt (security/sha256-hex "first")
                             :files {(str script) (security/sha256-hex "")}
                             :commands [["read" :reference]]}}}
        reg (-> (tools/create-registry)
                (assoc :authority policy)
                (tools/register-tool (cron-tool/create-cronjob-tool service)))
        input {:action "update" :id id :revision 1 :prompt "second" :purpose "refresh"}
        context {:user "chat" :telegram-chat-id 42 :permission-profile :chat :yolo? true
                 :permissions #{:cron-manage :cron-read}}
        edit #(tools/execute-tool reg :cronjob % context)
        scope (fn [j] (assoc (authority/run-scope
                              {:trigger :scheduled :job-id id :job-revision (:revision j)
                               :scheduled-for "t" :snapshot (#'cron-service/snapshot service j)})
                             :used (atom #{})))]
    (try
      (swap! (:system-ref service) #(-> % (assoc :tool-registry reg)
                                          (assoc-in [:config :tools :workspace :owner] 42)))
      (doseq [extra [{:schedule {}} {:notification {}} {:tool-profile "other"} {:name "new"} {:action :run}]]
        (is (not (authority/owner-prompt-edit? policy context (merge (assoc input :action :update) extra)))))
      (doseq [extra [{:delegated? true} {:telegram-thread-id 1} {:telegram-chat-id 43} {:cron-run-id "x"}]]
        (is (not (authority/owner-prompt-edit? policy (merge context extra) (assoc input :action :update)))))
      (let [saved (edit input)
            _ (is (= 2 (:revision saved)))
            _ (is (= (:next-run-at job) (:next-run-at saved)))
            _ (is (thrown? clojure.lang.ExceptionInfo (edit input)))
            next-job (edit (assoc input :revision 2 :prompt "third"))
            current (cron-service/get-job service id)]
        (is (= "third" (:prompt current)))
        (is (= 3 (:revision next-job)))
        (is (= ["read" "t"] (authority/scheduled-argv policy (scope current) "read t")))
        (is (nil? (authority/scheduled-argv policy (scope current) "other t")))
        (is (nil? (authority/scheduled-argv policy (scope (assoc current :prompt "changed")) "read t")))
        (is (nil? (authority/scheduled-argv policy (scope (update current :revision inc)) "read t")))
        (is (nil? (authority/scheduled-argv (assoc-in policy [:grants id :commands] [["other" :reference]])
                                            (scope current) "other t"))))
      (finally (sqlite/close-store! store) (io/delete-file path true) (io/delete-file script true)))))
