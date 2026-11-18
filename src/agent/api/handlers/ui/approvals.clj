(ns agent.api.handlers.ui.approvals
  "Tool approval review and execution handlers."
  (:require
   [agent.api.errors :as errors]
   [agent.api.handlers.tool-approvals :as approval-api]
   [agent.api.handlers.tools :as api-tools]
   [agent.api.handlers.ui.params :as params]
   [agent.api.helpers :as h]
   [agent.api.responses :as responses]
   [agent.runtime.approval-wait :as approval-wait]
   [agent.tools.approvals :as tool-approvals]
   [agent.tools.core :as tools]
   [agent.ui :as ui]))

(defn list-tool-approvals [system request]
  (let [limit (params/request-ui-limit request)]
    (responses/html-response 200
                             (ui/tool-approvals-fragment
                              (tool-approvals/list-review-records (:store system) {:limit limit})
                              {:limit limit}))))

(defn tool-approvals-status [system request]
  (let [limit (params/request-ui-limit request)]
    (responses/html-response
     200
     (ui/tool-approvals-status-fragment
      (tool-approvals/list-review-records (:store system) {:limit 100})
      limit))))

(defn tool-approval-detail [system _request approval-id]
  (responses/html-response 200
                           (ui/tool-approval-detail-fragment
                            (tool-approvals/get-request (:store system) approval-id))))

(defn tool-approval-decision [system request approval-id status]
  (let [body (h/read-form-body request)
        actor (or (:actor body) "operator")
        reason (:reason body)
        updated (case status
                  :approved (do (approval-api/check-direct-mcp-approval! system approval-id)
                                (tool-approvals/approve! (:store system) approval-id actor reason))
                  :denied (tool-approvals/deny! (:store system) approval-id actor reason))]
    (tool-approvals/log-decision! (:event-sink system) updated status actor reason)
    (responses/html-response 200
                             (ui/tool-approvals-fragment
                              (tool-approvals/list-review-records (:store system) {:limit 20})))))

(defn- direct-approval-context [system approval tool-name input permissions]
  (let [context {:permissions permissions
                 :approval-id (:id approval)
                 :approval-reason (:decision-reason approval)
                 :user (or (not-empty (:requested-by approval)) "ui")
                 :activity (:activity input)}
        source (some-> (tools/get-tool (:tool-registry system) tool-name) tools/describe :source)]
    (if (or (= :mcp source) (contains? permissions :mcp-call))
      (merge context (select-keys (api-tools/execution-context system :api tool-name input context)
                                  [:permissions :preflight-tool]))
      context)))

(defn tool-approval-run [system _request approval-id]
  (let [approval (tool-approvals/get-request (:store system) approval-id)
        tool-name (some-> (:tool-name approval) keyword)]
    (try
      (let [result (if (:wait approval)
                     (select-keys (approval-wait/resume! system approval-id) [:result :execution])
                     (let [{:keys [input permissions]} (tool-approvals/resolve-approved-request (:store system) approval-id)]
                       {:result (tools/execute-tool (:tool-registry system)
                                                    tool-name
                                                    input
                                                    (direct-approval-context system approval tool-name
                                                                             input permissions))}))]
        (responses/html-response
         200
         (str (ui/tool-approvals-fragment
               (tool-approvals/list-review-records (:store system) {:limit 20}))
              (ui/tool-results-fragment tool-name 200 result))))
      (catch Exception e
        (let [api-e (errors/domain-error->api-error e)]
          (responses/html-response
           (:status (ex-data api-e))
           (ui/tool-results-fragment
            (or tool-name :approval)
            (:status (ex-data api-e))
            {:error (:error (ex-data api-e))
             :message (.getMessage api-e)
             :details (:details (ex-data api-e))})))))))
