(ns agent.tools.bundles
  "Model-facing tool sets and compatibility identities.")

(def coding-tools #{:read :bash :edit :write})
(def read-only-tools #{:read :grep :find :ls})

(defn tool-names [bundle]
  (case (some-> bundle keyword)
    :coding coding-tools
    :read-only read-only-tools
    nil))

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
