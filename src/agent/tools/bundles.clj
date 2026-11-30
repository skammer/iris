(ns agent.tools.bundles
  "Model-facing tool sets for coding and exploration.")

(def coding-tools #{:read :bash :edit :write})
(def exploration-tools #{:grep :find :ls})
(def read-only-tools (conj exploration-tools :read))

(defn tool-names [bundle]
  (case (some-> bundle keyword)
    :coding coding-tools
    :read-only read-only-tools
    nil))

(defn mcp-permitted? [description bundle]
  (let [bundle (some-> bundle keyword)]
    (and (= :mcp (:source description))
         (contains? (get-in description [:source-details :bundles]) bundle)
         (or (not= :read-only bundle) (= :read (:operation description))))))

(defn mcp-tool-names [descriptions bundle]
  (into #{} (comp (filter #(mcp-permitted? % bundle)) (map :name)) descriptions))

(defn mcp-evidence? [description]
  (and (= :mcp (:source description))
       (= :read (:operation description))
       (true? (get-in description [:source-details :magi?]))))
