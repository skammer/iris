(ns agent.runtime.approval-wait
  "Create review checkpoints and resume a single recorded effect under current policy."
  (:require
   [agent.chat.service :as chat-service]
   [agent.persistence.sqlite.approval-waits :as waits]
   [agent.persistence.sqlite.effects :as effects]
   [agent.runtime.cancel :as cancel]
   [agent.runtime.messages :as messages]
   [agent.security :as security]
   [agent.telegram.access :as access]
   [agent.telegram.topics :as topics]
   [agent.tools.approvals :as approvals]
   [agent.tools.common.tool-results :as tool-results]
   [agent.tools.core :as tools]
   [agent.tools.outcome :as outcome]
   [clojure.set :as set]))

(defn- effect-hash [description input]
  (approvals/approval-input-hash description (tools/effect-input description input)))

(defn- verify-contract! [description expected approval-id]
  (when (or (not= expected (:mcp-contract description))
            (and (= :mcp (:source description)) (nil? expected)))
    (throw (tools/tool-error :approval-invalid "The approved MCP tool contract has changed"
                             {:approval-id approval-id}))))

(defn- profile-config [system profile]
  (get-in system [:config :tools :profiles profile]))

(defn- profile-permissions [system profile]
  (set (map keyword (or (:permissions (profile-config system profile))
                        (get-in system [:config :tools :permissions profile])))))

(defn park!
  "Keep the approved input and the original execution authority together."
  [system {:keys [tool-name input raw-input scope approval-id reason session-id request-id step tool-call-id
                  mcp-contract]}]
  (let [profile (or (:permission-profile scope) :chat)
        user (or (:user scope) session-id)
        tool-name (keyword tool-name)
        description (some-> (tools/get-tool (:tool-registry system) tool-name) tools/describe)
        expected-contract (or mcp-contract (:mcp-contract description))
        _ (verify-contract! description expected-contract approval-id)
        scope* (cond-> (assoc (select-keys scope [:allowed-tools :allowed-actions :workspace-root :working-dir :delegated?
                                                 :tool-scopes :scopes :request-attempt-id :telegram-chat-id
                                                 :telegram-message-id :telegram-reply-message-id :telegram-thread-id
                                                 :telegram-topic-scoped? :telegram-handoff-route :telegram-previous-session-id :tool-bundle])
                              :permission-profile profile :user user
                              :permissions (set (or (:permissions scope) (profile-permissions system profile)))
                              :policy-revision (security/sha256-hex
                                                (security/canonical-json
                                                 (select-keys (get-in system [:config :tools]) [:permissions :profiles :policy]))))
                 (:telegram-handoff-route scope)
                 (assoc :telegram-session-key (topics/session-key (get-in scope [:telegram-handoff-route :bot-id])
                                                                  (:telegram-chat-id scope) (:telegram-thread-id scope)))
                 expected-contract (assoc :mcp-contract expected-contract))
        expected-input-hash (approvals/approval-input-hash description input)
        effect (effect-hash description input)
        required (into (approvals/granted-permissions tool-name input)
                       (:required-permissions description))
        {:keys [approval created?]}
        (waits/park! (:store system)
                     {:session-id session-id :request-id request-id :step step :tool-call-id tool-call-id
                      :effect-hash effect :raw-input (or raw-input input)
                      :scope scope* :approval-id approval-id}
                     {:tool-name tool-name :input input :input-hash expected-input-hash
                      :requested-permissions required
                      :requested-by user :reason reason :expires-at (approvals/default-expires-at system)}
                     (fn [approval duplicate?]
                       (when-not (and (= (name tool-name) (:tool-name approval))
                                      (= user (:requested-by approval))
                                      (if duplicate?
                                        (= effect (effect-hash description (:input approval)))
                                        (= expected-input-hash (:input-hash approval))))
                         (throw (tools/tool-error :approval-invalid "Approval does not match the parked call"
                                                  {:approval-id approval-id})))))
        reviewed (if created?
                   (do
                     (approvals/log-requested! (:event-sink system) approval)
                     (approvals/review-with-magi! system approval description input scope))
                   (merge approval
                          (select-keys (approvals/get-request (:store system) (:id approval)) [:magi-review])))]
    (assoc reviewed :request-id request-id :tool-call-id tool-call-id)))

(defn checkpoint! [store session-id request-id]
  (waits/checkpoint! store session-id request-id))

