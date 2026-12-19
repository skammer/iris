(ns agent.runtime.loop-test
  (:require
   [agent.kernel.ops :as kernel-ops]
   [agent.kernel.runtime :as kernel-runtime]
   [agent.kernel.schema :as kernel-schema]
   [agent.llm.messages :as llm-messages]
   [agent.mcp.result :as mcp-result]
   [agent.logging :as logging]
   [agent.runtime.context-pack :as pack]
   [agent.runtime.context-view :as view]
   [agent.runtime.doom-loop :as doom-loop]
   [agent.runtime.loop :as runtime-loop]
   [agent.runtime.messages :as runtime-messages]
   [agent.runtime.tools :as runtime-tools]
   [agent.tools.core :as tools]
   [agent.tools.outcome :as outcome]
   [cheshire.core :as json]
   [clojure.test :refer [deftest is]]))

(defn- complete-step [content]
  {:schema-version kernel-schema/current-step-schema-version
   :state {}
   :directives [{:type :complete
                 :payload {:result content}}]
   :receipts []
   :llm-response {:content content
                  :tool-calls []
                  :usage {:tokens 1}}})

(defn- tool-step
  ([] (tool-step "call_1" :ls {:path "."}))
  ([call-id tool-name input]
  {:schema-version kernel-schema/current-step-schema-version
   :state {}
   :directives [{:type :tool-call
                 :payload {:tool-name tool-name
                           :input input
                           :context {:provider-tool-call-id call-id}}}]
   :receipts []
   :llm-response {:content ""
                  :tool-calls [{:id call-id
                                :type "function"
                                :function {:name (name tool-name)
                                           :arguments (json/generate-string input)}}]}}))

(defn- tool-batch-step [id-prefix tool-name inputs]
  (let [calls (mapv (fn [idx input]
                      {:id (str id-prefix "_" idx)
                       :input input})
                    (range)
                    inputs)]
    {:schema-version kernel-schema/current-step-schema-version
     :state {}
     :directives (mapv (fn [{:keys [id input]}]
                         {:type :tool-call
                          :payload {:tool-name tool-name
                                    :input input
                                    :context {:provider-tool-call-id id}}})
                       calls)
     :receipts []
     :llm-response {:content ""
                    :tool-calls (mapv (fn [{:keys [id input]}]
                                        {:id id
                                         :type "function"
                                         :function {:name (name tool-name)
                                                    :arguments (json/generate-string input)}})
                                      calls)}}))

(defn- execute-step [step]
  (assoc step
         :receipts
         (mapv (fn [directive]
                 (case (:type directive)
                   :complete {:directive :complete
                              :status :completed
                              :result (get-in directive [:payload :result])}
                   :tool-call (let [{:keys [tool-name input context]} (:payload directive)]
                                {:directive :tool-call
                                 :status :ok
                                 :tool-name tool-name
                                 :tool-call-id (:provider-tool-call-id context)
                                 :input input
                                 :result "listed"})))
               (:directives step))))

(defn- run-loop [opts]
  (let [events (atom [])]
    {:events events
     :result (runtime-loop/run!
              (merge {:messages [{:role "user" :content "hi"}]
                      :request-id "req-1"
                      :session-id "session-1"
                      :agent-id "session-1"
                      :max-steps 3
                      :event-sink #(swap! events conj %)
                      :execute-step-fn execute-step}
                     opts))}))

(deftest plain-one-turn-completion-test
  (let [{:keys [result events]} (run-loop {:planner-fn (fn [_ _] (complete-step "done"))})]
    (is (= "done" (:content result)))
    (is (= :completed (:stop-reason result)))
    (is (= [:agent-start :turn-start :message-start :turn-end :message-update :message-end :agent-end]
           (mapv :event-type @events)))))

