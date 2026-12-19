(ns agent.planner
  "Native tool-calling planner facade."
  (:require
   [agent.kernel.schema :as kernel-schema]
   [agent.llm.core :as llm]
   [agent.prompts :as prompts]
   [agent.runtime.trace :as runtime-trace]
   [agent.telemetry :as telemetry]
   [agent.telemetry.observer :as telemetry-observer]
   [agent.util :as util]
   [clojure.string :as str]))

(defn planner-system-prompt
  ([] (prompts/load-prompt "planner-system"))
  ([tools]
   (let [available (into #{} (map (comp keyword :name)) tools)
         sections (cond-> [(str/trim (planner-system-prompt))]
                    (contains? available :context)
                    (conj "Manage your working context when useful. Use context read then replace to keep exact evidence, reorder blocks or condense them into notes for this run. Preserve goals, constraints and result IDs. Editing an early block can invalidate the prompt cache from there onward.")
                    (contains? available :todo_write)
                    (conj "For multi-step work, maintain todo_write state before research.")
                    (every? available [:scratchpad_read :scratchpad_replace])
                    (conj "Use the session scratchpad for compact findings and partial deliverables. Read its current revision before replacing content.")
                    (every? available [:skills_list :skills_read])
                    (conj "Discover workflows with skills_list and load the selected instructions with skills_read.")
                    (contains? available :tool_search)
                    (conj "Use tool_search to discover optional capabilities when the current tools cannot answer the request.")
                    (contains? available :edit)
                    (conj "For targeted changes, use edit with unique, nonoverlapping replacements against the original file.")
                    (contains? available :write)
                    (conj "Use write for new files and complete rewrites.")
                    (contains? available :bash)
                    (conj "Use bash for tests, builds and git. Pass a command and, when needed, a timeout in seconds.")
                    (every? available [:http :web_extract])
                    (conj "Use web_extract for public HTML and http for raw APIs and feeds.")
                    (contains? available :system_reload)
                    (conj "Validate configuration before a runtime reload. A full system_reload rebuilds components in the current JVM. To request follow-up after a full reload, pass resume_message.")
                    (contains? available :system_handoff)
                    (conj "Before restarting the Iris process, record the verification or continuation request in a completed system_handoff call.")
                    (contains? available :cronjob)
                    (conj "Use the agent notification policy when job output determines whether to notify. Instruct that job to call cron_notify only when its condition is met.")
                    (contains? available :magi)
                    (conj "Use MAGI for independent judgment on difficult decisions. Request file review only when the participants need to inspect workspace evidence."))]
     (str/join "\n\n" sections))))

(defn- native-tool-definition
  [{tool-name :name description :description input-schema :input-schema}]
  {:type "function"
   :function {:name (name tool-name)
              :description description
              :parameters input-schema}})

(defn native-tool-definitions [tools]
  (mapv native-tool-definition (or tools [])))

(defn- build-llm-request [{:keys [messages state tools model system-prompt] :as request}]
  (let [tool-defs (native-tool-definitions tools)
        messages* (vec (concat [{:role "system" :content (or system-prompt
                                                              (planner-system-prompt))}]
                               (or messages [])))]
    (cond-> (merge
             (select-keys request [:temperature :max-tokens :top-p :cache-control
                                   :tool-choice :on-content-delta :on-thinking-delta
                                   :session-id :cancellation-token :on-fallback-attempt])
             {:model model
              :messages messages*
              :metadata {:planner true
                         :state state}})
      (seq tool-defs) (assoc :tools tool-defs))))

(defn- response->step [response]
  (if-let [tool-calls (seq (:tool-calls response))]
    {:schema-version kernel-schema/current-step-schema-version
     :state {}
     :directives (vec (llm/tool-calls->directives tool-calls))
     :receipts []}
    {:schema-version kernel-schema/current-step-schema-version
     :state {}
     :directives [{:type :complete
                   :payload {:result (or (:content response) "")}}]
     :receipts []}))

(defn plan-step!
  [provider {:keys [telemetry observer trace agent-id model request-id] :as request}]
  (let [start-ns (System/nanoTime)
        llm-request (build-llm-request request)]
    (try
      (let [response (llm/invoke provider llm-request)
            duration (util/duration-ms start-ns)
            response* (cond-> response
                        (map? (:usage response))
                        (assoc-in [:usage :duration-ms] duration))
            step (-> response*
                     response->step
                     kernel-schema/normalize-step
                     kernel-schema/validate-step!)]
        (telemetry/record-planner! telemetry
                                   {:agent-id agent-id
                                    :duration-ms duration
                                    :success? true
                                    :directive-count (count (:directives step))})
        (when observer
          (telemetry-observer/record-event! observer
                                            {:event-type :llm/call
                                             :payload {:agent-id agent-id
                                                       :model model
                                                       :duration-ms duration
                                                       :success? true
                                                       :tokens (get-in response* [:usage :tokens])
                                                       :prompt-tokens (get-in response* [:usage :prompt-tokens])
                                                       :completion-tokens (get-in response* [:usage :completion-tokens])
                                                       :cached-tokens (get-in response* [:usage :cached-tokens])}}))
        (runtime-trace/record-event! trace
                                     {:event-type :llm.call
                                      :turn-id request-id
                                      :model model
                                      :success true
                                      :payload {:agent-id agent-id
                                                :duration-ms duration
                                                :usage (:usage response*)
                                                :stop-reason (:stop-reason response*)
                                                :tool-call-count (count (:tool-calls response*))}})
        (assoc step :llm-response response*))
      (catch Exception e
        (let [duration (util/duration-ms start-ns)]
          (telemetry/record-planner! telemetry
                                     {:agent-id agent-id
                                      :duration-ms duration
                                      :success? false
                                      :error e})
          (when observer
            (telemetry-observer/record-event! observer
                                              {:event-type :llm/call
                                               :payload {:agent-id agent-id
                                                         :model model
                                                         :duration-ms duration
                                                         :success? false
                                                         :error e}}))
          (runtime-trace/record-event! trace
                                       {:event-type :llm.call
                                        :turn-id request-id
                                        :model model
                                        :success false
                                        :error-message (.getMessage e)
                                        :payload {:agent-id agent-id
                                                  :duration-ms duration}}))
        (throw e)))))
