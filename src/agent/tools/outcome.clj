(ns agent.tools.outcome
  "Classification shared by tool execution, receipts, and progress tracking."
  (:require [agent.mcp.result :as mcp-result]))

(defn returned-error [tool-name result]
  (when (map? result)
    (let [{:keys [exit status isError error-type reason error]} result
          shell? (contains? #{:shell :bash} (keyword tool-name))]
      (cond
        (mcp-result/wrapped? result)
        (when (true? isError)
          {:error-type :mcp-tool-error :reason "Remote tool reported an error"})

        (and shell? error-type)
        {:error-type error-type :reason (or reason "Command interrupted")}

        (and shell? (number? exit) (not (zero? exit)))
        {:error-type :process-exit :reason (str "Command exited with code " exit)}

        (and (= :subagent (keyword tool-name)) error-type)
        {:error-type error-type :reason error}

        (and (= :http (keyword tool-name)) (number? status) (>= status 400))
        {:error-type :http-error :reason (str "HTTP request failed: " status)}))))

(defn result-fields [tool-name result]
  (let [failure (returned-error tool-name result)
        mcp? (mcp-result/wrapped? result)]
    (cond-> {:status (if failure :error :ok) :result result}
      mcp? (assoc :result-kind :mcp)
      failure (merge failure {:error (:reason failure)})
      (and (not mcp?) (:output-ref result)) (assoc :output-ref (:output-ref result)))))
