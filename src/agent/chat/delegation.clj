(ns agent.chat.delegation
  "Foreground delegation with a separate, workspace-bound transcript."
  (:require
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.requests :as requests]
   [agent.runtime.cancel :as cancel]
   [agent.security :as security]
   [agent.tools.bundles :as bundles]
   [agent.tools.core :as tools]
   [clojure.set :as set]
   [clojure.string :as str]))

(defn- run-owned-child! [system run-child! opts]
  (let [owner (get-in system [:chat-service :request-owner])
        store (:store system)
        {:keys [session-id request-id]} opts]
    (if (and owner (requests/durable-store? store))
      (let [_ (requests/admit! store owner session-id request-id (requests/input-hash opts))
            attempt (requests/activate! store owner session-id request-id)
            outcome (try {:result (run-child! (assoc-in opts [:context :request-attempt-id] attempt))}
                         (catch Exception e {:error e}))]
        (requests/settle! store owner request-id outcome)
        (if-let [error (:error outcome)]
          (throw error)
          (:result outcome)))
      (run-child! opts))))

(defn create-tool [system run-child! {:keys [parent-bundle permitted-tools max-steps]}]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :subagent
     "Delegate a self-contained workspace task and wait for its report. Use read-only for evidence or review, coding for an authorized implementation."
     :category :system
     :input-schema [:map {:closed true}
                    [:task [:string {:min 1 :max 16000}]]
                    [:bundle {:optional true} [:enum "read-only" "coding"]]]
     :operation :act
     :approval-sensitive? false
     :required-permissions #{:agent-delegate}
     :source :builtin)
    :execute-fn
    (fn [{:keys [task bundle] :or {bundle "read-only"}}
         {:keys [session-id request-id tool-call-id tool-step permissions workspace-root cancellation-token]}]
      (cancel/throw-if-cancelled! cancellation-token)
      (when-not (and session-id workspace-root (not (str/blank? task)))
        (throw (tools/validation-error "Delegation requires a session, workspace and nonblank task" {})))
      (when (and (= "coding" bundle) (not= :coding (keyword parent-bundle)))
        (throw (tools/tool-error :tool-blocked "Coding delegation requires a Coding parent" {})))
      (let [requested (bundles/tool-names bundle)
            child-tools (if permitted-tools (set/intersection requested permitted-tools) requested)
            child-permissions (set/intersection (set permissions)
                                                (if (= "coding" bundle)
                                                  #{:filesystem-read :filesystem-write :shell-exec}
                                                  #{:filesystem-read}))]
        (when (or (empty? child-tools) (empty? child-permissions))
          (throw (tools/tool-error :tool-blocked "No delegated workspace capability" {})))
        (let [child-request-id (str "subagent/" (security/sha256-hex
                                                   (pr-str [session-id request-id tool-step tool-call-id])))
              child (sqlite/create-session! (:store system) "Subagent"
                                            {:metadata {:session-role :subagent
                                                        :parent-session-id session-id
                                                        :parent-request-id request-id
                                                        :child-request-id child-request-id
                                                        :bundle bundle}})
              response (run-owned-child! system run-child! {:session-id (:id child)
                                    :request-id child-request-id
                                    :messages [{:role "user" :content task}]
                                    :tool-bundle (keyword bundle)
                                    :chat-profile {:subagents? false}
                                    :allowed-tools (conj child-tools :tool_result_read)
                                    :context {:workspace-root workspace-root :delegated? true
                                              :permissions child-permissions}
                                    :cancellation-token cancellation-token
                                    :skip-memory? true
                                    :skip-title? true
                                    :max-steps (min 64 (max 1 (long (or max-steps 12))))})]
          {:child-session-id (:id child)
           :stop-reason (:stop-reason response)
           :usage (:usage response)
           :result-text (str "Subagent session " (:id child) "\n" (:content response))})))}))
