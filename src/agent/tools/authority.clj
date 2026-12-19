(ns agent.tools.authority
  "Owner authority for Iris workspaces. Unknown capabilities require approval."
  (:require [agent.security :as security]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn load-policy [{:keys [root owner owner-admin?]}]
  (when root
    (let [file (io/file root "cron-grants.edn")]
      {:owner owner :owner-admin? (true? owner-admin?)
       :grants (when (.isFile file) (edn/read-string (slurp file)))})))

(def ^:private autonomous
  #{:spawn_agent :list_agents :inbox :send_message :read_thread :wait_for :task :stop_agent
    :ask_user :subagent :read :ls :find :grep :web_search :web_extract :tool_search :tool_result_read
    :context :workspace :scratchpad_read :scratchpad_replace :scratchpad_search
    :message_get :message_search :memory_recall :memory_find_similar :vault_search
    :skills_list :skills_read :todo_get :todo_list :todo_search :todo_write
    :telegram_list_reactions :telegram_delivery_status})

(defn- owner-admin? [{:keys [owner owner-admin?]} context]
  (and (true? owner-admin?) (true? (:yolo? context))
       (pos-int? owner) (= owner (:telegram-chat-id context))
       (= :chat (:permission-profile context))
       (not-any? context [:telegram-thread-id :telegram-topic-scoped? :delegated?
                          :private-worker? :cron-run-id :approval-id])))

(defn owner-prompt-edit? [policy context input]
  (and (owner-admin? policy context)
       (= :update (:action input))
       (every? #{:action :id :revision :prompt :purpose} (keys input))
       (string? (:id input)) (pos-int? (:revision input)) (string? (:prompt input))))

(defn protected? [{:keys [owner] :as policy} {:keys [source name]} input op context]
  (not (and (= :builtin source)
            (or (autonomous name)
                (and (#{:bash :write :edit :system_reload} name) (owner-admin? policy context))
                (and (= :cronjob name) (owner-prompt-edit? policy context input))
                (and (#{:homeassistant :cronjob} name) (= :read op))
                (and (= :cronjob name) (= :create (:action input))
                     (#{:iris-research :iris-dream} (keyword (:tool-profile input))))
                (and (= :cron_notify name) (:cron-run-id context))
                (and (= :telegram_ask name) owner (= owner (:telegram-chat-id context))
                     (not (:telegram-thread-id context)) (not (:delegated? context)))))))

(defn- grant-hash [{:keys [revision prompt files commands]}]
  ;; EDN distinguishes literal arguments from keyword placeholders.
  (security/sha256-hex (pr-str [revision prompt (into (sorted-map) files) commands])))

(defn- binding-for [grant revision prompt]
  {:grant-hash (grant-hash grant)
   :revision revision :prompt (security/sha256-hex prompt)})

(defn prompt-binding
  "Carry only a currently matching grant through an owner-authorized text edit."
  [policy {:keys [id revision prompt origin]} new-prompt]
  (when-let [grant (get-in policy [:grants id])]
    (when-not (or (and (= revision (:revision grant))
                       (= (security/sha256-hex prompt) (:prompt grant)))
                  (= (:prompt-binding origin) (binding-for grant revision prompt)))
      (throw (ex-info "Cron command grant is already stale. Review it before editing this job."
                      {:type :validation-failed :id id})))
    (binding-for grant (inc revision) new-prompt)))

(defn run-scope [{:keys [job-id job-revision trigger scheduled-for snapshot]}]
  (when (= :scheduled trigger)
    (cond-> {:job job-id :revision job-revision :reference (str scheduled-for)
             :prompt (security/sha256-hex (:prompt snapshot))}
      (:prompt-binding snapshot) (assoc :prompt-binding (:prompt-binding snapshot)))))

(defn- argument [spec token reference]
  ;; Normalize only scalar data. Never evaluate shell quoting or expand variables.
  (let [value (or (second (re-matches #"\"([^\"]*)\"" token))
                  (second (re-matches #"'([^']*)'" token))
                  token)]
    (case spec
      :reference (when (= value reference) reference)
      :number (re-matches #"-?[0-9]{1,12}(?:\.[0-9]{1,12})?" value)
      :number-or-null (if (= "null" value) value (argument :number token reference))
      :digest (re-matches #"[0-9a-f]{64}" token)
      :text (second (re-matches #"'([^'\x00]*)'" token))
      (when (and (string? spec) (= token spec)) token))))

(defn- argv-for [spec tokens reference]
  (when (= (count spec) (count tokens))
    (let [argv (mapv #(argument %1 %2 reference) spec tokens)]
      (when (every? some? argv) argv))))

(defn scheduled-argv
  "No shell expansion. A matching template can run at most once in a scheduled run."
  [{:keys [grants]} {:keys [job revision prompt reference used prompt-binding]} command]
  (let [{:keys [files commands] :as grant} (get grants job)]
    (when (and grant used
               (or (and (= revision (:revision grant)) (= prompt (:prompt grant)))
                   (and prompt-binding
                        (= revision (:revision prompt-binding))
                        (= prompt (:prompt prompt-binding))
                        (= (:grant-hash prompt-binding) (grant-hash grant))))
               (seq files) (string? command)
               (every? (fn [[path digest]]
                         (and (.isFile (io/file path)) (= digest (security/sha256-hex (slurp path)))))
                       files))
      (let [tokens (re-seq #"'[^']*'|[^\s']+" command)]
        (when (= command (str/join " " tokens))
          (some (fn [spec]
                  (when-let [argv (argv-for spec tokens reference)]
                    (let [[prior _] (swap-vals! used conj spec)]
                      (when-not (contains? prior spec) argv))))
                commands))))))
