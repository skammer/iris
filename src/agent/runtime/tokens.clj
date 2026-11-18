(ns agent.runtime.tokens
  "Small deterministic token estimator for runtime budgeting."
  (:import
   [java.nio.charset StandardCharsets]))

(defn estimate
  [value]
  (let [text (cond
               (string? value) value
               (nil? value) ""
               :else (pr-str value))]
    (max 1 (quot (+ 3 (alength (.getBytes ^String text StandardCharsets/UTF_8))) 4))))

(defn fit-text
  "Return a UTF-8 code-point-safe prefix for the heuristic text budget."
  [^String text budget]
  (loop [idx 0 remaining (* 4 budget)]
    (if (< idx (.length text))
      (let [codepoint (.codePointAt text idx)
            width (cond (< codepoint 128) 1
                        (< codepoint 2048) 2
                        (< codepoint 65536) 3
                        :else 4)]
        (if (>= remaining width)
          (recur (+ idx (Character/charCount codepoint)) (- remaining width))
          (subs text 0 idx)))
      text)))
