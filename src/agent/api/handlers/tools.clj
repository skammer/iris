(ns agent.api.handlers.tools
  (:require
   [agent.api.errors :as errors]
   [agent.api.helpers :as h]
   [agent.api.responses :as responses]
   [agent.api.serializers :as ser]
   [agent.runtime.approval-wait :as approval-wait]
   [agent.runtime.effect-recovery :as recovery]
   [agent.tools.approvals :as tool-approvals]
   [agent.tools.core :as tools]
   [agent.tools.service :as tool-service]
   [clojure.set :as set]
   [clojure.string :as str]))

(defn split-command-plain [command]
  (let [trimmed (str/trim (or command ""))]
    (when (str/blank? trimmed)
      (throw (errors/api-error 400 "bad_request" "command must be a non-blank string")))
    (vec (remove str/blank? (str/split trimmed #"\s+")))))

(defn tool-input-from-map [tool-name body]
  (case tool-name
    (:fs_read :fs_list :fs_delete :fs_mkdir) {:path (:path body)}
    (:fs_write :fs_create) (cond-> {:path (:path body)}
                             (contains? body :content) (assoc :content (:content body)))
    :fs_replace (cond-> {:path (:path body)
                         :old-string (:old_string body)
                         :new-string (:new_string body)}
                  (contains? body :replace_all) (assoc :replace-all? true))
    :shell (cond-> {:argv (or (:argv body)
                              (split-command-plain (:command body)))}
             (not (str/blank? (:working_dir body))) (assoc :working-dir (:working_dir body)))
    (throw (errors/api-error 400 "bad_request" "Unsupported tool"))))

(defn configured-tool-permissions [system profile]
  (tool-service/tool-permissions system profile))

(defn- require-mcp-permissions! [description actual]
  (let [required (conj (set (:required-permissions description)) :mcp-call)]
    (when-not (set/subset? required actual)
      (throw (tools/permission-error required actual)))
    required))

(defn require-mcp-approval! [description actual]
  (let [required (require-mcp-permissions! description actual)]
    (when-not (and (= :mcp (:source description))
                   (= :act (:operation description))
                   (:mcp-contract description))
      (throw (tools/tool-error :approval-invalid "The current MCP tool does not require this approval")))
    required))

(defn execution-context [system profile tool-name input
                         {:keys [approval-id user request-id activity]}]
  (let [tool (tools/get-tool (:tool-registry system) tool-name)
        description (some-> tool tools/describe)
        mcp? (= :mcp (:source description))
        user* (or user (name profile))
        configured (configured-tool-permissions system profile)
        _ (when mcp?
            (if approval-id
              (require-mcp-approval! description configured)
              (require-mcp-permissions! description configured)))
        approval-context (cond-> {:user user*}
                           mcp? (assoc :mcp-contract (:mcp-contract description)))
        approval (when approval-id
                   (tool-approvals/resolve-valid-request
                    (:store system)
                    approval-id
                    tool-name
                    input
                    approval-context))
        granted (cond
                  (and approval mcp?) (set/intersection configured (:permissions approval))
                  approval (:permissions approval)
                  :else configured)]
    (cond-> {:permissions granted
             :approval-id approval-id
             :yolo? (true? (get-in system [:config :tools :yolo?]))
             :user user*
             :request-id request-id}
      mcp? (assoc :preflight-tool tool)

      (get-in approval [:approval :decision-reason])
      (assoc :approval-reason (get-in approval [:approval :decision-reason]))

      activity (assoc :activity activity))))

(defn list-tools [system _request]
  (responses/json-response 200
                           {:data (mapv ser/tool->response
                                        (tool-service/list-tools system))}))

(defn list-effects [system session-id request-id]
  (responses/json-response 200 {:data (recovery/list-effects system session-id request-id)}))

(defn recover-effect [system session-id request-id key]
  (responses/json-response 200 {:data (recovery/recover! system session-id request-id key
                                                         (configured-tool-permissions system :api))}))

(defn execute-tool [system request tool-name]
  (let [body (h/read-json-body request)
        input (:input body)
        approval-id (:approval_id body)
        tool-key (keyword tool-name)
        approval (when approval-id (tool-approvals/get-request (:store system) approval-id))]
    (if (:wait approval)
      (let [{:keys [result execution]} (approval-wait/resume! system approval-id {:tool-name tool-key :input input})]
        (responses/json-response 200 {:data result :execution execution}))
      (responses/json-response 200
                               {:data (tool-service/execute-tool
                                       system
                                       tool-key
                                       input
                                       (execution-context system :api tool-key input
                                                          {:approval-id approval-id
                                                           :user "api"
                                                           :activity (:activity body)}))}))))
