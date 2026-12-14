(ns agent.tools.approvals
  "Persisted approval flow for sensitive tool executions."
  (:require
   [agent.magi.core :as magi]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.tools :as approval-store]
   [agent.security :as security]
   [agent.tools.core :as tools]
   [clojure.set :as set]
   [clojure.string :as str])
  (:import
   (java.time Instant)))

(defn granted-permissions
  [tool-name _input]
  (case tool-name
    :bash #{:shell-exec}
    :homeassistant #{:homeassistant}
    :cronjob (if (contains? #{:list :get :history :preview}
                            (some-> (:action _input) keyword))
               #{:cron-read}
               #{:cron-read :cron-manage})
    (:edit :write) #{:filesystem-write}
    (:read :grep :find :ls) #{:filesystem-read}
    #{}))

(defn input-hash [input]
  (security/sha256-hex (security/canonical-json input)))

(defn approval-input-hash
  "Bind an MCP approval to the current tool contract and the exact JSON arguments."
  [description input]
  (if-let [contract (:mcp-contract description)]
    (security/sha256-hex (security/canonical-wire-json ["mcp-approval" contract input]))
    (input-hash input)))

(defn- matches-input? [approval input context]
  (= (approval-input-hash context input)
     (or (:input-hash approval)
         (when-not (:mcp-contract context) (input-hash (:input approval))))))

(defn default-expires-at
  "ISO instant when a newly minted approval expires, per
   [:tools :approvals :ttl-seconds] (default 900)."
  [system]
  (str (.plusSeconds (Instant/now)
                     (long (get-in system [:config :tools :approvals :ttl-seconds] 900)))))

(defn expires-at
  [ttl-seconds]
  (str (.plusSeconds (Instant/now) (long (or ttl-seconds 900)))))

(defn- expired? [expires-at]
  (when (seq expires-at)
    (.isAfter (Instant/now) (Instant/parse expires-at))))

(defn create-request!
  [store {:keys [tool-name input requested-permissions requested-by reason expires-at] :as request}]
  (sqlite/create-tool-approval! store
                                {:tool-name tool-name
                                 :input input
                                 :input-hash (approval-input-hash request input)
                                 :requested-permissions (or requested-permissions
                                                            (granted-permissions tool-name input))
                                 :requested-by requested-by
                                 :reason reason
                                 :expires-at expires-at}))

(defn- emit! [event-sink event]
  (when event-sink
    (event-sink event)))

(defn log-requested!
  [event-sink approval]
  (emit! event-sink
         {:event-type :tool.approval.requested
          :entity-type :tool_approval
          :entity-id (:id approval)
          :payload {:tool-name (:tool-name approval)
                    :requested-by (:requested-by approval)
                    :requested-permissions (mapv name (:requested-permissions approval))
                    :expires-at (:expires-at approval)}}))

(defn log-decision!
  [event-sink approval status actor reason]
  (emit! event-sink
         {:event-type (keyword (str "tool.approval." (name status)))
          :entity-type :tool_approval
          :entity-id (:id approval)
          :payload {:tool-name (:tool-name approval)
                    :actor actor
                    :decision status
                    :reason reason}}))

(defn- log-magi-evaluated!
  [event-sink approval result duration-ms]
  (emit! event-sink
         {:event-type :tool.approval.magi_evaluated
          :entity-type :tool_approval
          :entity-id (:id approval)
          :payload {:tool-name (:tool-name approval)
                    :input (:input approval)
                    :decision (:decision result)
                    :reason (:reason result)
                    :judge {:decision (:decision result)
                            :reason (:reason result)}
                    :filter (:filter result)
                    :agents (:agents result)
                    :providers (:providers result)
                    :duration-ms duration-ms}}))

(defn list-requests
  ([store] (list-requests store {}))
  ([store opts]
   (sqlite/list-tool-approvals store opts)))

(defn request-expired?
  [approval]
  (boolean (expired? (:expires-at approval))))

(defn effective-status
  "Audit/display status. Expiry applies only while no decision exists."
  [approval]
  (if (and (= "pending" (:status approval))
           (request-expired? approval))
    "expired"
    (:status approval)))

(defn review-required?
  [approval]
  (= "pending" (effective-status approval)))

(defn runnable?
  [approval]
  (and (= "approved" (:status approval))
       (not (request-expired? approval))
       (or (nil? (:wait approval)) (= :waiting (get-in approval [:wait :phase])))))

(defn list-review-requests
  ([store] (list-review-requests store {}))
  ([store {:keys [limit] :or {limit 100}}]
   (->> (list-requests store {:status "pending" :limit 1000})
        (filter review-required?)
        (take limit)
        vec)))

(defn list-review-records
  "Pending review requests first, then recent history, bounded by limit."
  ([store] (list-review-records store {}))
  ([store {:keys [limit] :or {limit 50}}]
   (let [pending (list-review-requests store {:limit limit})
         pending-ids (set (map :id pending))]
     (->> (list-requests store {:limit limit})
          (remove #(contains? pending-ids (:id %)))
          (concat pending)
          (take limit)
          vec))))

(defn get-request
  [store approval-id]
  (when-let [approval (sqlite/get-tool-approval store approval-id)]
    (if (review-required? approval)
      (if-let [review (-> (sqlite/list-events store {:event-type :tool.approval.magi_evaluated
                                                    :entity-id approval-id :limit 1})
                          first :payload)]
        (assoc approval :magi-review (select-keys review [:decision :reason]))
        approval)
      approval)))

(defn- clean-reason [reason]
  (some-> reason str str/trim not-empty))

(defn approve!
  [store approval-id actor reason]
  (when-let [approval (get-request store approval-id)]
    (when (request-expired? approval)
      (throw (tools/tool-error :approval-expired
                               "Approval request is expired"
                               {:approval-id approval-id
                                :expires-at (:expires-at approval)}))))
  (sqlite/decide-tool-approval! store approval-id :approved actor (clean-reason reason)))

(defn deny!
  [store approval-id actor reason]
  (sqlite/decide-tool-approval! store approval-id :denied actor (clean-reason reason)))

(defn review-with-magi!
  [{:keys [magi-service event-sink]} approval tool-description input context]
  (if-not (and magi-service
               (magi/approval-applicable? magi-service tool-description))
    approval
    (let [start (System/nanoTime)
          result (try
                   (magi/decide magi-service
                                (magi/approval-question approval tool-description input context))
                   (catch InterruptedException e (throw e))
                   (catch Exception _ {:decision :error :reason "MAGI review unavailable"}))
          duration-ms (long (/ (- (System/nanoTime) start) 1000000))]
      (log-magi-evaluated! event-sink approval result duration-ms)
      (assoc approval :magi-review (select-keys result [:decision :reason])))))

(defn request-with-magi!
  [store opts request tool-description context]
  (let [request* (cond-> request
                   (:mcp-contract tool-description)
                   (assoc :mcp-contract (:mcp-contract tool-description))
                   (and (= :mcp (:source tool-description))
                        (nil? (:requested-permissions request)))
                   (assoc :requested-permissions (:required-permissions tool-description)))
        approval (create-request! store request*)]
    (log-requested! (:event-sink opts) approval)
    (review-with-magi! opts approval tool-description (:input request) context)))

(defn valid-approval?
  ([approval tool-name input]
   (valid-approval? approval tool-name input {}))
  ([approval tool-name input context]
   (and approval
        (= "approved" (:status approval))
        (= (name tool-name) (:tool-name approval))
        (matches-input? approval input context)
        (not (expired? (:expires-at approval)))
        (let [requested-by (:requested-by approval)
              user (:user context)]
          (or (str/blank? requested-by)
              (str/blank? user)
              (= requested-by user))))))

(defn- approval-permissions [approval]
  (set (or (seq (:requested-permissions approval))
           (granted-permissions (keyword (:tool-name approval)) (:input approval)))))

(defn- approval-invalid
  [message details]
  (tools/tool-error :approval-invalid message details))

(def ^:private parked-resumption (Object.))

(defn parked-resumption-context [context]
  (assoc context ::resumption parked-resumption))

(defn- assert-direct-execution! [approval]
  (when (:wait approval)
    (throw (approval-invalid "Parked approvals must run through their recorded session checkpoint"
                             {:approval-id (:id approval)}))))

(defn validate-approved-request!
  [approval approval-id tool-name input context]
  (when-not approval
    (throw (tools/tool-error :approval-not-found
                             "Approval request not found"
                             {:approval-id approval-id})))
  (when-not (= "approved" (:status approval))
    (throw (tools/tool-error :approval-not-approved
                             "Approval request is not approved"
                             (cond-> {:approval-id approval-id
                                      :status (:status approval)}
                               (:decision-reason approval)
                               (assoc :reason (:decision-reason approval))))))
  (when (expired? (:expires-at approval))
    (throw (tools/tool-error :approval-expired
                             "Approval request is expired"
                             {:approval-id approval-id
                              :expires-at (:expires-at approval)})))
  (when-not (= (name tool-name) (:tool-name approval))
    (throw (approval-invalid
            "Approval request does not match tool"
            {:approval-id approval-id
             :expected-tool (:tool-name approval)
             :actual-tool (name tool-name)})))
  (when-not (matches-input? approval input context)
    (throw (approval-invalid
            "Approval request does not match input"
            {:approval-id approval-id})))
  (let [requested-by (:requested-by approval)
        user (:user context)]
    (when-not (or (str/blank? requested-by)
                  (str/blank? user)
                  (= requested-by user))
      (throw (tools/tool-error :approval-forbidden
                               "Approval request belongs to another requester"
                               {:approval-id approval-id
                                :requested-by requested-by
                                :user user}))))
  approval)

(defn resolve-approved-request
  [store approval-id]
  (let [approval (get-request store approval-id)]
    (when-not approval
      (throw (tools/tool-error :approval-not-found
                               "Approval request not found"
                               {:approval-id approval-id})))
    (when-not (= "approved" (:status approval))
      (throw (tools/tool-error :approval-not-approved
                               "Approval request is not approved"
                               (cond-> {:approval-id approval-id
                                        :status (:status approval)}
                                 (:decision-reason approval)
                                 (assoc :reason (:decision-reason approval))))))
    (when (expired? (:expires-at approval))
      (throw (tools/tool-error :approval-expired
                               "Approval request is expired"
                               {:approval-id approval-id
                                :expires-at (:expires-at approval)})))
    (assert-direct-execution! approval)
    {:tool-name (keyword (:tool-name approval))
     :input (:input approval)
     :permissions (approval-permissions approval)
     :approval approval}))

(defn resolve-valid-request
  [store approval-id tool-name input context]
  (let [approval (validate-approved-request!
                  (get-request store approval-id)
                  approval-id
                  tool-name
                  input
                  context)]
    (assert-direct-execution! approval)
    {:tool-name (keyword (:tool-name approval))
     :input (:input approval)
     :permissions (approval-permissions approval)
     :approval approval}))

(defn- default-approval-reason [tool-name input]
  (or (some-> (or (:purpose input) (get input "purpose") (:reason input) (get input "reason"))
              str
              str/trim
              not-empty)
      (str "Agent requested " (name tool-name))))

(defn- denied-block [reason]
  {:block true
   :type :tool-blocked
   :reason reason})

(defn create-policy-hook
  [store-or-opts]
  (let [{:keys [store magi-service event-sink approval-ttl-seconds]}
        (if (map? store-or-opts)
          store-or-opts
          {:store store-or-opts})]
    (fn [{:keys [tool input context]}]
      (let [tool-name (:name tool)
            approval-id (:approval-id context)]
        (cond
          (nil? store)
          {:block true :reason "This action requires human approval, but approval storage is unavailable"}

          approval-id
          (let [approval (sqlite/get-tool-approval store approval-id)]
            (cond
              (not (valid-approval? approval tool-name input (assoc context :mcp-contract (:mcp-contract tool))))
              (denied-block (or (:decision-reason approval) "Approval is invalid for this call"))

              (and (:wait approval)
                   (not (identical? parked-resumption (::resumption context))))
              (denied-block "Parked approval requires its original session checkpoint")

              (and (:strict-effect? context) (not (:wait approval))
                   (or (:session-id context) (:telegram-chat-id context)
                       (not= (:user context) (:requested-by approval))
                       (not= (security/canonical-wire-json input)
                             (security/canonical-wire-json (:input approval)))
                       (not (approval-store/consume-direct! store approval-id))))
              (denied-block "Approval already used or outside its original scope")

              :else {:allow true :approval-id approval-id :reason (:decision-reason approval)}))

          (:session-id context)
          {:block true :reason "This action requires human approval"}

          :else
          (let [approval (request-with-magi!
                          store
                          {:magi-service magi-service :event-sink event-sink}
                          {:tool-name tool-name
                           :input input
                           :requested-permissions (set/union (set (:required-permissions tool))
                                                            (granted-permissions tool-name input))
                           :requested-by (:user context)
                           :reason (default-approval-reason tool-name input)
                           :expires-at (expires-at approval-ttl-seconds)}
                          tool context)]
            {:block true :approval-id (:id approval) :reason "This action requires human approval"}))))))
