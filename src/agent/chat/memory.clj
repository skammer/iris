(ns agent.chat.memory
  "Chat memory integration. Builds bounded recall context before a turn."
  (:require
   [agent.chat.util :as util]
   [agent.memory.recall :as recall]
   [agent.prompts :as prompts]
   [agent.runtime.cancel :as cancel]
   [cheshire.core :as json]
   [clojure.string :as str]))

(def memory-result-limit 5)
(def memory-max-chars 6000)

(def empty-recall
  {:query nil
   :results []
   :surface-counts {:messages 0
                    :events 0
                    :vault-chunks 0}})

(defn- compact-memory-json
  "Keep a ranked prefix within the serialized character budget. The user's
   original query is already in history, so omit its copy if it crowds out recall."
  [{:keys [results] :as value}]
  (loop [candidate (assoc (if (> (count (:query value)) memory-max-chars)
                            (assoc (dissoc value :query) :truncated true)
                            value)
                          :results (vec (take memory-result-limit results)))]
    (let [text (json/generate-string candidate)]
      (cond
        (<= (count text) memory-max-chars) text
        (> (count (:results candidate)) 1) (recur (update candidate :results pop))
        (:query candidate) (recur (assoc (dissoc candidate :query) :truncated true))
        :else (json/generate-string {:truncated true :results []})))))

(defn recall-memory [system session-id project-id query request-id user-message-id cancellation-token]
  (try
    (cancel/throw-if-cancelled! cancellation-token)
    (if-let [memory-service (:memory-service system)]
      (if-not (str/blank? (or query ""))
        (recall/recall memory-service query
                       (cond-> {:limit memory-result-limit
                                :session-id session-id
                                :entity-type :session
                                :entity-id session-id
                                :exclude-message-id user-message-id
                                :cancellation-token cancellation-token
                                :scope {:type :session :id session-id}}
                         project-id (assoc :project-id (str project-id))))
        empty-recall)
      empty-recall)
    (catch Exception e
      (when (= :chat-cancelled (:type (ex-data e))) (throw e))
      (util/emit! system {:event-type :message-update
                          :entity-type :session
                          :entity-id session-id
                          :request-id request-id
                          :payload {:kind :memory-recall-failed
                                    :message (.getMessage e)
                                    :type (some-> e ex-data :type)}})
      empty-recall)))

(defn memory-message [recall]
  {:role "system"
   :content (prompts/render "memory-context"
                            {:memory_json (compact-memory-json recall)})})
