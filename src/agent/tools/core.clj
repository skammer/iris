(ns agent.tools.core
  "Tool registry and execution kernel. Defines tool contracts, input validation,
   permission checks, approval hooks, lifecycle hooks, and normalized execution
   receipts consumed by the runtime loop."
  (:require
   [agent.mcp.result :as mcp-result]
   [agent.tools.authority :as authority]
   [agent.tools.bundles :as bundles]
   [agent.tools.outcome :as outcome]
   [agent.util :as util]
   [clojure.set :as set]
   [clojure.string :as str]
   [malli.core :as m]
   [malli.error :as me]
   [malli.json-schema :as json-schema]))

(defprotocol ITool
  (execute [this input context])
  (describe [this])
  (health-check [this]))

(defn effect-input [description input]
  (if (and (map? input) (not= :mcp (keyword (:source description))))
    (dissoc input :purpose "purpose")
    input))

(defrecord BasicTool [description execute-fn validate-fn health-fn sensitive-fn]
  ITool
  (execute [_ input context]
    (execute-fn (effect-input description (validate-fn input)) context))
  (describe [_]
    (dissoc description :malli-schema :sensitive-predicate))
  (health-check [_]
    (health-fn)))

(defrecord ToolRegistry [tools before-execute after-execute event-sink approval-check])

(defn tool-error
  ([type message] (tool-error type message {}))
  ([type message details]
   (ex-info message (merge {:type type} details))))

(defn permission-error [required actual]
  (tool-error :permission-denied
              "Insufficient permissions"
              {:required-permissions required
               :actual-permissions actual}))

(defn validation-error [message details]
  (tool-error :validation-failed message details))

(defn- schema-children [schema]
  (let [children (rest schema)]
    (if (map? (first children))
      (rest children)
      children)))

(defn- map-entry-schema [entry]
  (let [[k maybe-props & rest*] entry]
    [k (if (map? maybe-props) (first rest*) maybe-props)]))