(defn public-state [store approval-id]
  (some-> (waits/get-wait store approval-id)
          (select-keys [:session-id :request-id :step :tool-call-id :phase :output-ref
                        :error-type :claimed-at :settled-at])))

(defn assert-telegram-scope!
  ([store approval-id chat-id] (assert-telegram-scope! store approval-id chat-id nil))
  ([store approval-id chat-id thread-id]
   (when-let [{:keys [scope]} (waits/get-wait store approval-id)]
     (when-not (and (= (str chat-id) (some-> scope :telegram-chat-id str))
                    (= thread-id (:telegram-thread-id scope)))
       (throw (tools/tool-error :approval-forbidden "Approval belongs to another channel scope"
                                {:approval-id approval-id}))))))

(defn- ensure-action! [description input restrictions]
  (when-let [allowed (get restrictions (:name description))]
    (let [action-key (:action-key description)
          action (or (get input action-key) (when (= :http (:name description)) :get))
          allowed (set (map keyword allowed))]
      (when-not (contains? allowed (some-> action keyword))
        (throw (tools/tool-error :tool-blocked "Tool action is outside the approved session scope"
                                 {:tool-name (:name description) :action action}))))))

(defn- effective-context [system wait description input]
  (let [{:keys [scope session-id request-id step tool-call-id approval-id]} wait
        profile (keyword (:permission-profile scope))
        profile-cfg (profile-config system profile)
        captured-permissions (set (map keyword (:permissions scope)))
        permissions (set/intersection captured-permissions (profile-permissions system profile))
        tool-name (:name description)
        allowed-tool-sets (keep :allowed-tools [scope profile-cfg])
        allowed-tools? (every? (fn [allow]
                                 (let [allow (set (map keyword allow))]
                                   (or (contains? allow :*) (contains? allow tool-name))))
                               allowed-tool-sets)
        required (set/union (set (:required-permissions description))
                            (approvals/granted-permissions tool-name input))]
    (when-not allowed-tools?
      (throw (tools/tool-error :tool-blocked "Tool is outside the approved session scope"
                               {:tool-name tool-name :session-id session-id})))
    (when-not (set/subset? required permissions)
      (throw (tools/permission-error required permissions)))
    (doseq [restrictions (keep :allowed-actions [scope profile-cfg])]
      (ensure-action! description input restrictions))
    (approvals/parked-resumption-context
     (merge (select-keys scope [:workspace-root :working-dir :delegated? :tool-scopes :scopes :telegram-chat-id
                                :telegram-message-id :telegram-reply-message-id :telegram-thread-id :telegram-topic-scoped?
                                :telegram-handoff-route :telegram-previous-session-id
                                :request-attempt-id :user :tool-bundle :mcp-contract])
            {:session-id session-id :request-id request-id :tool-step step :tool-call-id tool-call-id
             :approval-id approval-id :permissions permissions :yolo? false}))))

