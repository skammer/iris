(ns agent.tools.common.context
  "Manage only the calling agent's in-memory context for this turn."
  (:require [agent.defaults :as defaults]
            [agent.runtime.context-view :as view]
            [agent.runtime.tokens :as tokens]
            [agent.tools.core :as tools]
            [clojure.string :as str]))

(defn execute! [{:keys [action summary] :as input} {:keys [context-meter context-view]}]
  (when-not context-meter
    (throw (tools/validation-error "Context control requires an active turn." {})))
  (let [allowed (case action "read" #{:revision :offset} "replace" #{:revision :blocks}
                      "compact" #{:summary} #{})]
    (when-not (every? (conj allowed :action) (keys input))
      (throw (tools/validation-error "Unexpected argument for this context action." {}))))
  (case action
    "meter" (dissoc @context-meter :requested-summary)
    "read" (view/read! context-view input)
    "replace" (do
                (when (:compact @context-meter)
                  (throw (tools/validation-error "Compaction is already queued." {})))
                (view/queue! context-view input))
    "compact"
    (let [limit (or (:summary-max-tokens @context-meter) defaults/summary-max-tokens)]
      (when (some-> context-view deref :pending)
        (throw (tools/validation-error "A replacement is already queued." {})))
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
          "read lists context blocks and token sizes. Page using revision and offset=next_offset. "
          "replace takes that revision and the full desired blocks array for this run only, e.g. "
          "[{\"ref\":1},{\"note\":\"Tests passed\"},{\"ref\":4}]. Omitted refs leave the prompt. "
          "Keep pinned refs in place. Newer messages stay automatically. The next [iris] meter reports the result.")
     :category :system :operation :read :action-key :action
     :input-schema [:map {:closed true}
                    [:action [:enum "meter" "compact" "read" "replace"]]
                    [:revision {:optional true} :int]
                    [:offset {:optional true} :int]
                    [:blocks {:optional true} [:vector [:map {:closed true}
                                                        [:ref {:optional true} :int]
                                                        [:note {:optional true} :string]]]]
                    [:summary {:optional true} :string]])
    :execute-fn execute!}))
