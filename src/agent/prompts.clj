(ns agent.prompts
  "Classpath-backed prompt templates."
  (:require
   [agent.security :as security]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(def prompts-root "prompts")

(def ^:private bundled-mode-names
  ["ask"
   "brainstorm"
   "code"
   "debug"
   "default"
   "frontend-design"
   "plan"
   "review"
   "review-security"
   "simplify"
   "write-prompt"])

(defn load-prompt
  [prompt-name]
  (let [path (str prompts-root "/" prompt-name ".md")]
    (if-let [resource (io/resource path)]
      (slurp resource)
      (throw (ex-info "Prompt resource not found"
                      {:type :prompt-resource-not-found
                       :path path})))))

(defn- render-text [text values]
  (let [bindings (into {} (map (fn [[key value]] [(name key) (str (or value ""))])) values)]
    (str/replace text #"\{\{([^{}]+)\}\}"
                 (fn [[placeholder key]] (get bindings key placeholder)))))

(defn render [prompt-name values]
  (render-text (load-prompt prompt-name) values))

(defn expand-command
  "Resolve the explicit user command. Its original message stays in history."
  [prompt]
  (when (and (string? prompt) (re-find #"^\s*/template(?:\s|$)" prompt))
    (let [[_ name request] (re-matches #"(?s)\s*/template\s+([a-z-]+)\s+(.+)" prompt)]
      (when-not (and (contains? #{"review" "plan"} name) (not (str/blank? request)))
        (throw (ex-info "Use /template review <task> or /template plan <task>"
                        {:type :validation-failed})))
      (let [source (load-prompt (str "templates/" name))]
        {:name name :revision (security/sha256-hex source)
         :content (render-text source {:request request})}))))

(defn list-modes []
  bundled-mode-names)

(defn- mode-name [mode]
  (some-> mode name str/trim not-empty))

(defn get-mode
  [mode]
  (let [mode* (mode-name mode)]
    (when-not (some #{mode*} bundled-mode-names)
      (throw (ex-info "Prompt mode not found"
                      {:type :prompt-mode-not-found
                       :mode mode
                       :available-modes bundled-mode-names})))
    (load-prompt (str "modes/" mode*))))

(defn apply-mode
  [messages mode]
  (if (some-> mode mode-name)
    (into [{:role "system"
            :content (get-mode mode)}]
          (or messages []))
    (vec (or messages []))))
