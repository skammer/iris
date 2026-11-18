(ns agent.api.handlers.workflows
  (:require
   [agent.api.errors :as errors]
   [agent.api.responses :as responses]
   [agent.persistence.sqlite.requests :as requests]
   [agent.persistence.sqlite.workflows :as workflows]
   [agent.runtime.workflow-recovery :as recovery]
   [agent.security :as security]))

(defn- require-request [store session-id request-id]
  (let [direct (requests/get-request store request-id)
        found (if (= session-id (:session-id direct))
                direct
                (requests/get-request store (str "web:" (security/sha256-hex
                                                         (security/canonical-json [session-id request-id])))))]
    (when-not (= session-id (:session-id found))
      (throw (errors/api-error 404 "request_not_found" "Chat request not found")))
    found))

(defn list-workflows [system session-id request-id]
  (let [store (:store system)
        parent (require-request store session-id request-id)]
    (responses/json-response 200
                             {:data (workflows/list-for-request store session-id (:request-id parent))})))

(defn resume-workflow [system session-id request-id id]
  (let [store (:store system)
        parent (require-request store session-id request-id)
        row (workflows/get-workflow store session-id (:request-id parent) id)]
    (when-not row
      (throw (errors/api-error 404 "workflow_not_found" "Workflow not found for this request")))
    (responses/json-response 200 {:data (recovery/resume! system parent row)})))