(defn- error-phase [description {:keys [error-type error-data]}]
  (if (and (= :act (:operation description))
           (or (= :unknown (:effect-outcome error-data))
               (contains? #{nil :timeout :chat-cancelled :mcp-http-error :transport :effect-already-recorded} error-type)))
    :unknown
    :failed))

(defn- verify-submission! [wait approval tool description submitted]
  (when (and (:tool-name submitted) (not= (keyword (:tool-name submitted)) (:name description)))
    (throw (tools/tool-error :approval-invalid "Approval does not match the requested tool"
                             {:approval-id (:id approval)})))
  (when (contains? submitted :input)
    (let [input (:input submitted)
          normalized (if (= (effect-hash description input) (:effect-hash wait))
                       input
                       ((:validate-fn tool) input))]
      (when-not (= (effect-hash description normalized) (:effect-hash wait))
        (throw (tools/tool-error :approval-invalid "Approval does not match the requested input"
                                 {:approval-id (:id approval)}))))))

(defn- settle-receipt!
  [system description {:keys [session-id approval-id tool-name] :as context} token intent? receipt]
  (let [store (:store system)
        data-dir (get-in system [:config :iris :data-dir])
        settlement
        (try
          (let [receipt (if data-dir
                          (tool-results/preserve! data-dir session-id (tool-results/storage-policy system) context receipt)
                          receipt)
                {:keys [status output-ref error-type result]} receipt]
            (when intent? (effects/settle! store context description receipt))
            {:phase (if (= :ok status) :succeeded (error-phase description receipt))
             :result (cond-> {:status status :content (messages/tool-output-content (assoc receipt :tool-name tool-name))}
                       (cancel/cancelled? context) (assoc :cancelled true)
                       (and (= :ok status) (= :cronjob tool-name) (= :telegram (:completion result)))
                       (assoc :telegram-completion true)
                       output-ref (assoc :output-ref output-ref)
                       (some? (:exit result)) (assoc :exit (:exit result)))
             :output-ref output-ref :error-type error-type})
          (catch Exception e
            (waits/settle! store approval-id token {:phase :unknown :error-type :settlement-failed})
            (throw (ex-info "Approval effect outcome could not be committed"
                            {:type :chat-persistence-failed :approval-id approval-id} e))))]
    (waits/settle! store approval-id token settlement)))

(defn resume!
  "Execute only the recorded call. The registry revalidates before the durable claim."
  ([system approval-id] (resume! system approval-id {}))
  ([system approval-id submitted]
   (let [store (:store system)
         wait (waits/get-wait store approval-id)
         approval (approvals/get-request store approval-id)
         tool-name (some-> (:tool-name approval) keyword)
         registry (:tool-registry system)
         tool (tools/get-tool registry tool-name)
         data-dir (get-in system [:config :iris :data-dir])
         storage-policy (tool-results/storage-policy system)]
     (when-not wait
       (throw (tools/tool-error :approval-not-found "Approval checkpoint not found" {:approval-id approval-id})))
     (when-let [route (get-in wait [:scope :telegram-handoff-route])]
       (let [config (or (:telegram-config submitted) (get-in system [:config :channel-adapters :telegram]))]
         (when-not (and (not (false? (:enabled config))) (access/authorized-route? config route))
           (throw (tools/tool-error :approval-forbidden "Telegram route is no longer authorized")))))
     (when-not (= :waiting (:phase wait))
       (throw (tools/tool-error :claim-conflict "Approval effect already has an execution record"
                                {:approval-id approval-id :phase (:phase wait) :output-ref (:output-ref wait)})))
     (approvals/validate-approved-request! approval approval-id tool-name (:input approval) (:scope wait))
     (when-not tool
       (throw (tools/tool-error :tool-not-found "The approved tool is unavailable" {:tool-name tool-name})))
     (let [description (tools/describe tool)
           _ (verify-contract! description (get-in wait [:scope :mcp-contract]) approval-id)
           _ (verify-submission! wait approval tool description submitted)
           raw-input (:raw-input wait)
           normalized ((:validate-fn tool) raw-input)
           context (assoc (effective-context system wait description normalized)
                          :cancellation-token (or (:cancellation-token submitted) (atom false)))
           _ (approvals/validate-approved-request! approval approval-id tool-name normalized context)
           token (volatile! nil)
           intent? (volatile! false)
           claim! (fn [description input]
                    (cancel/throw-if-cancelled! context)
                    (vreset! token (waits/claim! store approval-id (effect-hash description input)
                                                 #(approvals/validate-approved-request!
                                                   % approval-id tool-name normalized context)))
                    (when-let [started! (:on-claimed! submitted)] (started!))
                    (cancel/throw-if-cancelled! context)
                    (effects/start! store context description input)
                    (vreset! intent? true))
           artifact-context (assoc context :tool-name tool-name)
           context* (cond-> (assoc context :record-tool-intent! claim! :preflight-tool tool)
                      data-dir (assoc :save-tool-output! #(tool-results/save! data-dir (:session-id wait)
                                                                            storage-policy artifact-context %)))
           execute! (fn []
                      (try
                        {:receipt (outcome/result-fields
                                   tool-name (tools/execute-tool registry tool-name raw-input context*))}
                        (catch Exception e
                          {:error e
                           :receipt (cond-> {:status :error :error-type (:type (ex-data e))
                                             :error-data (select-keys (ex-data e) [:status :effect-outcome])}
                                      (:result (ex-data e)) (assoc :result (:result (ex-data e))))})))]
       (chat-service/with-approved-tool!
        system (:session-id wait) approval-id (:cancellation-token context)
        (fn []
          (let [{:keys [error receipt]} (execute!)]
            (when @token
              (settle-receipt! system description artifact-context @token @intent? receipt))
            (if error
              (throw error)
              {:tool-name tool-name :input (:input approval) :approval approval
               :result (:result receipt) :execution (public-state store approval-id)}))))))))
