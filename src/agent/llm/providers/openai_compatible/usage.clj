(ns agent.llm.providers.openai-compatible.usage
  "Usage normalization for OpenAI-compatible providers.")

(defn cached-tokens
  ([usage] (cached-tokens usage 0))
  ([usage fallback]
   (or (get-in usage [:prompt_tokens_details :cached_tokens])
       (get-in usage [:input_tokens_details :cached_tokens])
       (get-in usage [:cache_tokens_details :cached_tokens])
       (:cached_tokens usage)
       (:cache_read_input_tokens usage)
       (:prompt_cache_read_tokens usage)
       (:prompt_cache_hit_tokens usage)
       fallback)))

(defn- cache-usage [usage]
  (let [read-tokens (cached-tokens usage nil)
        write-tokens (or (get-in usage [:prompt_tokens_details :cache_write_tokens])
                         (get-in usage [:input_tokens_details :cache_write_tokens])
                         (:cache_write_tokens usage)
                         (:cache_creation_input_tokens usage))]
    (cond-> {:cached-tokens (or read-tokens 0)}
      (number? read-tokens) (assoc :cache-read-tokens read-tokens)
      (number? write-tokens) (assoc :cache-write-tokens write-tokens))))

(defn chat->estimate [response]
  (let [usage (:usage response)]
    (merge {:tokens (or (:total_tokens usage) 0)
            :prompt-tokens (or (:prompt_tokens usage) 0)
            :completion-tokens (or (:completion_tokens usage) 0)
            :cost-usd nil}
           (cache-usage usage))))

(defn responses->estimate [response]
  (let [usage (:usage response)]
    (merge {:tokens (or (:total_tokens usage) 0)
            :prompt-tokens (or (:input_tokens usage) 0)
            :completion-tokens (or (:output_tokens usage) 0)
            :cost-usd nil}
           (cache-usage usage))))
