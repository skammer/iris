(ns agent.tools.common.workspace
  "Owner-scoped editable memory and a separate application database."
  (:require [agent.tools.common.context :as context-tool]
            [agent.tools.core :as tools]
            [agent.workspace.local :as local]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn authorized? [{:keys [owner]} context]
  (or (and (:cron-run-id context) (:owner-session context) (contains? (:permissions context) :workspace))
      (and (pos-int? owner) (= owner (:telegram-chat-id context))
           (not (:telegram-thread-id context)))))

(defn call! [{:keys [root]} input]
  (try (local/request root input)
       (catch Exception e
         (throw (tools/validation-error (or (.getMessage e) "Workspace error") {})))))

(defn workspace-tool [cfg]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :workspace
     (str "Private persistent workspace. list/search/read/write/archive/history/diff/restore Markdown memory (path relative to memory, write replaces full content, restore takes Git revision). "
          "Keep MEMORY.md as map, USER.md preferences, NOW.md open commitments, interests/ and projects/ for detail. inbox/ for hypotheses. "
          "In a private goal run checkpoint saves content (next step, 1500 chars max) for recovery. Use the context tool for meter and compact. "
          "sql_query and sql_execute use a separate SQLite database, one statement with ? params. Use CREATE TABLE IF NOT EXISTS and UPSERT. No ATTACH or DELETE.")
     :category :memory :operation :act :action-key :action
     :read-only-actions #{:meter :compact :diff :list :read :search :history :sql_query}
     :required-permissions #{:memory-read} :act-permissions #{:memory-write}
     :input-schema [:map {:closed true}
                    [:action [:enum "checkpoint" "meter" "compact" "diff" "list" "read" "search" "write" "history" "archive" "restore" "sql_query" "sql_execute"]]
                    [:path {:optional true} :string]
                    [:content {:optional true} :string]
                    [:summary {:optional true} :string]
                    [:revision {:optional true} :string]
                    [:query {:optional true} :string]
                    [:include-drafts {:optional true} :boolean]
                    [:sql {:optional true} :string]
                    [:params {:optional true} [:vector [:maybe [:or :string :int :double :boolean]]]]])
    :execute-fn (fn [input context]
                  (when-not (authorized? cfg context)
                    (throw (tools/permission-error #{:workspace} (:permissions context))))
                  (when (and (contains? input :summary) (not= "compact" (:action input)))
                    (throw (tools/validation-error "summary is only used by compact." {})))
                  (case (:action input)
                    "checkpoint" (if-let [save! (and (:cron-run-id context) (:checkpoint! context))]
                                   (save! (:content input))
                                   (throw (tools/validation-error "Checkpoint requires a private goal run" {})))
                    ;; Old prompts may still use the owner-scoped aliases.
                    ("meter" "compact") (context-tool/execute! input context)
                    (call! cfg input)))}))

(defn instructions [cfg context]
  (when (and (:root cfg) (authorized? cfg context))
    (str/join "\n"
              (for [name ["AUTONOMY.md" "COMMUNICATION.md"]
                    :let [f (io/file (:root cfg) "prompts" name)]
                    :when (and (.isFile f) (not (java.nio.file.Files/isSymbolicLink (.toPath f)))
                               (<= (.length f) 32768))]
                (slurp f)))))

(defn briefing [cfg context]
  (when (and (:root cfg) (authorized? cfg context))
    (str "Private working notes for reference. Use workspace to read details and keep them current.\n"
         (str/join "\n"
                   (for [name ["MEMORY.md" "USER.md" "NOW.md"]
                         :let [f (io/file (:root cfg) "memory" name)]
                         :when (and (.isFile f) (not (java.nio.file.Files/isSymbolicLink (.toPath f)))
                                    (<= (.length f) 131072))]
                     (str name "\n" (slurp f)))))))