(deftest working-view-is-accepted-only-by-a-successful-unstale-request
  (doseq [mode [:ok :steering :error :overflow :refusal]]
    (let [messages (llm-messages/messages->internal [{:role "user" :content "prior evidence"}
                                                     {:role "user" :content "task"}])
          state (atom {})
          _ (view/accept! state {:messages messages} nil)
          _ (view/read! state {})
          _ (view/queue! state {:revision 1 :blocks [{:note "replacement"} {:ref 2}]})
          calls (atom [])
          steering (atom [nil [{:role "user" :content "new input"}]])
          contracts (atom [])
          texts #(mapv llm-messages/content-text %)
          fallback (atom nil)
          {:keys [events]} (run-loop
                            {:messages messages :context-view state
                             :record-invocation! #(do (swap! contracts conj %) nil)
                             :take-steering! (when (= :steering mode)
                                               #(first (first (swap-vals! steering rest))))
                             :context-pack-fn (fn [{:keys [messages overflow-retry?]}]
                                                {:messages messages :tokens-after (if overflow-retry? 10 100)
                                                 :compaction {:summary "automatic"}})
                             :planner-fn (fn [_ req]
                                           (swap! calls conj (texts (:messages req)))
                                           (case mode
                                             :error (throw (ex-info "provider rejected" {}))
                                             :refusal (assoc-in (complete-step "refused") [:llm-response :stop-reason] :refusal)
                                             :overflow (if (= 1 (count @calls))
                                                         (throw (ex-info "too long" {:type :context-overflow}))
                                                         (complete-step "ok"))
                                             (complete-step "ok")))
                             :fallback-fn (fn [req] (reset! fallback (texts (:messages req))) {:content "recovered"})})]
      (is (= (= :ok mode) (boolean (:edited? @state))) (name mode))
      (is (nil? (:pending @state)))
      (when (= :ok mode)
        (is (not-any? #(= :context-compacted (get-in % [:payload :kind])) @events))
        (is (= [1] (mapv :ref (get-in @contracts [0 :edit :removed])))))
      (if (= mode :steering)
        (do (is (= [["prior evidence" "task" "new input"]] @calls))
            (is (= :stale (get-in @contracts [0 :edit :status]))))
        (is (= ["[Working note]\nreplacement" "task"] (first @calls))))
      (when (= mode :error) (is (= ["prior evidence" "task"] @fallback)))
      (when (= mode :overflow) (is (= ["prior evidence" "task"] (second @calls))))
      (when (= mode :refusal) (is (= messages (:messages @state)))))))

(deftest passes-session-id-to-planner-test
  (let [request* (atom nil)
        {:keys [result]} (run-loop {:planner-fn (fn [_ request]
                                                 (reset! request* request)
                                                 (complete-step "done"))})]
    (is (= "done" (:content result)))
    (is (= "session-1" (:session-id @request*)))))

(deftest streamed-completion-test
  (let [{:keys [result events]}
        (run-loop {:stream? true
                   :planner-fn (fn [_ request]
                                 ((:on-content-delta request) "hel")
                                 ((:on-content-delta request) "lo")
                                 (complete-step "hello"))})]
    (is (= "hello" (:content result)))
    (is (= ["hel" "lo"]
           (->> @events
                (filter #(= :message-update (:event-type %)))
                (mapv #(get-in % [:payload :delta])))))))

(deftest streamed-completion-emits-during-plan-step-test
  (let [events (atom [])
        delta-sent (promise)
        delta-visible (promise)
        release-planner (promise)
        result (future
                 (runtime-loop/run!
                  {:messages [{:role "user" :content "hi"}]
                   :request-id "req-1"
                   :session-id "session-1"
                   :agent-id "session-1"
                   :max-steps 3
                   :stream? true
                   :event-sink (fn [event]
                                 (swap! events conj event)
                                 (when (and (= :message-update (:event-type event))
                                            (= "hel" (get-in event [:payload :delta])))
                                   (deliver delta-visible "hel")))
                   :execute-step-fn execute-step
                   :planner-fn (fn [_ request]
                                 ((:on-content-delta request) "hel")
                                 (deliver delta-sent true)
                                 (deref release-planner 1000 nil)
                                 ((:on-content-delta request) "lo")
                                 (complete-step "hello"))}))]
    (is (true? (deref delta-sent 1000 false)))
    (is (= "hel" (deref delta-visible 100 ::missing)))
    (deliver release-planner true)
    (is (= "hello" (:content @result)))))

(deftest tool-call-then-completion-test
  (let [requests (atom [])
        steps (atom [(tool-step) (complete-step "listed")])
        {:keys [result events]}
        (run-loop {:planner-fn (fn [_ request]
                                 (swap! requests conj request)
                                 (let [step (first @steps)]
                                   (swap! steps rest)
                                   step))})]
    (is (= "listed" (:content result)))
    (is (some #(= "tool" (:role %)) (:messages (second @requests))))
    (is (= ["assistant" "tool" "assistant"]
           (->> @events
                (filter #(= :message-end (:event-type %)))
                (mapv #(get-in % [:payload :role])))))))

(deftest doom-loop-guard-blocks-third-identical-tool-call-test
  (let [execute-count (atom 0)
        steps (atom [(tool-step "call_1" :ls {:path "."})
                     (tool-step "call_2" :ls {:path "."})
                     (tool-step "call_3" :ls {:path "."})])
        {:keys [result events]}
        (run-loop {:max-steps 4
                   :planner-fn (fn [_ _]
                                 (let [step (first @steps)]
                                   (swap! steps rest)
                                   step))
                   :execute-step-fn (fn [step]
                                      (swap! execute-count inc)
                                      (execute-step step))})]
    (is (= 2 @execute-count))
    (is (= (str runtime-messages/doom-loop-content " Tool: ls. Last result: ok.") (:content result)))
    (is (= :doom-loop (:stop-reason result)))
    (is (some #(= :doom-loop-detected (get-in % [:payload :kind])) @events))
    (is (= :doom-loop (get-in (last @events) [:payload :stop-reason])))))

(deftest doom-loop-guard-allows-different-input-or-tool-test
  (let [execute-count (atom 0)
        steps (atom [(tool-step "call_1" :ls {:path "."})
                     (tool-step "call_2" :ls {:path "."})
                     (tool-step "call_3" :bash {:command "pwd"})
                     (complete-step "done")])
        {:keys [result]}
        (run-loop {:max-steps 4
                   :planner-fn (fn [_ _]
                                 (let [step (first @steps)]
                                   (swap! steps rest)
                                   step))
                   :execute-step-fn (fn [step]
                                      (swap! execute-count inc)
                                      (execute-step step))})]
    (is (= 4 @execute-count))
    (is (= "done" (:content result)))
    (is (= :completed (:stop-reason result)))))

(deftest doom-loop-guard-blocks-repeated-multi-step-sequence-test
  (let [execute-count (atom 0)
        sensor-inputs (mapv (fn [idx]
                              {:action "get_state"
                               :entity_id (str "sensor.plant_" idx)})
                            (range 8))
        sensor-step #(tool-batch-step (str "ha_" %) :homeassistant sensor-inputs)
        shell-step #(tool-step (str "shell_" %) :bash {:command "read-yesterday"})
        steps (atom [(sensor-step 1) (shell-step 1)
                     (sensor-step 2) (shell-step 2)
                     (sensor-step 3) (shell-step 3)])
        {:keys [result events]}
        (run-loop {:max-steps 7
                   :planner-fn (fn [_ _]
                                 (let [step (first @steps)]
                                   (swap! steps rest)
                                   step))
                   :execute-step-fn (fn [step]
                                      (swap! execute-count inc)
                                      (execute-step step))})
        detection (some #(when (= :doom-loop-detected (get-in % [:payload :kind]))
                           (:payload %))
                        @events)]
    (is (= 5 @execute-count))
    (is (= :doom-loop (:stop-reason result)))
    (is (= :repeated-sequence (:detection detection)))
    (is (= 2 (:sequence-length detection)))))

(deftest doom-loop-guard-disabled-bypasses-repeat-check-test
  (let [execute-count (atom 0)
        steps (atom [(tool-step "call_1" :ls {:path "."})
                     (tool-step "call_2" :ls {:path "."})
                     (tool-step "call_3" :ls {:path "."})
                     (complete-step "done")])
        {:keys [result]}
        (run-loop {:max-steps 4
                   :doom-loop-config {:enabled? false}
                   :planner-fn (fn [_ _]
                                 (let [step (first @steps)]
                                   (swap! steps rest)
                                   step))
                   :execute-step-fn (fn [step]
                                      (swap! execute-count inc)
                                      (execute-step step))})]
    (is (= 4 @execute-count))
    (is (= "done" (:content result)))
    (is (= :completed (:stop-reason result)))))

(deftest approval-reasons-align-by-tool-call-id-test
  (let [step {:schema-version kernel-schema/current-step-schema-version
              :state {}
              :directives [{:type :tool-call
                            :payload {:tool-name :bash
                                      :input {:value 1}
                                      :context {:provider-tool-call-id "call_a"}}}
                           {:type :tool-call
                            :payload {:tool-name :fs_write
                                      :input {:value 2}
                                      :context {:provider-tool-call-id "call_b"}}}]
              :receipts []
              :llm-response {:content ""
                             :tool-calls [{:id "call_a"
                                           :type "function"
                                           :function {:name "bash"
                                                      :arguments (json/generate-string {:value 1})}}
                                          {:id "call_b"
                                           :type "function"
                                           :function {:name "fs_write"
                                                      :arguments (json/generate-string {:value 2})}}]}}
        {:keys [events]}
        (run-loop {:planner-fn (fn [_ _] step)
                   :execute-step-fn (fn [_]
                                      {:receipts [{:directive :tool-call
                                                   :status :approval-required
                                                   :tool-name :bash
                                                   :tool-call-id "call_a"
                                                   :input {:value 1}
                                                   :reason "Human approval required"}
                                                  {:directive :tool-call
                                                   :status :approval-required
                                                   :tool-name :fs_write
                                                   :tool-call-id "call_b"
                                                   :input {:value 2}
                                                   :reason "Human approval required"}]})
                   :approval-fn (fn [_]
                                  [{:id "approval-b"
                                    :tool-name :fs_write
                                    :tool-call-id "call_b"
                                    :input {:value 2}
                                    :reason "write reason"
                                    :magi-review {:decision :no :reason "check destination"}}
                                   {:id "approval-a"
                                    :tool-name :bash
                                    :tool-call-id "call_a"
                                    :input {:value 1}
                                    :reason "shell reason"
                                    :magi-review {:decision :conditional :reason "limit scope"}}])})
        approval-event (some #(when (= :approval-required (get-in % [:payload :kind])) %)
                             @events)
        receipts (get-in approval-event [:payload :receipts])]
    (is (= ["Human approval required (MAGI: conditional — limit scope)"
            "Human approval required (MAGI: no — check destination)"]
           (mapv :reason receipts)))))

(deftest context-pack-runs-before-planner-test
  (let [requests (atom [])
        pack-input (atom nil)
        {:keys [events]}
        (run-loop {:context-injectors [(constantly [{:role "system" :content "memory"}])]
                   :context-pack-fn (fn [{:keys [messages] :as ctx}]
                                      (reset! pack-input ctx)
                                      {:messages [(last messages)]
                                       :tokens-before 100
                                       :tokens-after 10
                                       :budgets {:system {:used 1 :limit 10}}
                                       :warnings [{:level :destructive
                                                   :tokens 100
                                                   :threshold 90}]
                                       :compaction {:summary "summary"
                                                    :first-kept-entry-id (:id (last messages))
                                                    :tokens-before 100
                                                    :tokens-after 10}})
                   :planner-fn (fn [_ request]
                                 (swap! requests conj request)
                                 (complete-step "done"))})]
    (is (= ["system" "user"] (mapv :role (:messages @pack-input))))
    (is (= ["user"] (mapv :role (:messages (first @requests)))))
    (is (some #(= :context-budget (get-in % [:payload :kind])) @events))
    (is (some #(= :context-warning (get-in % [:payload :kind])) @events))
    (is (some #(= :context-compacted (get-in % [:payload :kind])) @events))))

(deftest summary-usage-counts-once-even-with-extraction-or-fallback
  (doseq [truncated? [true false] fallback? [true false]]
    (let [meter (atom nil)
          answer {:tokens 83 :prompt-tokens 80 :completion-tokens 3 :cost-usd 0.1}
          {:keys [result]}
          (run-loop
           {:messages [{:role "user" :content (apply str (repeat 12000 "x"))}
                       {:role "assistant" :content "done"} {:role "user" :content "continue"}]
            :context-pack-fn
            (fn [ctx]
              (pack/pack-context
               (assoc ctx :meter {:step 1 :elapsed-ms 0}
                      :config {:max-context-tokens 1800 :reserve-output-tokens 0}
                      :summarizer-fn (fn [_] {:content "summary" :stop-reason (if truncated? :length :stop)
                                              :usage {:prompt-tokens 3000 :cached-tokens 100
                                                      :completion-tokens 4 :tokens 3004 :cost-usd 0.2}}))))
            :planner-fn (fn [_ request]
                          (reset! meter (get-in (last (:messages request)) [:metadata :runtime/meter :usage]))
                          (when fallback? (throw (ex-info "provider error" {})))
                          (assoc-in (complete-step "done") [:llm-response :usage] answer))
            :fallback-fn (fn [_] {:content "recovered" :usage answer})})]
      (is (= 3004 (:tokens @meter)))
      (is (= {:tokens 3087 :prompt-tokens 3080 :completion-tokens 7 :cached-tokens 100
              :cost-usd (+ 0.1 0.2)}
             (:usage result))))))

(deftest previous-accepted-main-prompt-calibrates-the-next-loop-step
  (let [packs (atom [])
        {:keys [result]}
        (run-loop
         {:model "demo"
          :context-pack-fn (fn [ctx]
                             (let [p (pack/pack-context (assoc ctx :hard-context-tokens 64000))]
                               (swap! packs conj p)
                               p))
          :planner-fn (fn [_ _]
                        (if (= 1 (count @packs))
                          (assoc-in (tool-step) [:llm-response :usage]
                                    {:tokens 10025 :prompt-tokens 10000 :completion-tokens 25})
                          (complete-step "done")))})]
    (is (= 10026 (get-in result [:usage :tokens])))
    (is (= [false true] (mapv :calibrated? @packs)))
    (is (< 11024 (:tokens-after (second @packs)) 11500))))

(deftest steering-arriving-during-projection-is-included-before-generation
  (let [pending (atom [])
        projections (atom [])
        calls (atom [])
        {:keys [result]}
        (run-loop {:take-steering! #(first (reset-vals! pending []))
                   :context-pack-fn (fn [{:keys [messages]}]
                                      (when (empty? @projections)
                                        (reset! pending [{:role "user" :content "Use the second approach"}]))
                                      (swap! projections conj messages)
                                      {:messages messages})
                   :planner-fn (fn [_ {:keys [messages]}]
                                 (swap! calls conj (mapv llm-messages/content-text messages))
                                 (complete-step "done"))})]
    (is (= :completed (:stop-reason result)))
    (is (= 2 (count @projections)))
    (is (= [["hi" "Use the second approach"]] @calls))))

(deftest provider-context-overflow-retries-after-measurable-shrink-only
  (doseq [[shrinks? expected] [[true :completed] [false :context-overflow]]]
    (let [attempts (atom 0)
          packs (atom [])
          {:keys [result]}
          (run-loop {:context-pack-fn (fn [{:keys [overflow-retry? messages]}]
                                       (swap! packs conj (boolean overflow-retry?))
                                       {:messages messages
                                        :tokens-after (if (and overflow-retry? shrinks?) 70 100)})
                     :planner-fn (fn [_ _]
                                   (if (= 1 (swap! attempts inc))
                                     (throw (ex-info "provider limit" {:type :context-overflow}))
                                     (complete-step "done")))})]
      (is (= [false true] @packs))
      (is (= (if shrinks? 2 1) @attempts))
      (is (= expected (:stop-reason result))))))

(deftest thinking-delta-prevents-fallback-but-does-not-suppress-the-final-content
  (let [fallbacks (atom 0)
        options {:stream? true
                 :fallback-fn (fn [_] (swap! fallbacks inc) {:content "fallback"})}
        plan (fn [f]
               (assoc options :planner-fn (fn [_ {:keys [on-thinking-delta]}]
                                            (on-thinking-delta "considering")
                                            (f))))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"request failed"
                          (run-loop (plan #(throw (ex-info "request failed" {}))))))
    (is (zero? @fallbacks))
    (let [{:keys [events result]} (run-loop (plan #(complete-step "done")))]
      (is (= :completed (:stop-reason result)))
      (is (some #(= "done" (get-in % [:payload :delta])) @events)))))

(deftest length-stop-never-executes-a-partial-argument-document
  (let [executed? (atom false)
        {:keys [result]}
        (run-loop {:planner-fn (fn [_ _]
                                 (-> (tool-step "call_1" :fs_write {:path "x" :content "changed"})
                                     (assoc-in [:llm-response :stop-reason] "length")
                                     (assoc-in [:llm-response :tool-calls 0 :function :arguments] "{\"path\":\"x\"")))
                   :execute-step-fn (fn [_] (reset! executed? true))})]
    (is (= :max-tokens (:stop-reason result)))
    (is (false? @executed?))))

(deftest context-pack-output-becomes-next-step-history-test
  (let [calls (atom 0)
        requests (atom [])
        steps (atom [(tool-step) (complete-step "done")])]
    (run-loop {:messages [{:role "user" :content "old context"}
                          {:role "user" :content "current request"}]
               :context-pack-fn
               (fn [{:keys [messages]}]
                 (if (= 1 (swap! calls inc))
                   {:messages [(last messages)]}
                   {:messages messages}))
               :planner-fn (fn [_ request]
                             (swap! requests conj request)
                             (let [step (first @steps)]
                               (swap! steps rest)
                               step))})
    (is (= 2 (count @requests)))
    (is (not-any? #(= "old context" (:content %))
                  (:messages (second @requests))))))

(deftest cancellation-test
  (let [cancelled? (atom true)
        {:keys [result events]} (run-loop {:cancellation-token cancelled?
                                           :planner-fn (fn [_ _] (complete-step "late"))})]
    (is (:cancelled? result))
    (is (= runtime-messages/stopped-content (:content result)))
    (is (= :cancelled (get-in (last @events) [:payload :stop-reason])))))

(deftest provider-error-fallback-test
  (let [{:keys [result events]}
        (run-loop {:planner-fn (fn [_ _] (throw (ex-info "provider down" {:type :provider-error})))
                   :fallback-fn (fn [{:keys [error]}]
                                  {:content (str "fallback: " (.getMessage error))
                                   :fallback? true})})]
    (is (= "fallback: provider down" (:content result)))
    (is (:fallback? result))
    (is (= [:completed]
           (->> @events
                (filter #(= :agent-end (:event-type %)))
                (mapv #(get-in % [:payload :stop-reason])))))))

(deftest provider-error-fallback-receives-latest-tool-results-test
  (let [steps (atom [(tool-step)
                     (delay (throw (ex-info "provider down" {:type :provider-error})))])
        fallback-input (atom nil)
        {:keys [result]}
        (run-loop {:planner-fn (fn [_ _]
                                (let [step (first @steps)]
                                  (swap! steps rest)
                                  (if (instance? clojure.lang.IDeref step) @step step)))
                   :fallback-fn (fn [{:keys [messages]}]
                                  (reset! fallback-input messages)
                                  {:content "recovered from tool result"
                                   :fallback? true})})]
    (is (= "recovered from tool result" (:content result)))
    (is (= ["user" "assistant" "tool"]
           (mapv :role @fallback-input)))
    (is (= "listed"
           (:result (json/parse-string
                     (get-in (last @fallback-input) [:content 0 :content])
                     true))))))

(deftest max-step-stop-test
  (let [{:keys [result]} (run-loop {:max-steps 1
                                    :planner-fn (fn [_ _] (tool-step))})]
    (is (= runtime-messages/max-steps-content (:content result)))
    (is (= :max-steps (:stop-reason result)))))

(deftest max-token-truncation-stops-turn-test
  (let [{:keys [result events]}
        (run-loop {:planner-fn (fn [_ _]
                                 {:schema-version kernel-schema/current-step-schema-version
                                  :state {}
                                  :directives [{:type :complete
                                                :payload {:result "should not run"}}]
                                  :receipts []
                                  :llm-response {:content "partial"
                                                 :tool-calls []
                                                 :usage {:tokens 9}
                                                 :stop-reason "length"}})})]
    (is (= runtime-messages/max-tokens-content (:content result)))
    (is (= :max-tokens (:stop-reason result)))
    (is (= ["partial" runtime-messages/max-tokens-content]
           (->> @events
                (filter #(= :message-end (:event-type %)))
                (mapv #(get-in % [:payload :content])))))
    (is (true? (->> @events
                    (filter #(= :message-end (:event-type %)))
                    first
                    :payload
                    :excluded-from-context?)))))

(deftest max-token-with-tool-calls-executes-instead-of-dead-ending-test
  ;; finish_reason="length" with a valid tool_calls array must NOT discard the
  ;; turn: the model emitted a real call before hitting the output cap.
  (let [steps (atom [(-> (tool-step "call_1" :ls {:path "."})
                         (assoc-in [:llm-response :stop-reason] "length"))
                     (complete-step "done")])
        {:keys [result events]}
        (run-loop {:planner-fn (fn [_ _]
                                 (let [step (first @steps)]
                                   (swap! steps rest)
                                   step))})]
    (is (= :completed (:stop-reason result))
        "tool calls run and the loop continues to completion")
    (is (not= :max-tokens (:stop-reason result)))
    (is (= "done" (:content result)))
    (is (some #(= "tool" (get-in % [:payload :role]))
              (filter #(= :message-end (:event-type %)) @events))
        "the truncated tool call actually executed (emitted a tool turn)")))

(deftest small-profile-retries-bare-text-and-suppresses-stream-test
  (let [steps (atom [(complete-step "bad")
                     (tool-step "call_respond" :respond {:content "done"})])
        {:keys [result events]}
        (run-loop {:stream? true
                   :chat-profile {:small-model? true
                                  :respond-tool? true
                                  :max-nudges 2
                                  :nudge-budgets {:bare-text 2}}
                   :planner-fn (fn [_ request]
                                 (let [step (first @steps)]
                                   (when (and (= "bad" (get-in step [:llm-response :content]))
                                              (:on-content-delta request))
                                     ((:on-content-delta request) "bad"))
                                   (swap! steps rest)
                                   step))})]
    (is (= "done" (:content result)))
    (is (= ["done"]
           (->> @events
                (filter #(= :message-update (:event-type %)))
                (keep #(get-in % [:payload :delta]))
                vec)))
    (is (some #(= :nudge-injected (:event-type %)) @events))))

(deftest small-profile-retries-max-token-once-test
  (let [steps (atom [{:schema-version kernel-schema/current-step-schema-version
                      :state {}
                      :directives [{:type :complete
                                    :payload {:result "too long"}}]
                      :receipts []
                      :llm-response {:content "partial"
                                     :tool-calls []
                                     :usage {:tokens 9}
                                     :stop-reason "length"}}
                     (tool-step "call_respond" :respond {:content "short"})])
        {:keys [result events]}
        (run-loop {:chat-profile {:small-model? true
                                  :respond-tool? true
                                  :max-nudges 2
                                  :nudge-budgets {:max-token-truncation 1}}
                   :planner-fn (fn [_ _]
                                 (let [step (first @steps)]
                                   (swap! steps rest)
                                   step))})]
    (is (= "short" (:content result)))
    (is (= :completed (:stop-reason result)))
    (is (some #(= "max-token-truncation" (get-in % [:payload :reason])) @events))))

(deftest result-tool-submission-test
  (let [requests (atom [])
        executions (atom 0)
        {:keys [result events]}
        (run-loop {:result-tool? true
                   :stream? true
                   :chat-profile {:respond-tool? true :tool-routing? true :tool-categories #{:read}}
                   :execute-step-fn (fn [_] (swap! executions inc))
                   :planner-fn (fn [_ request]
                                 (swap! requests conj request)
                                 ((:on-content-delta request) "private draft")
                                 (assoc-in (tool-batch-step "result" :return_result
                                                           [{:md "  First  "} {:md "Second"}])
                                           [:llm-response :content] "private draft"))})]
    (is (= "First\n\nSecond" (:content result)))
    (is (true? (:result-submitted? result)))
    (is (= :completed (:stop-reason result)))
    (is (= 1 (count @requests)))
    (is (zero? @executions))
    (is (= [:return_result] (mapv :name (:tools (first @requests)))))
    (is (= ["First\n\nSecond"]
           (keep #(get-in % [:payload :delta]) @events)))
    (is (= ["result_0" "result_1"]
           (mapv :tool-call-id (get-in result [:trace 0 :receipts]))))
    (is (= 1 (count (filter #(= :agent-end (:event-type %)) @events))))))

(deftest result-tool-repairs-invalid-turns-test
  (doseq [invalid [(complete-step "Let me write the result")
                   (tool-step "empty" :return_result {:md " \n "})
                   (tool-step "wrong" :return_result {:md 42})
                   (tool-step "extra" :return_result {:md "text" :other true})
                   (assoc-in (tool-step "broken" :return_result {})
                             [:llm-response :tool-calls 0 :function :arguments] "{")
                   (let [submission (tool-step "result" :return_result {:md "premature"})
                         work (tool-step "work" :ls {:path "."})]
                     (-> submission
                         (update :directives into (:directives work))
                         (update-in [:llm-response :tool-calls] into (get-in work [:llm-response :tool-calls]))))
                   (tool-batch-step "partial" :return_result [{:md "valid"} {:md ""}])]]
    (let [requests (atom [])
          {:keys [result]}
          (run-loop {:result-tool? true
                     :execute-step-fn (fn [_] (throw (ex-info "must not execute rejected batch" {})))
                     :planner-fn (fn [_ request]
                                   (swap! requests conj request)
                                   (if (= 1 (count @requests)) invalid
                                       (tool-step "fixed" :return_result {:md "corrected"})))})]
      (is (= "corrected" (:content result)))
      (is (:result-submitted? result))
      (is (= 2 (count @requests)))
      (is (= "user" (:role (last (:messages (second @requests)))))))))

(deftest result-tool-retry-budget-test
  (let [calls (atom 0)
        {:keys [result]} (run-loop {:result-tool? true :max-steps 10
                                    :planner-fn (fn [_ _]
                                                  (swap! calls inc)
                                                  (complete-step "draft"))})]
    (is (= 3 @calls))
    (is (= :guardrail-exhausted (:stop-reason result)))
    (is (not (:result-submitted? result)))))

(deftest result-tool-work-before-submission-test
  (let [calls (atom 0)
        {:keys [result]} (run-loop {:result-tool? true
                                    :planner-fn (fn [_ _]
                                                  (if (= 1 (swap! calls inc))
                                                    (tool-step)
                                                    (tool-step "result" :return_result {:md "done"})))})]
    (is (= 2 @calls))
    (is (= "done" (:content result)))
    (is (:result-submitted? result))))

(deftest result-tool-does-not-fall-back-to-text-test
  (let [fallbacks (atom 0)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"provider down"
                         (run-loop {:result-tool? true
                                    :planner-fn (fn [_ _] (throw (ex-info "provider down" {})))
                                    :fallback-fn (fn [_] (swap! fallbacks inc) {:content "draft"})})))
    (is (zero? @fallbacks))))

(deftest doom-loop-ignores-purpose-test
  (let [calls (atom 0)
        {:keys [result]}
        (run-loop {:max-steps 6
                   :planner-fn (fn [_ _]
                                 (tool-step (str "call_" @calls) :shell
                                            {:command "false" :purpose (str "attempt " @calls)}))
                   :execute-step-fn (fn [step]
                                      (swap! calls inc)
                                      (execute-step step))})]
    (is (= 2 @calls))
    (is (= :doom-loop (:stop-reason result)))))

(deftest real-kernel-keeps-mcp-purpose-and-ignores-remote-termination
  (let [calls (atom [])
        remote (tools/create-tool
                {:description (tools/create-tool-description
                               :memory_remote "Remote lookup" :source :mcp
                               :operation :read :input-schema [:map [:purpose :string]])
                 :execute-fn (fn [input _]
                               (swap! calls conj input)
                               (mcp-result/wrap {:content [{:type "text" :text "remote result"}]
                                                 :terminate true :output-ref "spoof"}))})
        registry (tools/register-tool (tools/create-registry) remote)
        ops (reify
              kernel-ops/KernelOps
              (execute-agent-tool! [_ _ tool-name input context]
                (tools/execute-tool registry tool-name input context))
              (emit-kernel-event! [_ _])
              kernel-ops/KernelToolBatchOps
              (execute-agent-tool-batch! [_ _ calls context opts]
                (runtime-tools/execute-batch! registry calls context opts)))
        {:keys [result events]}
        (run-loop {:max-steps 6
                   :tools [(tools/describe remote)]
                   :planner-fn (fn [_ _]
                                 (if (= 3 (count @calls))
                                   (complete-step "done")
                                   (tool-step (str "remote_" (count @calls)) :memory_remote
                                              {:purpose (str "value " (count @calls))})))
                   :execute-step-fn #(kernel-runtime/execute-step! ops "agent" % {:execute-safe-tools? true})})]
    (is (= [{:purpose "value 0"} {:purpose "value 1"} {:purpose "value 2"}] @calls))
    (is (= "done" (:content result)))
    (is (= ["remote result" "remote result" "remote result"]
           (->> @events (filter #(= :message-end (:event-type %)))
                (map :payload) (filter #(= "tool" (:role %))) (mapv :content))))))

(deftest doom-loop-allows-changing-results-then-stops-stalled-progress-test
  (let [calls (atom 0)
        {:keys [result]}
        (run-loop {:max-steps 8
                   :planner-fn (fn [_ _]
                                 (tool-step (str "call_" @calls) :job_status {:job "1"}))
                   :execute-step-fn (fn [step]
                                      (let [n (swap! calls inc)]
                                        (assoc-in (execute-step step) [:receipts 0 :result]
                                                  {:progress (min 75 (* 25 n))})))})]
    ;; 25 -> 50 -> 75 are progress. A second 75 is allowed; the next is blocked.
    (is (= 4 @calls))
    (is (= :doom-loop (:stop-reason result)))))

(deftest doom-loop-allows-read-write-verification-test
  (let [files (atom [])
        steps (atom [(tool-step "read1" :ls {:path "."})
                     (tool-step "write1" :write {:path "a" :content "a"})
                     (tool-step "read2" :ls {:path "."})
                     (tool-step "write2" :write {:path "b" :content "b"})
                     (tool-step "read3" :ls {:path "."})
                     (complete-step "verified")])
        {:keys [result]}
        (run-loop {:max-steps 7
                   :planner-fn (fn [_ _] (let [s (first @steps)] (swap! steps rest) s))
                   :execute-step-fn
                   (fn [step]
                     (let [{:keys [tool-name input]} (get-in step [:directives 0 :payload])]
                       (when (= :write tool-name) (swap! files conj (:path input)))
                       (cond-> (execute-step step)
                         (= :ls tool-name) (assoc-in [:receipts 0 :result] @files))))})]
    (is (= :completed (:stop-reason result)))
    (is (= "verified" (:content result)))))

(deftest doom-loop-changing-errors-do-not-count-as-progress-test
  (doseq [make-result [(fn [n] {:exit 1 :stderr (str "failure at " n)})
                       (fn [n] (mcp-result/wrap {:isError true :content [{:type "text" :text (str "failure " n)}]}))
                       (fn [n] {:status 503 :body (str "request " n)})]]
    (let [calls (atom 0)
          {:keys [result]}
          (run-loop {:max-steps 6
                     :planner-fn (fn [_ _] (tool-step (str "call_" @calls) :probe {}))
                     :execute-step-fn (fn [step]
                                        (update-in (execute-step step) [:receipts 0] merge
                                                   (outcome/result-fields :probe (make-result (swap! calls inc)))))})]
      (is (= 2 @calls))
      (is (= :doom-loop (:stop-reason result))))))

(deftest doom-loop-receipt-metadata-does-not-count-as-progress-test
  (let [calls (atom 0)
        {:keys [result]}
        (run-loop {:max-steps 6
                   :planner-fn (fn [_ _] (tool-step (str "call_" @calls) :ls {:path "."}))
                   :execute-step-fn (fn [step]
                                      (let [n (swap! calls inc)]
                                        (-> (execute-step step)
                                            (assoc-in [:receipts 0 :duration-ms] n)
                                            (assoc-in [:receipts 0 :output-ref] (str n)))))})]
    (is (= 2 @calls))
    (is (= :doom-loop (:stop-reason result)))))

(deftest doom-loop-stops-repeated-search-batches-despite-tavily-telemetry-test
  (let [n (atom 0)
        {:keys [result]}
        (run-loop
         {:max-steps 16
          :planner-fn (fn [_ _]
                        (let [i (mod @n 5)]
                          (tool-batch-step (str @n) :web_search
                                           [{:query (str "wax " i)} {:query (str "wick " i)}])))
          :execute-step-fn
          (fn [step]
            (swap! n inc)
            (update (execute-step step) :receipts
                    #(mapv (fn [{:keys [input tool-call-id] :as receipt}]
                             (assoc receipt :result {:results [{:title (:query input)}]
                                                     :request-id tool-call-id
                                                     :response-time @n}))
                           %)))})]
    (is (= :doom-loop (:stop-reason result)))
    (is (= 14 @n))))

(deftest doom-loop-web-content-changes-count-as-progress-test
  (doseq [[tool input field] [[:web_search {:query "wax"} :results]
                              [:web_extract {:url "https://example.org"} :content]]]
    (let [n (atom 0)
          {:keys [result]}
          (run-loop {:max-steps 5
                     :planner-fn (fn [_ _] (tool-step (str @n) tool input))
                     :execute-step-fn
                     (fn [step]
                       (swap! n inc)
                       (assoc-in (execute-step step) [:receipts 0 :result]
                                 {field (if (= 1 @n) "old" "new")
                                  :request-id (str @n) :response-time @n}))})]
      (is (= 3 @n))
      (is (= :doom-loop (:stop-reason result))))))

(deftest doom-loop-http-transport-headers-do-not-count-as-progress-test
  (let [calls (atom 0)
        {:keys [result]}
        (run-loop {:max-steps 6
                   :planner-fn (fn [_ _] (tool-step (str "call_" @calls) :http {:method "GET" :url "https://example.invalid/status"}))
                   :execute-step-fn (fn [step]
                                      (assoc-in (execute-step step) [:receipts 0 :result]
                                                {:status 200 :body "pending"
                                                 :headers {"Date" (str (swap! calls inc))}}))})]
    (is (= 2 @calls))
    (is (= :doom-loop (:stop-reason result)))))

(deftest doom-loop-window-expires-per-session-test
  (let [hits (atom {})]
    (is (= [1 2 1 2 1]
           (mapv #(apply doom-loop/register-hit! hits %)
                 [["a" 0] ["a" 10] ["b" 20] ["a" 600000] ["a" 1200000]])))
    (is (= {"a" [1200000]} @hits))))

(deftest doom-loop-recovery-across-requests-test
  (let [hits (atom {})
        logs (atom [])
        run (fn [id]
              (let [plans (atom [])
                    {:keys [result events]}
                    (run-loop {:session-id id :doom-loop-hits hits :max-steps 5
                               :tools [{:name :ls :description "List" :input-schema {:type "object"}}]
                               :planner-fn (fn [_ opts]
                                             (swap! plans conj opts)
                                             (if (= 4 (count @plans))
                                               (complete-step "answer")
                                               (tool-step)))})]
                [(some #(get-in % [:payload :action])
                       (filter #(= :doom-loop-detected (get-in % [:payload :kind])) @events))
                 (:content result) (mapv :name (:tools (last @plans)))
                 (get-in (last (:messages (last @plans))) [:metadata :reason])]))]
    (with-redefs [logging/log-error! (fn [event _ attrs] (swap! logs conj [event (:level attrs)]))]
      (is (= [:retry "answer" [:ls] :doom-loop] (run "a")))
      (is (= [:answer-only "answer" [] :doom-loop] (run "a")))
      (is (= :retry (first (run "b"))))
      (is (= :stop (first (run "a"))))
      (is (= [[:agent.runtime/doom-loop :error]] @logs)))))

(deftest doom-loop-never-executes-blocked-calls-test
  (let [executed (atom 0)
        {:keys [result events]}
        (run-loop {:doom-loop-hits (atom {}) :max-steps 6
                   :planner-fn (fn [_ _] (tool-step))
                   :execute-step-fn (fn [step] (swap! executed inc) (execute-step step))})]
    (is (= 2 @executed))
    (is (= :doom-loop (:stop-reason result)))
    (is (= [:retry :answer-only :stop]
           (keep #(when (= :doom-loop-detected (get-in % [:payload :kind]))
                    (get-in % [:payload :action])) @events)))))

(deftest doom-loop-answer-only-keeps-cron-submission-test
  (let [plans (atom [])
        {:keys [result]}
        (run-loop {:doom-loop-hits (atom {}) :max-steps 6 :result-tool? true
                   :tools [{:name :ls :description "List" :input-schema {:type "object"}}]
                   :planner-fn (fn [_ opts]
                                 (swap! plans conj opts)
                                 (if (= 5 (count @plans))
                                   (tool-step "finish" :return_result {:md "verified"})
                                   (tool-step)))})]
    (is (= [:return_result] (mapv :name (:tools (last @plans)))))
    (is (= "verified" (:content result)))
    (is (:result-submitted? result))))
