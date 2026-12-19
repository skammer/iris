(ns agent.runtime.loop
  "Core agent loop for one chat turn. Plans model calls, streams deltas, executes
   tools, handles approvals/retries/fallbacks, and emits normalized events while
   leaving persistence and transports to the chat layer."
  (:refer-clojure :exclude [run!])
  (:require
   [agent.runtime.tokens :as token-count]
   [agent.defaults :as defaults]
   [agent.logging :as logging]
   [agent.llm.messages :as llm-messages]
   [agent.mcp.result :as mcp-result]
   [agent.planner :as planner]
   [agent.runtime.calls :as calls]
   [agent.runtime.cancel :as cancel]
   [agent.runtime.context-pack :as context-pack]
   [agent.runtime.context-view :as context-view]
   [agent.runtime.turn-policy :as turn-policy]
   [agent.runtime.doom-loop :as doom-loop]
   [agent.runtime.events :as runtime-events]
   [agent.runtime.messages :as runtime-messages]
   [agent.runtime.nudge :as nudge]
   [agent.runtime.result :as result-tool]
   [agent.runtime.tool-router :as tool-router]
   [agent.runtime.user-answer :as user-answer]
   [agent.security :as security]
   [agent.util :as util]
   [clojure.string :as str]))

(defn- approval-receipts [receipts]
  (filter #(= :approval-required (keyword (:status %))) receipts))

(defn- approval-required? [receipt]
  (= :approval-required (keyword (:status receipt))))

(defn- complete-receipt [receipts]
  (some (fn [receipt]
          (cond
            (= :completed (keyword (:status receipt))) receipt
            (and (= :ok (keyword (:status receipt)))
                 (not (mcp-result/receipt? receipt))
                 (true? (get-in receipt [:result :terminate])))
            (assoc receipt :result (get-in receipt [:result :content]))))
        receipts))

(defn- approval-message [approvals]
  (str "Tool approval required: "
       (str/join ", "
                 (map (fn [approval]
                        (str (:tool-name approval) " approval_id=" (:id approval)))
                      approvals))))

(defn- tool-call-key [value]
  (when-let [tool-call-id (:tool-call-id value)]
    [(some-> (:tool-name value) keyword) tool-call-id]))

(defn- input-key [value]
  ;; Same fingerprint as agent.tools.approvals/input-hash so approval
  ;; alignment cannot drift from approval validation.
  [(some-> (:tool-name value) keyword) (security/canonical-json (:input value))])

(defn- align-approval-reasons [receipts approvals]
  (let [approvals-by-tool-call (group-by tool-call-key (filter :tool-call-id approvals))
        approvals-by-input (group-by input-key approvals)]
    (mapv (fn [receipt]
            (if-not (approval-required? receipt)
              receipt
              (let [approval (or (some-> (tool-call-key receipt)
                                         approvals-by-tool-call
                                         first)
                                 (some-> (input-key receipt)
                                         approvals-by-input
                                         first))]
                (if-let [{:keys [decision reason]} (:magi-review approval)]
                  (update receipt :reason str " (MAGI: " (name decision) " — " reason ")")
                  receipt))))
          receipts)))

(defn- apply-context-injectors [messages injectors]
  (llm-messages/messages->internal
   (concat (mapcat (fn [injector]
                     (vec (or (injector {:messages messages}) [])))
                   injectors)
           messages)))

(defn- usage+ [a b]
  (merge-with (fn [x y]
                (cond
                  (nil? y) x
                  (and (number? x) (number? y)) (+ x y)
                  :else y))
              (or a {})
              (or b {})))

(defn- retry-events! [sink base verdict step-no]
  (runtime-events/emit! sink :guardrail-blocked base {:step step-no
                                                      :action (name (:action verdict))
                                                      :reason (name (:reason verdict))
                                                      :fingerprint (:fingerprint verdict)})
  (runtime-events/emit! sink :nudge-injected base {:step step-no
                                                   :reason (name (:reason verdict))
                                                   :content (:content verdict)}))

(defn- terminal-result
  "Canonical terminal return map for run!. Every terminal branch returns the
   same seven base keys; `extra` carries any branch-specific keys. Centralising
   the shape here means a contract change touches one site instead of nine
   (a missed site is how the max-token branch silently drifted)."
  ([content request-id final-messages trace usage stop-reason stream?]
   (terminal-result content request-id final-messages trace usage stop-reason stream? nil))
  ([content request-id final-messages trace usage stop-reason stream? extra]
   (merge {:content content
           :request-id request-id
           :final-messages final-messages
           :trace trace
           :usage usage
           :stop-reason stop-reason
           :stream? stream?}
          extra)))

;; Terminal emitters. Each one owns the event sequence and terminal-result
;; shape for exactly one way the loop can end; run! itself only decides
;; WHICH ending applies. `env` carries the per-run constants
;; {:sink :base :request-id :stream?}.

(defn- fatal-guardrail! [{:keys [sink base request-id stream?]} verdict step-no final-messages trace usage]
  (let [content (or (:content verdict) runtime-messages/guardrail-exhausted-content)]
    (runtime-events/emit-terminal-message! sink base content {:stop-reason :guardrail-exhausted
                                                              :metadata {:reason (some-> (:reason verdict) name)}})
    (runtime-events/emit! sink :agent-end base {:steps (inc step-no)
                                                :stop-reason :guardrail-exhausted
                                                :stream stream?})
    (terminal-result content request-id
                     (conj final-messages {:role "assistant" :content content})
                     trace usage :guardrail-exhausted stream?
                     {:guardrail? true})))

(defn- max-steps-terminal! [{:keys [sink base request-id stream?]} step-no final-messages trace usage]
  (runtime-events/emit-terminal-message! sink base runtime-messages/max-steps-content {:stop-reason :max-steps})
  (runtime-events/emit! sink :agent-end base {:steps step-no :stop-reason :max-steps :stream stream?})
  (terminal-result runtime-messages/max-steps-content request-id
                   (conj final-messages {:role "assistant" :content runtime-messages/max-steps-content})
                   trace usage :max-steps stream?))

(defn- max-tokens-terminal! [{:keys [sink base request-id stream?]} llm-response step-no final-messages trace usage]
  (runtime-events/emit-max-token-truncation! sink base request-id llm-response)
  (runtime-events/emit! sink :agent-end base {:steps (inc step-no)
                                              :stop-reason :max-tokens
                                              :stream stream?})
  (terminal-result runtime-messages/max-tokens-content request-id
                   (conj final-messages {:role "assistant" :content runtime-messages/max-tokens-content})
                   trace usage :max-tokens stream?
                   {:error? true}))

(defn- handle-doom-loop!
  [{:keys [env doom-loop-config* doom-loop-hits session-id result-tool?]}
   {:keys [step-no final-messages trace answer-only?] :as turn}
   {:keys [usage* planner-visible-messages]} doom-check]
  (let [{:keys [sink base request-id stream?]} env
        hits (when (and doom-loop-hits session-id)
               (doom-loop/register-hit! doom-loop-hits session-id (System/currentTimeMillis)))
        action (cond
                 (or answer-only? (nil? hits) (>= hits 3)) :stop
                 (= hits 2) :answer-only
                 :else :retry)
        config doom-loop-config*
        call (:call doom-check)
        {:keys [status error-type exit http-status] :as last-result} (:last-result doom-check)
        sequence? (= :repeated-sequence (:detection doom-check))
        content (str (case (:detection doom-check)
                       :tools-disabled "Stopped: tool call attempted during final answer."
                       :repeated-sequence "Stopped: repeated tool-call sequence detected."
                       runtime-messages/doom-loop-content)
                     (when-let [tool-name (:tool-name call)] (str " Tool: " tool-name "."))
                     (when status (str " Last result: " (name status)
                                       (when error-type (str " (" (name error-type) ")"))
                                       (when (some? exit) (str ", exit " exit))
                                       (when (some? http-status) (str ", HTTP " http-status))
                                       ".")))
        payload (cond-> {:kind :doom-loop-detected
                         :action action :session-hits hits :window-ms doom-loop/hit-window-ms
                         :detection (:detection doom-check)
                         :count (:count doom-check)
                         :threshold (if sequence?
                                      (:sequence-threshold config)
                                      (:threshold config))
                         :window-size (if sequence?
                                        (:sequence-window-size config)
                                        (:window-size config))}
                  call (assoc :tool-name (:tool-name call)
                              :input (:input call)
                              :fingerprint (:fingerprint call))
                  (seq last-result) (assoc :last-result last-result)
                  sequence? (assoc :sequence-length (:sequence-length doom-check)
                                   :sequence (:sequence doom-check)))]
    (runtime-events/emit! sink :tool-execution-update base payload)
    (let [attrs (merge base (select-keys payload [:action :session-hits :tool-name :detection :sequence-length]))]
      (if (= :stop action)
        (logging/log-error! :agent.runtime/doom-loop (ex-info content {:type :doom-loop}) (assoc attrs :level :error))
        (logging/log! :agent.runtime/doom-loop attrs)))
    (if (= :stop action)
      (do
        (runtime-events/emit-terminal-message! sink base content {:stop-reason :doom-loop :metadata payload})
        (runtime-events/emit! sink :agent-end base {:steps (inc step-no)
                                                    :stop-reason :doom-loop
                                                    :stream stream?})
        (terminal-result content request-id
                         (conj final-messages {:role "assistant" :content content})
                         trace usage* :doom-loop stream?
                         {:guardrail? true
                          :doom-loop payload}))
      (let [prompt (str "Blocked the entire batch before execution. "
                        (if sequence?
                          (str "Repeated a " (:sequence-length doom-check) "-step tool sequence")
                          "Repeated an identical call")
                        " involving " (:tool-name call) " without progress. "
                        (if (= action :answer-only)
                          (str "No more tool work. Give the final answer now using existing evidence, "
                               "and state any gaps." (when result-tool? " Submit via return_result."))
                          "Do not repeat it. Answer from existing evidence or use a different approach."))]
        (runtime-events/emit! sink :turn-end base {:step step-no :receipts [] :blocked? true})
        {:next-turn (assoc (turn-policy/advance turn
                            {:planner-messages planner-visible-messages :usage usage*
                             :prompt (nudge/nudge-message {:reason :doom-loop :content prompt})})
                           :answer-only? (= action :answer-only))}))))

(defn- completed-terminal!
  [{:keys [sink base request-id stream?]} content llm-response step-no final-messages trace usage]
  (runtime-events/emit! sink :message-end base
                        (cond-> {:role "assistant"
                                 :content content
                                 :final? true
                                 :stop-reason :completed}
                          (:usage llm-response) (assoc :metadata {:usage (:usage llm-response)})))
  (runtime-events/emit! sink :agent-end base {:steps (inc step-no)
                                              :stop-reason :completed
                                              :stream stream?})
  (terminal-result content request-id
                   (conj final-messages {:role "assistant" :content content})
                   trace usage :completed stream?))

(defn- approval-terminal!
  [{:keys [sink base request-id stream? on-approval-checkpoint!]} approvals pending-receipts step-no final-messages trace usage]
  (let [content (approval-message approvals)]
    (runtime-events/emit! sink :tool-execution-update base {:kind :approval-required
                                                            :approvals approvals
                                                            :receipts pending-receipts})
    (runtime-events/emit-terminal-message! sink base content {:stop-reason :approval-required
                                                              :approvals approvals})
    (when on-approval-checkpoint! (on-approval-checkpoint!))
    (runtime-events/emit! sink :agent-end base {:steps (inc step-no)
                                                :stop-reason :approval-required
                                                :stream stream?})
    (terminal-result content request-id
                     (conj final-messages {:role "assistant" :content content})
                     trace usage :approval-required stream?
                     {:approvals approvals})))

(defn- user-answer-terminal!
  [{:keys [sink base request-id stream?]} wait step-no final-messages trace usage]
  (let [content (:question wait)
        stop-reason :user-answer-required]
    (runtime-events/emit! sink :message-end base
                          {:role "assistant" :content content :final? true
                           :stop-reason stop-reason :user-answer-wait wait
                           :metadata {:user-answer-wait-id (:id wait)}})
    (runtime-events/emit! sink :agent-end base {:steps (inc step-no) :stop-reason stop-reason :stream stream?})
    (terminal-result content request-id
                     (conj final-messages {:role "assistant" :content content})
                     trace usage stop-reason stream? {:user-answer-wait wait})))

(defn- cancelled-terminal!
  ([env e] (cancelled-terminal! env e [] [] {}))
  ([{:keys [sink base request-id stream?]} e final-messages trace usage]
   (runtime-events/emit-terminal-message! sink base runtime-messages/stopped-content {:stop-reason :cancelled})
   (runtime-events/emit! sink :agent-end base {:stop-reason :cancelled
                                              :message (.getMessage ^Throwable e)
                                              :stream stream?})
   (terminal-result runtime-messages/stopped-content request-id
                    (conj final-messages {:role "assistant" :content runtime-messages/stopped-content})
                    trace usage :cancelled stream?
                    {:cancelled? true})))

(defn- prompt-sections [messages]
  (into [] (keep #(get-in % [:metadata :prompt-section])) messages))

(defn- prompt-revision [system-prompt sections tools]
  (security/sha256-hex (security/canonical-json [system-prompt sections tools])))

(defn- composition [messages]
  (mapv (fn [{:keys [role content metadata]}]
          (let [{:keys [source revision]} (:prompt-section metadata)]
            {:role role :source (cond (:runtime/meter metadata) :meter
                                      (:runtime/context-note metadata) :working-note
                                      (map? source) (:name source)
                                      :else source)
             :scope (when (map? source) (:scope source))
             :revision revision :tokens (token-count/estimate content)}))
        messages))

(defn- accepted-response? [response]
  (and (seq response)
       (not (:error response)) (not (:cancelled? response))
       (not (contains? #{"cancelled" "aborted" "error" "content_filter" "refusal"}
                       (some-> (:stop-reason response) name)))))

(defn- plan-attempt!
  [{:keys [planner-messages fallback-messages context-pack-fn planner-fn
           system-prompt tools model provider-config request-id session-id step-no
           chat-profile* state telemetry observer trace agent-id* on-content-delta
           stream?* emit-thinking! event-sink base cancellation-token system-prompt-fn active-tools
           overflow-retry? prior-token-count last-prompt-revision take-steering! steering-repacked?
           record-invocation! run-usage previous-request context-view skipped-edit]
    :as ctx}]
  (let [{original :messages repairs :repairs} (runtime-messages/normalize-chat-history planner-messages)
        proposal (context-view/consume! context-view original)
        edit (or (:edit proposal) skipped-edit)
        planner-messages* (or (:messages proposal) original)
        _ (when (:messages proposal) (reset! fallback-messages original))
        _ (when (seq repairs)
            (runtime-events/emit! event-sink :message-update base {:kind :history-repaired :repairs repairs}))
        routed (tool-router/route-tools {:tools tools :profile chat-profile* :active-tools active-tools
                                         :messages planner-messages*})
        routed-tools (:tools routed)
        allowed-tools (:allowed-tools routed)
        system-prompt* (if system-prompt-fn (system-prompt-fn routed-tools) system-prompt)
        wire-tools (planner/native-tool-definitions routed-tools)
        context-pack-raw (context-pack-fn {:messages planner-messages*
                                           :edit edit
                                           :system-prompt system-prompt*
                                           :tools wire-tools
                                           :model model
                                           :provider-config provider-config
                                           :request-id request-id
                                           :session-id session-id
                                           :cancellation-token cancellation-token
                                           :overflow-retry? overflow-retry?
                                           :prior-usage @run-usage
                                           :current-usage #(deref run-usage)
                                           :on-summary-usage #(vswap! run-usage usage+ %)
                                           :previous-request @previous-request
                                           :step step-no})
        context-pack (cond
                       (vector? context-pack-raw) {:messages context-pack-raw}
                       (map? context-pack-raw) context-pack-raw
                       :else {:messages planner-messages*})
        planner-visible-messages (or (:messages context-pack) planner-messages*)
        _ (when-not (:messages proposal) (reset! fallback-messages planner-visible-messages))
        _ (when (contains? context-pack :tokens-before)
            (runtime-events/emit! event-sink :message-update base
                                  {:kind :context-budget
                                   :step step-no
                                   :tokens-before (:tokens-before context-pack)
                                   :tokens-after (:tokens-after context-pack)
                                   :window (:window context-pack)
                                   :calibrated? (:calibrated? context-pack)
                                   :remaining-tokens (:remaining-tokens context-pack)
                                   :budgets (:budgets context-pack)
                                   :decisions (:decisions context-pack)}))
        _ (doseq [warning (:warnings context-pack)]
            (runtime-events/emit! event-sink :message-update base {:kind :context-warning
                                                                   :step step-no
                                                                   :warning warning}))
        _ (cancel/throw-if-cancelled! cancellation-token)
        new-steering (when (and take-steering! (not steering-repacked?)) (seq (take-steering!)))]
    (if new-steering
      (recur (assoc ctx :planner-messages (into @fallback-messages new-steering)
                        :skipped-edit (when edit {:status :stale :revision (:revision edit)})
                        :steering-repacked? true))
      (let [_ (when (or (:reject-oversize? context-pack)
                        (and overflow-retry?
                             (not (and (number? (:tokens-after context-pack))
                                       (< (:tokens-after context-pack) prior-token-count)))))
                (throw (ex-info "Context exceeds the selected model window. Shorten the input or choose a larger model."
                                {:type :context-overflow
                                 :local-limit? true
                                 :tokens (:tokens-after context-pack)})))
            ;; The meter belongs to this provider request only. Never append to history.
            request-messages (context-pack/request-messages (assoc context-pack :messages planner-visible-messages))
            sections (prompt-sections planner-visible-messages)
            revision (prompt-revision system-prompt* sections wire-tools)
            _ (when (and system-prompt-fn (not= @last-prompt-revision revision))
                (reset! last-prompt-revision revision)
                (runtime-events/emit! event-sink :message-update base
                                      {:kind :prompt-plan :step step-no :revision revision
                                       :sections sections :tools (mapv :name routed-tools)}))
            invocation {:phase :model :step step-no :prompt-revision revision
                        :edit edit
                        :composition (composition (cond->> request-messages
                                                    (seq system-prompt*) (cons {:role "system" :content system-prompt*
                                                                                :metadata {:prompt-section {:source :system}}})))
                        :packing (select-keys context-pack [:tokens-before :tokens-after :max-output-tokens :window :remaining-tokens])
                        :decisions (mapv :action (:decisions context-pack))
                        :tools routed-tools :discoverable-tools (:discoverable-tools routed)}
            attempt (volatile! (when record-invocation! (record-invocation! invocation)))
            started (volatile! (System/nanoTime))
            first-token (atom nil)
            elapsed #(quot (- (System/nanoTime) @started) 1000000)
            outcome! (fn [status response]
                       (when-let [record! (:record-outcome! ctx)]
                         (when-let [id (:id @attempt)]
                           (record! id {:status status :ttft-ms @first-token :duration-ms (elapsed)
                                        :stop (some-> (:stop-reason response) str)
                                        :usage (into {} (filter (comp number? val))
                                                     (select-keys (:usage response) [:prompt-tokens :completion-tokens
                                                                                    :cached-tokens :tokens]))}))))
            _ (cancel/throw-if-cancelled! cancellation-token)
            plan-opts (cond-> {:messages request-messages
                               :state state
                               :tools routed-tools
                               :telemetry telemetry
                               :observer observer
                               :trace trace
                               :agent-id agent-id*
                               :request-id request-id
                               :session-id session-id
                               :model model
                               :system-prompt system-prompt*
                               :cancellation-token cancellation-token
                               :context-pack context-pack
                               :tool-choice (when (and (:force-tool-choice? chat-profile*) (seq routed-tools))
                                              "required")
                                :on-content-delta (when on-content-delta
                                                   (fn [chunk]
                                                     (when (seq chunk) (compare-and-set! first-token nil (elapsed)))
                                                     (on-content-delta chunk)))
                               :on-thinking-delta (when stream?* emit-thinking!)}
                        record-invocation!
                        (assoc :on-fallback-attempt
                               (fn [{:keys [messages] :as candidate}]
                                 (outcome! :fallback nil)
                                 (vreset! attempt
                                          (record-invocation!
                                           (merge (dissoc invocation :packing :decisions)
                                                  (select-keys candidate [:provider :model :provider-type])
                                                  {:phase :model-fallback :composition (composition messages)
                                                   :prompt-revision (prompt-revision system-prompt* (prompt-sections messages)
                                                                                     wire-tools)})))
                                 (reset! first-token nil)
                                 (vreset! started (System/nanoTime))))
                        (:max-output-tokens context-pack)
                        (assoc :max-tokens (:max-output-tokens context-pack)))
            step (try
                   (planner-fn provider-config plan-opts)
                   (catch Exception e
                     (outcome! :failed nil)
                     (if (= :context-overflow (:type (ex-data e)))
                       (throw (ex-info (.getMessage e) (assoc (ex-data e) :tokens (:tokens-after context-pack)) e))
                       (throw e))))
            response (:llm-response step)
            accepted? (and (accepted-response? response) (not (cancel/cancelled? cancellation-token)))]
        (outcome! (if accepted? :completed :failed) response)
        (vswap! run-usage usage+ (:usage response))
        (vreset! previous-request
                 (when accepted? (context-pack/usage-baseline context-pack response model system-prompt* wire-tools)))
        (cancel/throw-if-cancelled! cancellation-token)
        (when accepted? (context-view/accept! context-view context-pack edit))
        ;; Publish only the candidate accepted by this attempt, before the
        ;; assistant message advances the persisted branch.
        ;; A later automatic summary of an edited view is also turn-local.
        (when-let [compaction (and accepted? (not (some-> context-view deref :edited?))
                                   (:compaction context-pack))]
          (runtime-events/emit! event-sink :message-update base
                                {:kind :context-compacted :step step-no :compaction compaction}))
        {:step step :planner-visible-messages (if accepted? planner-visible-messages @fallback-messages)
         :allowed-tools allowed-tools
         :discoverable-tools (:discoverable-tools routed)}))))

(defn- worker-step [ctx]
  (if (and (:private-worker? ctx) (:result-tool? ctx))
    (let [left (- (:max-steps ctx) (:step-no ctx))]
      (cond-> ctx
        (= left 1) (assoc :tools [result-tool/tool] :active-tools [])
        (<= left 2) (update :planner-messages conj
                            {:role "user"
                             :content (if (= left 1)
                                        "Private worker budget exhausted. Only return_result is available. Report verified work and any remaining gaps now."
                                        "One work step remains before return_result. Finish writes or stage any justified update now.")})))
    ctx))

(defn- plan-turn! [{:keys [fallback-messages attempt-visible? discard-pending-deltas! take-steering!]
                   :as ctx}]
  (try
    (plan-attempt! (cond-> ctx
                     take-steering! (update :planner-messages into (take-steering!))))
    (catch Exception e
      (let [{:keys [type tokens local-limit?]} (ex-data e)]
        (if (and (= :context-overflow type) (number? tokens)
                 (not local-limit?) (not @attempt-visible?))
          (do
            (discard-pending-deltas!)
            (plan-attempt! (assoc ctx :planner-messages @fallback-messages
                                 :overflow-retry? true :prior-token-count tokens)))
          (throw e))))))

(defn- recover!
  [{:keys [cancellation-token env fallback-fn result-tool? delta-emitted? attempt-visible? event-sink base fallback-messages stream?* emit-delta! request-id planning-step]} e]
  (if (or (cancel/cancelled? cancellation-token)
          (= :chat-cancelled (some-> e ex-data :type)))
    (cancelled-terminal! env e)
    (if (and fallback-fn (not result-tool?) (not @attempt-visible?)
             (not= :context-overflow (:type (ex-data e))))
      (try
        (reset! delta-emitted? false)
        (runtime-events/emit! event-sink :message-start base {:role "assistant"
                                                              :fallback? true
                                                              :reason (.getMessage e)})
        (let [fallback (fallback-fn {:messages @fallback-messages
                                     :error e
                                     :step @planning-step
                                     :stream? stream?*
                                     :emit-delta emit-delta!})
              _ (cancel/throw-if-cancelled! cancellation-token)
              content (:content fallback)]
          (when-not @delta-emitted?
            (emit-delta! content))
          (runtime-events/emit! event-sink :message-end base {:role "assistant"
                                                              :content content
                                                              :final? true
                                                              :fallback? true
                                                              :stop-reason (if (:error? fallback) :error :completed)})
          (runtime-events/emit! event-sink :agent-end base
                                (merge {:stop-reason (if (:error? fallback) :error :completed)
                                        :fallback? true
                                        :stream stream?*}
                                       (select-keys fallback [:initial-error :initial-type :fallback-error])))
          (merge (terminal-result content request-id
                                  [{:role "assistant" :content content}]
                                  [] (:usage fallback {})
                                  (if (:error? fallback) :error :completed) stream?*)
                 fallback))
        (catch Exception fallback-error
          (when (= :chat-persistence-failed (:type (ex-data fallback-error))) (throw fallback-error))
          (if (cancel/cancelled? cancellation-token)
            (cancelled-terminal! env fallback-error)
            (let [content (str "Chat failed: " (.getMessage fallback-error))]
            (runtime-events/emit! event-sink :message-end base {:role "assistant"
                                                                :content content
                                                                :final? true
                                                                :fallback? true
                                                                :stop-reason :error})
            (runtime-events/emit! event-sink :agent-end base {:stop-reason :error
                                                              :fallback? true
                                                              :message (.getMessage fallback-error)
                                                              :initial-error (.getMessage e)
                                                              :stream stream?*})
            (terminal-result content request-id
                             [{:role "assistant" :content content}]
                             [] {} :error stream?*
                             {:error? true})))))
      (if (= :context-overflow (:type (ex-data e)))
        (let [content "Context exceeds the selected model window. Shorten the input or choose a larger model."]
          (runtime-events/emit-terminal-message! event-sink base content
                                                 {:stop-reason :context-overflow :error-type :context-overflow})
          (runtime-events/emit! event-sink :agent-end base {:stop-reason :context-overflow :stream stream?*})
          (terminal-result content request-id [{:role "assistant" :content content}]
                           [] {} :context-overflow stream?* {:error? true}))
        (do
          (runtime-events/emit! event-sink :agent-end base {:stop-reason :planner-error
                                                          :message (.getMessage e)
                                                          :type (some-> e ex-data :type)
                                                          :stream stream?*})
          (throw e))))))

(defn- submit-result!
  [{:keys [env event-sink base request-id tool-output-max-chars discard-pending-deltas! emit-delta!]}
   {:keys [step-no trace final-messages nudge-state] :as turn}
   {:keys [submission llm-response0 step planner-visible-messages usage*]}]
  (let [_ (discard-pending-deltas!)
        error (:error submission)
        receipts (result-tool/receipts llm-response0 error)
        protocol (if (seq (:tool-calls llm-response0))
                   (runtime-events/emit-tool-turn! event-sink base request-id llm-response0
                                                  (:tool-calls llm-response0) receipts tool-output-max-chars)
                   (do
                     (runtime-events/emit! event-sink :message-end base
                                          {:role "assistant" :content (:content llm-response0 "")
                                           :audit? true :final? false})
                     [{:role "assistant" :content (:content llm-response0 "")}]))
        trace* (conj trace {:step step-no :directives (:directives step) :receipts receipts})
        final-messages* (into final-messages protocol)]
    (runtime-events/emit! event-sink :turn-end base
                         {:step step-no :directives (:directives step) :receipts receipts})
    (if error
      (let [verdict (turn-policy/result-verdict nudge-state error)]
        (retry-events! event-sink base verdict step-no)
        (if (= :retry (:action verdict))
          {:next-turn (turn-policy/advance turn
                       {:planner-messages planner-visible-messages :protocol protocol
                        :prompt {:role "user" :content error} :trace-entry (peek trace*)
                        :usage usage* :nudge-state (update nudge-state :result-retries (fnil inc 0))})}
          (fatal-guardrail! env verdict step-no final-messages* trace* usage*)))
      (let [content (:content submission)]
        (emit-delta! content)
        (assoc (completed-terminal! env content llm-response0 step-no final-messages* trace* usage*)
               :result-submitted? true)))))

(defn- newly-activated-tools [receipts]
  (into []
        (comp (filter #(and (= :tool_search (keyword (:tool-name %)))
                            (not (mcp-result/receipt? %))
                            (= :ok (:status %))))
              (mapcat #(get-in % [:result :activate-tools])))
        receipts))

(defn- persist-tool-round! [event-sink base request-id llm-response receipts chars]
  (when-let [calls (seq (:tool-calls llm-response))]
    (runtime-events/emit-tool-turn! event-sink base request-id llm-response calls receipts chars)))

(defn- execute-tool-round! [execute! step calls user-answer-enabled?]
  (let [tool-names (mapv calls/tool-name-of calls)]
    (if (and (> (count calls) 1)
             (or (some #{:wait_for} tool-names)
                 (and user-answer-enabled? (some user-answer/tool-names tool-names))))
      {:receipts (mapv (fn [idx call tool-name]
                         {:status :error :tool-name tool-name :tool-call-id (calls/call-id idx call)
                          :input (calls/call-input call) :error-type :validation-failed
                          :reason (if (some #{:wait_for} tool-names)
                                    "Call wait_for alone. No calls in this batch executed."
                                    "Ask one question in a tool call by itself. Other calls in this batch did not execute.")})
                       (range) calls tool-names)}
      (execute! step))))

(defn public-progress [response]
  ;; Never preview raw deltas. Only an explicit safe status or a fixed label is public.
  (when (seq (:tool-calls response))
    (or (some-> (when (string? (:content response))
                  (re-find #"^\s*<progress>([\p{L}\p{M}\p{N}\p{So}\x{200D}\x{1F3FB}-\x{1F3FF} ,.!?…:()—–-]{1,96})</progress>"
                           (:content response)))
                second str/trim not-empty)
        (case (calls/tool-name-of (first (:tool-calls response)))
          :spawn_agent "🧵 Запускаю агента…"
          :send_message "💬 Обсуждаю с агентами…"
          (:inbox :read_thread :list_agents) "📬 Проверяю ответы…"
          :web_search "🔎 Ищу информацию…"
          :web_extract "📖 Читаю источники…"
          nil))))

(defn- execute-turn!
  [{:keys [env event-sink base request-id doom-loop-config* execute-step-fn cancellation-token
           chat-profile* approval-fn tool-output-max-chars delta-emitted? emit-delta!
           discard-pending-deltas! flush-pending-deltas! user-answer-enabled? mcp-tool-names] :as ctx}
   {:keys [step-no doom-loop-state trace final-messages nudge-state] :as turn}
   {:keys [executable-step step* llm-response planner-visible-messages usage* allowed-tools] :as plan}]
  (let [doom-check (if (and (:answer-only? turn)
                            (or (seq (:tool-calls llm-response))
                                (some #(= :tool-call (keyword (:type %))) (:directives executable-step))))
                     {:detected? true :detection :tools-disabled
                      :call (first (doom-loop/tool-calls executable-step mcp-tool-names))}
                     (doom-loop/check-step doom-loop-state doom-loop-config* executable-step mcp-tool-names))
        doom-loop-state* (:state doom-check)]
    (if (:detected? doom-check)
      (do
        (discard-pending-deltas!)
        (handle-doom-loop! ctx turn plan doom-check))
      (let [_ (when-let [status (public-progress llm-response)]
                (runtime-events/emit! event-sink :message-update base {:kind :progress :status-text status}))
            executed (execute-tool-round! execute-step-fn executable-step (:tool-calls llm-response) user-answer-enabled?)
            cancelled? (cancel/cancelled? cancellation-token)
            receipts (:receipts executed)
            parked? (some #(and (= :ok (:status %)) (= :wait_for (keyword (:tool-name %)))
                                (not (mcp-result/receipt? %)) (true? (get-in % [:result :parked]))) receipts)
            wait (when user-answer-enabled?
                   (some (fn [receipt]
                           (when (and (= :ok (:status receipt))
                                      (not (mcp-result/receipt? receipt))
                                      (user-answer/tool-names (keyword (:tool-name receipt))))
                             (get-in receipt [:result :user-answer-wait]))) receipts))
            doom-loop-state* (doom-loop/observe-results doom-loop-state* executable-step receipts mcp-tool-names)
            post-verdict (nudge/check-after-exec chat-profile* nudge-state {:receipts receipts})
            trace-entry {:step step-no :directives (:directives step*) :receipts receipts}
            trace* (conj trace trace-entry)]
        (case (cond cancelled? :cancelled wait :user-answer parked? :park :else (turn-policy/post-action post-verdict))
          :cancelled
          (do
            (discard-pending-deltas!)
            (let [protocol (persist-tool-round! event-sink base request-id llm-response receipts
                                                tool-output-max-chars)]
              (cancelled-terminal! env (cancel/cancelled-error) (into final-messages protocol)
                                   trace* usage*)))

          :park
          (do
            (discard-pending-deltas!)
            (runtime-events/emit! event-sink :turn-end base {:step step-no :receipts receipts})
            (let [messages (into final-messages (persist-tool-round! event-sink base request-id llm-response
                                                                    receipts tool-output-max-chars))]
              (runtime-events/emit! event-sink :agent-end base {:steps (inc step-no) :stop-reason :agent-wait})
              (terminal-result "" request-id messages trace* usage* :agent-wait (:stream? env))))

          :user-answer
          (do
            (discard-pending-deltas!)
            (runtime-events/emit! event-sink :turn-end base {:step step-no :directives (:directives step*) :receipts receipts})
            (user-answer-terminal! env wait step-no
                                   (into final-messages (persist-tool-round! event-sink base request-id llm-response
                                                                            receipts tool-output-max-chars))
                                   trace* usage*))

          :retry
          (do
            (discard-pending-deltas!)
            (retry-events! event-sink base post-verdict step-no)
            (runtime-events/emit! event-sink :turn-end base {:step step-no
                                                             :directives (:directives step*)
                                                             :receipts receipts})
            {:next-turn (turn-policy/advance turn
                    {:planner-messages planner-visible-messages
                     :protocol (persist-tool-round! event-sink base request-id llm-response receipts
                                                    tool-output-max-chars)
                     :execution-state (:state executed) :prompt (nudge/nudge-message post-verdict)
                     :trace-entry trace-entry :usage usage* :doom-loop-state doom-loop-state*
                     :nudge-state (-> nudge-state
                                      (nudge/record-execution executable-step receipts)
                                      (nudge/record-retry post-verdict))})})

          :fatal
          (do
            (discard-pending-deltas!)
            (retry-events! event-sink base post-verdict step-no)
            (fatal-guardrail! env post-verdict step-no
                              (into final-messages (persist-tool-round! event-sink base request-id llm-response
                                                                      receipts tool-output-max-chars))
                              trace* usage*))

          :accept
          (do
            (flush-pending-deltas!)
            (let [approval-needed (vec (approval-receipts receipts))
                  calls-by-id (into {} (map (juxt :id identity)) (:tool-calls llm-response))
                  approvals (when (seq approval-needed)
                              (if approval-fn
                                (approval-fn (mapv (fn [receipt]
                                                     (assoc receipt :tool-step step-no
                                                            :allowed-tools allowed-tools
                                                            :raw-input (some-> (calls-by-id (:tool-call-id receipt))
                                                                               calls/call-input)))
                                                   approval-needed))
                                approval-needed))
                  receipts* (if (seq approvals)
                              (align-approval-reasons receipts approvals)
                              receipts)
                  approval-needed* (vec (approval-receipts receipts*))]
              (runtime-events/emit! event-sink :turn-end base {:step step-no
                                                               :directives (:directives step*)
                                                               :receipts receipts*})
              (let [protocol-messages (persist-tool-round! event-sink base request-id llm-response
                                                           receipts* tool-output-max-chars)
                    final-messages* (into final-messages protocol-messages)
                    receipt (complete-receipt receipts)]
                (case (turn-policy/terminal-action receipt approval-needed*)
                  :complete
                  (let [content (util/result-content (:result receipt))]
                    (when-not @delta-emitted?
                      (emit-delta! content))
                    (completed-terminal! env content llm-response step-no
                                         final-messages* trace* usage*))
                  :approval
                  (approval-terminal! env approvals approval-needed* step-no
                                      final-messages* trace* usage*)
                  :continue
                  {:next-turn (turn-policy/advance turn
                               {:planner-messages planner-visible-messages
                                :protocol protocol-messages
                                :execution-state (:state executed) :trace-entry trace-entry :usage usage*
                                :doom-loop-state doom-loop-state*
                                :nudge-state (nudge/record-execution nudge-state executable-step receipts*)})})))))))))


(defn run!
  [{:keys [messages context-injectors tools
           planner-fn context-pack-fn event-sink
           cancellation-token request-id session-id agent-id max-steps stream?
           tool-output-max-chars doom-loop-config chat-profile on-thinking-delta result-tool?
           on-approval-checkpoint!]
    :as opts
    :or {planner-fn planner/plan-step!
         context-pack-fn identity
         max-steps defaults/chat-max-steps
         tool-output-max-chars defaults/tool-output-max-chars
         doom-loop-config doom-loop/default-config}}]
  (let [base {:entity-type :session :entity-id session-id :request-id request-id}
        agent-id* (or agent-id session-id "chat")
        doom-loop-config* (doom-loop/normalize-config doom-loop-config)
        messages* (apply-context-injectors (vec (or messages [])) context-injectors)
        stream?* (true? stream?)
        env {:sink event-sink :base base :request-id request-id :stream? stream?*
             :on-approval-checkpoint! on-approval-checkpoint!}
        chat-profile* (cond-> (nudge/normalize-profile chat-profile)
                        result-tool? (assoc :respond-tool? false))
        tools (cond-> (vec tools) result-tool? (conj result-tool/tool))
        mcp-tool-names (into #{} (comp (filter #(= :mcp (keyword (:source %)))) (map (comp keyword :name))) tools)
        fallback-messages (atom messages*)
        run-usage (volatile! {})
        planning-step (volatile! 0)
        delta-emitted? (atom false)
        attempt-visible? (atom false)
        pending-deltas (atom [])
        buffer-deltas? (or result-tool? (nudge/enabled? chat-profile*))
        emit-delta! (fn [chunk]
                      (cancel/throw-if-cancelled! cancellation-token)
                      (when (and (string? chunk) (not= "" chunk))
                        (reset! delta-emitted? true)
                        (reset! attempt-visible? true)
                        (runtime-events/emit-message-delta! event-sink base chunk)))
        emit-thinking! (fn [chunk]
                         (cancel/throw-if-cancelled! cancellation-token)
                         (when (and (string? chunk) (not= "" chunk))
                           (reset! attempt-visible? true)
                           (runtime-events/emit-thinking-delta! event-sink base chunk)
                           (when on-thinking-delta
                             (on-thinking-delta chunk))))
        flush-pending-deltas! (fn []
                                (doseq [chunk @pending-deltas]
                                  (emit-delta! chunk))
                                (reset! pending-deltas []))
        discard-pending-deltas! #(reset! pending-deltas [])
        on-content-delta (when stream?*
                           (fn [chunk]
                             (cancel/throw-if-cancelled! cancellation-token)
                             (when (and (string? chunk) (not= "" chunk))
                               (if buffer-deltas?
                                 (swap! pending-deltas conj chunk)
                                 (emit-delta! chunk)))))
        ctx (merge opts {:env env :base base :agent-id* agent-id* :tools tools
                         :mcp-tool-names mcp-tool-names
                         :planner-fn planner-fn :context-pack-fn context-pack-fn
                         :run-usage run-usage :previous-request (volatile! nil)
                         :chat-profile* chat-profile* :doom-loop-config* doom-loop-config*
                         :tool-output-max-chars tool-output-max-chars
                         :fallback-messages fallback-messages :planning-step planning-step :last-prompt-revision (atom nil)
                         :delta-emitted? delta-emitted? :attempt-visible? attempt-visible?
                         :stream?* stream?* :emit-delta! emit-delta! :emit-thinking! emit-thinking!
                         :on-content-delta on-content-delta
                         :flush-pending-deltas! flush-pending-deltas!
                         :discard-pending-deltas! discard-pending-deltas!})]
    (runtime-events/emit! event-sink :agent-start base {:message-count (count messages*) :stream stream?*})
    (try
      (loop [turn (turn-policy/initial-turn messages* (doom-loop/new-state) (nudge/new-state))]
        (cancel/throw-if-cancelled! cancellation-token)
        (let [{:keys [step-no trace final-messages usage nudge-state]} turn]
          (if (>= step-no max-steps)
            (max-steps-terminal! env step-no final-messages trace usage)
            (let [_ (vreset! planning-step step-no)
                  _ (runtime-events/emit! event-sink :turn-start base {:step step-no})
                  _ (reset! delta-emitted? false)
                  _ (reset! attempt-visible? false)
                  _ (discard-pending-deltas!)
                  _ (runtime-events/emit! event-sink :message-start base {:role "assistant" :step step-no})
                  planning-ctx (cond-> (worker-step (merge ctx turn))
                                 (:answer-only? turn)
                                 (assoc :tools (if result-tool? [result-tool/tool] [])
                                        :active-tools [] :chat-profile* nudge/default-profile))
                  {:keys [step planner-visible-messages allowed-tools discoverable-tools]}
                  (plan-turn! planning-ctx)
                  _ (cancel/throw-if-cancelled! cancellation-token)
                  llm-response0 (:llm-response step)
                  step* (-> step (turn-policy/strip-respond-when-mixed llm-response0)
                            (turn-policy/attach-allowed-tools allowed-tools discoverable-tools step-no))
                  executable-step (select-keys step* [:schema-version :state :directives :receipts])
                  llm-response (:llm-response step*)
                  usage* @run-usage
                  max-token? (runtime-events/max-token-stop-reason? (:stop-reason llm-response))
                  ;; Execute a length-limited batch only if every argument document is complete.
                  max-token-terminal? (and max-token?
                                           (or (empty? (:tool-calls llm-response))
                                               (some (complement calls/complete-arguments?)
                                                     (:tool-calls llm-response))))
                  submission (when (and result-tool? (not max-token-terminal?)) (result-tool/check llm-response0))
                  pre-verdict (nudge/check-before-exec (:chat-profile* planning-ctx) nudge-state
                               {:step executable-step :llm-response llm-response
                                :allowed-tools allowed-tools :max-token? max-token?})
                  plan {:step step :step* step* :executable-step executable-step :allowed-tools allowed-tools
                        :llm-response llm-response :llm-response0 llm-response0 :usage* usage*
                        :submission submission :planner-visible-messages planner-visible-messages}
                  action (turn-policy/next-action {:submission submission :pre-verdict pre-verdict
                                                   :max-token-terminal? max-token-terminal?})
                  outcome
                  (case action
                    :submission (submit-result! ctx turn plan)
                    :execute (execute-turn! ctx turn plan)
                    :retry (do
                             (discard-pending-deltas!)
                             (retry-events! event-sink base pre-verdict step-no)
                             {:next-turn (turn-policy/advance turn
                                           {:planner-messages planner-visible-messages
                                            :prompt (nudge/nudge-message pre-verdict) :usage usage*
                                            :nudge-state (nudge/record-retry nudge-state pre-verdict)})})
                    :fatal (do
                             (discard-pending-deltas!)
                             (retry-events! event-sink base pre-verdict step-no)
                             (fatal-guardrail! env pre-verdict step-no final-messages trace usage*))
                    :max-tokens (do
                                  (discard-pending-deltas!)
                                  (max-tokens-terminal! env llm-response step-no final-messages trace usage*)))]
              (if-let [next-turn (:next-turn outcome)]
                (let [new-tools (newly-activated-tools (:receipts (peek (:trace next-turn))))]
                  (recur (cond-> next-turn
                           (seq new-tools) (update :active-tools
                                                  #(vec (take-last 16 (distinct (concat % new-tools))))))))
                outcome)))))
      (catch Exception e
        (when (= :chat-persistence-failed (:type (ex-data e))) (throw e))
        (update (recover! ctx e) :usage #(usage+ @run-usage %))))))
