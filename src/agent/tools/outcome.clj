(ns agent.tools.outcome
  "Classification shared by tool execution, receipts, and progress tracking.")

(defn returned-error [tool-name result]
  (when (map? result)
    (let [{:keys [exit status isError error-type reason error]} result
          shell? (contains? #{:shell :bash} (keyword tool-name))]
      (cond
        (and shell? error-type)
        {:error-type error-type :reason (or reason "Command interrupted")}

        (and shell? (number? exit) (not (zero? exit)))
        {:error-type :process-exit :reason (str "Command exited with code " exit)}

        (true? isError)
        {:error-type :mcp-tool-error :reason "Remote tool reported an error"}

        (and (= :subagent (keyword tool-name)) error-type)
        {:error-type error-type :reason error}

        (and (= :http (keyword tool-name)) (number? status) (>= status 400))
        {:error-type :http-error :reason (str "HTTP request failed: " status)}))))

(defn result-fields [tool-name result]
  (let [failure (returned-error tool-name result)]
    (cond-> {:status (if failure :error :ok) :result result}
      failure (merge failure {:error (:reason failure)})
      (:output-ref result) (assoc :output-ref (:output-ref result)))))
