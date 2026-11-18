(ns agent.tools.bundles
  "Model-facing tool sets and compatibility identities.")

(def coding-tools #{:read :bash :edit :write})
(def read-only-tools #{:read :grep :find :ls})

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

(def legacy-aliases
  {:fs_read :read
   :shell :bash
   :fs_replace :edit
   :fs_write :write
   :fs_create :write
   :fs_search :grep
   :fs_list :ls})

(defn canonical-name [tool]
  (let [tool (some-> tool keyword)]
    (get legacy-aliases tool tool)))
