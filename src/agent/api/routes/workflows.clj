(ns agent.api.routes.workflows)

(def routes
  [["/v1/sessions/:session-id/requests/:request-id/workflows"
    {:get {:handler/id :list-request-workflows}}]
   ["/v1/sessions/:session-id/requests/:request-id/workflows/:workflow-id/resume"
    {:post {:handler/id :resume-request-workflow}}]])
