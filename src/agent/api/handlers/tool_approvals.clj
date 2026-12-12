(ns agent.api.handlers.tool-approvals
  (:require
   [agent.api.handlers.tools :as api-tools]
   [agent.api.helpers :as h]
   [agent.api.responses :as responses]
   [agent.api.serializers :as ser]
   [agent.tools.approvals :as tool-approvals]
   [agent.tools.core :as tools]))

(defn list-approvals [system request]
  (responses/json-response 200
                           {:data (mapv ser/approval->response
                                        (tool-approvals/list-requests (:store system)
                                                                      {:status (-> request :parameters :query :status)
                                                                       :limit 100}))}))

(defn create [system request]
  (let [body (h/read-json-body request)
        tool-name (keyword (:tool body))
        tool (tools/get-tool (:tool-registry system) tool-name)
        description (some-> tool tools/describe)
        mcp? (= :mcp (:source description))
        required (when mcp?
                   (api-tools/require-mcp-approval! description
                                                    (api-tools/configured-tool-permissions system :api)))
        input (cond->> (:input body) mcp? ((:validate-fn tool)))
        approval (tool-approvals/request-with-magi!
                  (:store system)
                  {:magi-service (:magi-service system)
                   :event-sink (:event-sink system)}
                  (cond-> {:tool-name tool-name
                           :input input
                           :requested-by (or (:requested_by body) "api")
                           :reason (:reason body)
                           :expires-at (tool-approvals/default-expires-at system)}
                    description (assoc :requested-permissions
                                       (or required (into (tool-approvals/granted-permissions tool-name input)
                                                          (:required-permissions description)))))
                  description
                  {:user (or (:requested_by body) "api")})]
    (responses/json-response 201 {:data (ser/approval->response approval)})))

(defn check-direct-mcp-approval! [system approval-id]
  (when-let [approval (tool-approvals/get-request (:store system) approval-id)]
    (when-not (:wait approval)
      (let [description (some-> (tools/get-tool (:tool-registry system) (keyword (:tool-name approval)))
                                tools/describe)]
        (when (or (= :mcp (:source description))
                  (contains? (set (:requested-permissions approval)) :mcp-call))
          (api-tools/require-mcp-approval! description (api-tools/configured-tool-permissions system :api))
          (when-not (= (:input-hash approval) (tool-approvals/approval-input-hash description (:input approval)))
            (throw (tools/tool-error :approval-invalid "The MCP tool contract changed after this approval request"))))))))

(defn decide [system request approval-id status]
  (let [body (h/read-json-body request)
        actor (or (:actor body) "api")
        reason (:reason body)
        updated (case status
                  :approved (do (check-direct-mcp-approval! system approval-id)
                                (tool-approvals/approve! (:store system) approval-id actor reason))
                  :denied (tool-approvals/deny! (:store system) approval-id actor reason))]
    (tool-approvals/log-decision! (:event-sink system) updated status actor reason)
    (responses/json-response 200 {:data (ser/approval->response updated)})))
