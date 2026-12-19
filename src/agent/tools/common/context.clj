(ns agent.tools.common.context
  "Manage only the calling agent's in-memory context for this turn."
  (:require [agent.defaults :as defaults]
            [agent.runtime.tokens :as tokens]
            [agent.tools.core :as tools]
            [clojure.string :as str]))

(defn execute! [{:keys [action summary]} {:keys [context-meter]}]
  (when-not context-meter
    (throw (tools/validation-error "Context control requires an active turn." {})))
  (case action
    "meter"
    (do
      (when (some? summary)
        (throw (tools/validation-error "summary is only used by compact." {})))
      (dissoc @context-meter :requested-summary))
    "compact"
    (let [limit (or (:summary-max-tokens @context-meter) defaults/summary-max-tokens)]
      (when (and (some? summary) (or (str/blank? summary) (> (tokens/estimate summary) limit)))
        (throw (tools/validation-error (str "Provide a nonblank summary up to ~" limit " tokens or omit it.") {})))
      (swap! context-meter assoc :compact true :requested-summary summary)
      {:requested true})))

(defn create-tool []
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :context
     (str "Manage your own context. meter reports remaining space, usage and budgets. "
          "compact requests space on the next step. Supply a summary of goals, constraints, decisions, "
          "evidence IDs and open work, including relevant earlier summaries. Omit summary for automatic summarization. "
          "The next [iris] meter reports the result.")
     :category :system :operation :read :action-key :action
     :input-schema [:map {:closed true}
                    [:action [:enum "meter" "compact"]]
                    [:summary {:optional true} :string]])
    :execute-fn execute!}))