(defn- parse-long-string [value]
  (let [value* (str/trim value)]
    (if (re-matches #"[+-]?\d+" value*)
      (try
        (Long/parseLong value*)
        (catch NumberFormatException _
          value))
      value)))

(defn- parse-double-string [value]
  (let [value* (str/trim value)]
    (if (re-matches #"[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?" value*)
      (try
        (Double/parseDouble value*)
        (catch NumberFormatException _
          value))
      value)))

(declare coerce-schema-input)

(defn- coerce-map-input [schema value]
  (if-not (map? value)
    value
    (reduce (fn [acc entry]
              (let [[k child-schema] (map-entry-schema entry)]
                (if (contains? acc k)
                  (update acc k #(coerce-schema-input child-schema %))
                  acc)))
            value
            (schema-children schema))))

(defn- coerce-vector-input [schema value]
  (if-not (vector? value)
    value
    (let [children (schema-children schema)
          item-schema (if (map? (first children))
                        (second children)
                        (first children))]
      (if item-schema
        (mapv #(coerce-schema-input item-schema %) value)
        value))))

(defn- coerce-schema-input [schema value]
  (let [schema-type (if (vector? schema) (first schema) schema)]
    (cond
      (nil? value) nil
      (= :int schema-type) (if (string? value) (parse-long-string value) value)
      (= 'number? schema-type) (if (string? value) (parse-double-string value) value)
      (= number? schema-type) (if (string? value) (parse-double-string value) value)
      (= :boolean schema-type) (if (string? value)
                                 (case (str/lower-case (str/trim value))
                                   "true" true
                                   "false" false
                                   value)
                                 value)
      (and (vector? schema) (= :maybe schema-type))
      (coerce-schema-input (first (schema-children schema)) value)
      (and (vector? schema) (= :map schema-type))
      (coerce-map-input schema value)
      (and (vector? schema) (= :vector schema-type))
      (coerce-vector-input schema value)
      :else value)))

(defn- json-input-schema [input-schema]
  (try
    (json-schema/transform input-schema)
    (catch Exception e
      (throw (validation-error "input-schema must be a valid Malli schema"
                               {:input-schema input-schema
                                :error (.getMessage e)})))))

(def ^:private purpose-entry
  [:purpose
   {:optional true
    :description "Short reason why this tool call is needed for the user's request."}
   :string])

(defn- map-entry-key [entry]
  (first entry))

(defn- add-purpose-field [input-schema]
  (if (and (vector? input-schema)
           (= :map (first input-schema))
           (not (some #(= :purpose (map-entry-key %)) (schema-children input-schema))))
    (let [children (rest input-schema)]
      (if (map? (first children))
        (into [:map (first children)] (concat (rest children) [purpose-entry]))
        (into [:map] (concat children [purpose-entry]))))
    input-schema))

(def ^:private act-permission-fragments
  ["write" "exec" "reload" "send" "request" "call" "delete" "create" "mutate"])

(defn- normalize-operation [operation]
  (case operation
    (:read "read") :read
    (:act "act") :act
    nil))

(defn- action-set [actions]
  (set (keep (fn [action]
               (cond
                 (keyword? action) action
                 (string? action) (keyword (str/lower-case action))
                 :else nil))
	             actions)))

(defn- routing-category-set [categories]
  (set (keep (fn [category]
               (cond
                 (keyword? category) category
                 (string? category) (keyword (str/lower-case category))
                 :else nil))
             categories)))

(defn- act-permission? [permission]
  (let [value (str/lower-case (name permission))]
    (some #(str/includes? value %) act-permission-fragments)))

(defn- derived-operation [operation approval-sensitive? sensitive required-permissions]
  (or (normalize-operation operation)
      (if (or approval-sensitive?
              (true? sensitive)
              (some act-permission? required-permissions))
        :act
	        :read)))

(defn- derived-routing-categories [category operation]
  (let [category* (cond
                    (keyword? category) category
                    (string? category) (keyword (str/lower-case category))
                    :else category)]
    (case category*
      :respond #{:respond}
      :messaging #{:messaging}
      :api #{:web :read}
      :memory (if (= :act operation) #{:write :plan} #{:read :search :plan})
      :system (if (= :act operation) #{:write :run} #{:read :search})
      :mcp (if (= :act operation) #{:write :run :web} #{:read :search :web})
      (case operation
        :act #{:write}
        :read #{:read}
        #{:read}))))

(defn- action-value [input action-key]
  (let [value (get input action-key)]
    (cond
      (keyword? value) value
      (string? value) (keyword (str/lower-case value))
      :else value)))

(defn tool-execution-metadata
  "Return public execution-safety metadata for a tool description."
  [description]
  (select-keys description
               [:operation
                :routing-categories
                :parallel-safe?
                :approval-sensitive?
                :activates-tools?
                :action-key
                :read-only-actions
                :parallel-safe-actions]))

(defn- call-operation [metadata input]
  (let [action-key (:action-key metadata)
        action (when action-key (action-value input action-key))]
    (if (and action (contains? (:read-only-actions metadata) action))
      :read
      (:operation metadata))))

(defn parallel-safe-call?
  [description input]
  (let [metadata (tool-execution-metadata description)
        action-key (:action-key metadata)
        action (when action-key (action-value input action-key))
        action-safe? (and action (contains? (:parallel-safe-actions metadata) action))
        explicit-safe? (true? (:parallel-safe? metadata))
        operation (call-operation metadata input)]
    (and (not (:approval-sensitive? metadata))
         (not (:activates-tools? metadata))
         (or action-safe?
             (and explicit-safe?
                  (contains? #{:read :act} operation))))))

(defn create-tool-description
  [name description & {:keys [version category input-schema wire-input-schema required-permissions timeout-ms source source-details sensitive execution-mode
                              operation routing-categories parallel-safe? approval-sensitive? activates-tools?
                              action-key read-only-actions parallel-safe-actions act-permissions]
                       :or {version "1.0.0"
                            required-permissions #{}
                            timeout-ms 30000
                            source :builtin
                            sensitive false}}]
  (when-not input-schema
    (throw (validation-error "input-schema is required" {:tool-name name})))
  (let [input-schema* (if (= :mcp source) input-schema (add-purpose-field input-schema))
        sensitive? (if (ifn? sensitive) true (boolean sensitive))
        approval-sensitive?* (if (some? approval-sensitive?)
                               (boolean approval-sensitive?)
                               sensitive?)
        required-permissions* (set required-permissions)
        operation* (derived-operation operation approval-sensitive?* sensitive? required-permissions*)
        routing-categories* (or (not-empty (routing-category-set routing-categories))
                                (derived-routing-categories category operation*))]
    {:name name
     :description description
     :version version
     :category category
     :input-schema (or wire-input-schema (json-input-schema input-schema*))
     :malli-schema input-schema*
     :required-permissions required-permissions*
     :act-permissions (set act-permissions)
     :timeout-ms timeout-ms
     :source source
     :source-details source-details
     :execution-mode execution-mode
     :operation operation*
     :routing-categories routing-categories*
     :parallel-safe? (boolean parallel-safe?)
     :approval-sensitive? approval-sensitive?*
     :activates-tools? (boolean activates-tools?)
     :action-key action-key
     :read-only-actions (action-set read-only-actions)
     :parallel-safe-actions (action-set parallel-safe-actions)
     :sensitive sensitive?
     :sensitive-predicate sensitive}))

(defn- schema-validator [description]
  (let [schema (:malli-schema description)
        valid? (m/validator schema)]
    (fn [input]
      (if (valid? input)
        input
        (throw (validation-error
                "input failed schema validation"
                {:input input
                 :errors (me/humanize (m/explain schema input))}))))))

(defn- sensitive-fn [description]
  (let [sensitive (:sensitive-predicate description)]
    (cond
      (ifn? sensitive) sensitive
      (true? sensitive) (constantly true)
      :else (constantly false))))

(defn create-tool
  [{:keys [description execute-fn validate-fn health-fn coerce-fn recovery-fn resume-fn policy-fn]}]
  (when-not (:malli-schema description)
    (throw (validation-error "tool description must include Malli input-schema"
                             {:tool-name (:name description)})))
  (when-not execute-fn
    (throw (validation-error "execute-fn is required" {:tool-name (:name description)})))
  (let [schema (:malli-schema description)
        coerce* (or coerce-fn #(coerce-schema-input schema %))
        base-validator (schema-validator description)
        validator (if validate-fn
                    (fn [input] (validate-fn (base-validator (coerce* input))))
                    (fn [input] (base-validator (coerce* input))))]
    (cond-> (->BasicTool description
                         execute-fn
                         validator
                         (or health-fn (fn [] {:healthy true}))
                         (sensitive-fn description))
      recovery-fn (assoc :recovery-fn recovery-fn)
      policy-fn (assoc :policy-fn policy-fn)
      resume-fn (assoc :resume-fn resume-fn))))

(defn recovery-policy [tool input]
  (when-let [policy-fn (:recovery-fn tool)]
    (let [{:keys [strategy contract window-seconds] :as policy} (policy-fn (effect-input (describe tool) input))]
      (when (and (string? contract) (<= 1 (count contract) 200)
                 (not ((:sensitive-fn tool) input))
                 (case strategy
                   :repeat-read (= :read (:operation (describe tool)))
                   :idempotent (and (integer? window-seconds) (pos? window-seconds))
                   :resume (some? (:resume-fn tool))
                   false))
        policy))))

(defn create-execution-context
  ([] (create-execution-context {}))
  ([context]
   (-> context
       (update :permissions #(set (or % #{})))
       (#(if (contains? % :allowed-tools)
           (update % :allowed-tools
                   (fn [tools]
                     (set (map (fn [tool]
                                 (if (string? tool) (keyword tool) tool))
                               tools))))
           %))
       (update :user #(or % "system"))
       (update :request-id #(or % (str (java.util.UUID/randomUUID)))))))

(defn create-registry
  ([] (create-registry {}))
  ([{:keys [tools before-execute after-execute event-sink approval-check]
     :or {tools {}}}]
   (->ToolRegistry tools before-execute after-execute event-sink approval-check)))

(defn- emit-event!
  [registry event]
  (when-let [sink (:event-sink registry)]
    (sink event)))

(defn- tool-end-payload
  [tool-description tool-name validated-input status details]
  (cond-> (merge {:tool-name (name tool-name)
                  :status (name status)}
                 details)
    (:source tool-description) (assoc :source (name (:source tool-description)))
    (some? validated-input) (assoc :input validated-input)))

(defn- emit-tool-end!
  [emit* context* tool-description tool-name validated-input start-ns status details]
  (emit* {:event-type :tool-execution-end
          :entity-type :tool
          :entity-id (name tool-name)
          :request-id (:request-id context*)
          :payload (tool-end-payload tool-description
                                     tool-name
                                     validated-input
                                     status
                                     (cond-> (assoc details :duration-ms (util/duration-ms start-ns))
                                       (:approval-reason context*)
                                       (assoc :approval-reason (:approval-reason context*))))}))

(defn- hook-context [tool-description input context]
  {:tool tool-description
   :input input
   :context context})

(defn- enforce-approval! [registry tool tool-description input context]
  (let [{:keys [decision reason error-type details]}
        (if-let [policy (:policy-fn tool)]
          (policy input)
          {:decision (if ((:sensitive-fn tool) input) :ask :allow)})
        tool-name (:name tool-description)
        policy (:authority registry)
        strict? (and policy (authority/protected? policy tool-description input
                                                  (call-operation tool-description input) context))
        cron? (or (:cron-run-id context) (= :cron (:permission-profile context)))
        argv (when (and strict? cron? (not (:delegated? context)) (= :builtin (:source tool-description))
                        (= :bash tool-name) (#{:allow :ask} decision))
               (authority/scheduled-argv policy (:scheduled-scope context) (:command input)))]
    (case (cond argv :scheduled
                (and strict? (= :allow decision)) :ask
                :else decision)
      :scheduled {:scheduled-argv argv :strict-effect? true}
      :allow nil
      :deny (throw (tool-error (or error-type :tool-blocked) (or reason "Tool action denied") details))
      :ask
      (cond
        cron?
        (throw (tool-error :cron-action-not-authorized
                           (str "Cron cannot execute " (name tool-name)
                                " without a rule authorizing this action before the run"
                                (when (and strict? (= :bash tool-name))
                                  ". Check cron-grants.edn for scheduled trigger, job revision, prompt and file hashes, exact arguments and prior use. This is not a Unix permission error."))
                           {:tool-name tool-name}))

        (and strict? (or (:delegated? context) (:private-worker? context)
                          (and (:telegram-chat-id context)
                               (or (not= (:owner policy) (:telegram-chat-id context))
                                   (:telegram-thread-id context)))))
        (throw (tool-error :tool-blocked "Only the owner can authorize this action"))

        (and (:yolo? context) (not strict?)) nil

        :else
        (let [review (if-let [check (:approval-check registry)]
                       (check (hook-context tool-description input (assoc context :strict-effect? strict?)))
                       {:reason "Sensitive tool requires approval policy"})]
          (if (:allow review)
            (assoc review :strict-effect? strict?)
            (throw (tool-error :approval-required
                               (or (:reason review) "This action requires human approval")
                               (assoc (select-keys review [:type :approval-id]) :tool-name tool-name))))))
      (throw (tool-error :tool-blocked "Invalid tool policy decision" {:tool-name tool-name})))))

(defn- execute-effect! [_registry _tool-name _validated-input _context* f]
  (f))

(defn register-tool
  [registry tool]
  (let [tool-name (:name (describe tool))]
    (assoc registry :tools (assoc (:tools registry) tool-name tool))))

(defn get-tool
  [registry tool-name]
  (or (get (:tools registry) tool-name)
      (when-let [snapshot (:external-tools registry)]
        (get-in @snapshot [:tools tool-name]))))

(defn- all-tools [registry]
  (let [snapshot (:external-tools registry)]
    (merge (when snapshot (:tools @snapshot)) (:tools registry))))

(defn list-tools
  [registry]
  (->> (all-tools registry)
       (sort-by key)
       (mapv (fn [[_ tool]] (describe tool)))))

(defn execute-tool
  ([registry tool-name input]
   (execute-tool registry tool-name input {}))
  ([registry tool-name input context]
   (let [tool (get-tool registry tool-name)]
     (when-not tool
       (throw (tool-error :tool-not-found
                          (str "Unknown tool: " tool-name)
                          {:tool-name tool-name})))
     (let [context* (create-execution-context context)
           ;; When the runtime batch layer already ran allow-list/permission/
           ;; validation and owns the tool-execution events, skip them here to
           ;; avoid the double, divergent enforcement. Approval and the registry
           ;; before/after-execute hooks remain authoritative in this function.
           preflighted? (boolean (:preflighted? context*))
           emit* (fn [event] (when-not preflighted? (emit-event! registry event)))
           tool-description (describe tool)
           required (:required-permissions tool-description)
           actual (:permissions context*)
           allowed-tools (:allowed-tools context*)]
       (when (and (:preflight-tool context*) (not (identical? tool (:preflight-tool context*))))
         (throw (tool-error :tool-catalog-changed
                            "Tool changed after validation. Discover it again before retrying."
                            {:tool-name tool-name})))
       (when (and (= :mcp (:source tool-description))
                  (or (and (:tool-bundle context*)
                           (not (bundles/mcp-permitted? tool-description (:tool-bundle context*))))
                      (and (:magi-evidence? context*)
                           (not (bundles/mcp-evidence? tool-description)))))
         (throw (tool-error :tool-blocked "MCP tool is outside the configured capability scope"
                            {:tool-name tool-name})))
       (when (and (not preflighted?)
                  (contains? context* :allowed-tools)
                  (not (or (contains? allowed-tools tool-name)
                           (contains? allowed-tools :*)
                           (contains? allowed-tools (keyword (name tool-name))))))
         (throw (tool-error :tool-blocked
                            "Tool not allowed in this capability bundle"
                            {:tool-name tool-name
                             :allowed-tools (vec allowed-tools)})))
       (when-not (or preflighted? (set/subset? required actual))
         (throw (permission-error required actual)))
       (let [validated-input (if preflighted? input ((:validate-fn tool) input))
             start-ns (System/nanoTime)]
         (when (and (seq (:act-permissions tool-description))
                    (= :act (call-operation tool-description validated-input))
                    (not (set/subset? (:act-permissions tool-description) actual)))
           (throw (permission-error (into required (:act-permissions tool-description)) actual)))
         (emit* {:event-type :tool-execution-start
                 :entity-type :tool
                 :entity-id (name tool-name)
                 :request-id (:request-id context*)
                 :payload {:tool-name (name tool-name)
                           :source (name (:source tool-description))
                           :user (:user context*)
                           :input validated-input}})
         (when-let [decision (when-let [before-execute (:before-execute registry)]
                               (before-execute (hook-context tool-description validated-input context*)))]
           (when (:block decision)
             (emit-tool-end! emit*
                             context*
                             tool-description
                             tool-name
                             validated-input
                             start-ns
                             :blocked
                             {:reason (:reason decision)})
             (throw (tool-error :tool-blocked
                                (or (:reason decision) "Tool execution blocked")
                                {:tool-name tool-name}))))
         (let [approval-decision (try
                                   (enforce-approval! registry tool tool-description validated-input context*)
                                   (catch Exception e
                                     (emit-tool-end! emit*
                                                     context*
                                                     tool-description
                                                     tool-name
                                                     validated-input
                                                     start-ns
                                                     :blocked
                                                     {:reason (.getMessage e)})
                                     (throw e)))
               approved-context (cond-> (dissoc context* :scheduled-argv)
                           (:scheduled-argv approval-decision)
                           (assoc :scheduled-argv (:scheduled-argv approval-decision))

                           (:approval-id approval-decision)
                           (assoc :approval-id (:approval-id approval-decision))

                           (:reason approval-decision)
                           (assoc :approval-reason (:reason approval-decision)))
               recorded (when-let [record! (:record-tool-intent! approved-context)]
                            (record! (if-let [policy (when-not (:strict-effect? approval-decision)
                                                     (recovery-policy tool validated-input))]
                                       (assoc tool-description :recovery-policy policy)
                                       tool-description)
                                     (effect-input tool-description validated-input)))
                 context** (merge (dissoc approved-context :effect-key :checkpoint-tool-effect! :effect-resume)
                                  (select-keys (when (map? recorded) recorded)
                                                        [:effect-key :checkpoint-tool-effect! :effect-resume]))
                 run-hook (fn [details]
                            (when-let [postprocess (:after-execute registry)]
                              (try
                                (postprocess (merge (hook-context tool-description validated-input context**)
                                                    details))
                                (catch Exception _ nil))))
                 result (try
                          (execute-effect! registry tool-name validated-input context**
                                           #(if (contains? context** :effect-resume)
                                              ((:resume-fn tool) (:effect-resume context**) context**)
                                              ((:execute-fn tool) (effect-input tool-description validated-input) context**)))
                          (catch Exception e
                            (run-hook {:error e :duration-ms (util/duration-ms start-ns) :is-error true})
                            (emit-tool-end! emit* context** tool-description tool-name validated-input start-ns
                                            :failed {:error (.getMessage e)})
                            (throw e)))
                 failure (outcome/returned-error tool-name result)
                 hook-result (run-hook {:result result
                                        :duration-ms (util/duration-ms start-ns)
                                        :is-error (boolean failure)
                                        :error (when failure (ex-info (:reason failure) failure))})
                 final-result (or (:result hook-result) result)
                 final-result (if (mcp-result/wrapped? result)
                                (if (map? final-result) (mcp-result/wrap final-result) result)
                                final-result)]
             (emit-tool-end! emit* context** tool-description tool-name validated-input start-ns
                             (if failure :failed :succeeded)
                             (cond-> {:result final-result} failure (merge failure)))
             final-result))))))

(defn registry-health
  [registry]
  (let [tools (all-tools registry)
        statuses (->> tools
                      (sort-by key)
                      (mapv (fn [[name tool]]
                              {:name name
                               :health (health-check tool)})))
        healthy? (every? #(true? (get-in % [:health :healthy] true)) statuses)]
    (cond-> {:healthy healthy?
             :count (count tools)
             :tools statuses}
      (:external-health registry) (assoc :mcp ((:external-health registry))))))
