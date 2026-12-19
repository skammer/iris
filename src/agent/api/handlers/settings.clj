(ns agent.api.handlers.settings
  (:require [agent.api.helpers :as h]
            [agent.api.responses :as responses]
            [agent.board.store :as board]
            [agent.chat.turn :as turn]
            [agent.config :as config]
            [agent.tools.common.workspace :as workspace]
            [agent.security :as security]
            [agent.ui.markdown :as markdown]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str])
  (:import [java.nio.file Files StandardCopyOption]
           [java.nio.file.attribute PosixFilePermissions]))

(defonce ^:private mutex (Object.))
(def ^:private marker "•••• protected ••••")

(defn- check [ok message]
  (when-not ok (throw (ex-info message {:ui true}))))

(defn- guarded [f]
  (let [p (.normalize (.toAbsolutePath (.toPath f)))]
    (check (= (str p) (.getCanonicalPath f)) "Symbolic links are not editable.")
    (check (not (Files/isSymbolicLink p)) "Symbolic links are not editable.")
    f))

(defn- write! [file text]
  (guarded file)
  (io/make-parents file)
  (let [p (.toPath file)
        attr (PosixFilePermissions/asFileAttribute (PosixFilePermissions/fromString "rw-------"))
        tmp (Files/createTempFile (.getParent p) ".iris-" ".tmp"
                                  (into-array java.nio.file.attribute.FileAttribute [attr]))]
    (try
      (spit (.toFile tmp) text)
      (Files/move tmp p (into-array java.nio.file.CopyOption
                                    [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
      (finally (Files/deleteIfExists tmp)))))

(defn- admin-key []
  (or (not-empty (System/getenv "IRIS_ADMIN_KEY"))
      (let [file (guarded (io/file (config/global-config-dir) "admin.key"))]
        (when-not (.exists file) (write! file (str (random-uuid) (random-uuid))))
        (not-empty (str/trim (slurp file))))))

(defn- session-file [key token]
  ;; Only the digest is stored. Changing the admin key invalidates every token.
  (guarded (io/file (config/global-config-dir) ".settings-sessions"
                    (security/sha256-hex (str token ":" key)))))

(defn- authenticate [{:keys [headers]}]
  (when (and (= "1" (get headers "x-iris-ui"))
             (not= "cross-site" (get headers "sec-fetch-site")))
    (when-let [key (admin-key)]
      (if (security/constant-time= key (headers "x-iris-admin"))
        {:key key}
        (when-let [token (not-empty (headers "x-iris-session"))]
          (let [file (session-file key token)]
            (when (.isFile file) {:session file})))))))

(defn- catalog [system]
  (let [g (config/global-config-dir) l (config/local-config-dir)
        root (get-in system [:config :tools :workspace :root])
        sources (config/config-sources (:config-path system))]
    (into (sorted-map)
          (concat
           (for [[scope dir] [["Global" g] ["Local" l]] n config/markdown-file-names]
             [(str scope "/" n) (io/file dir n)])
           (when root
             (for [n ["prompts/AUTONOMY.md" "prompts/COMMUNICATION.md" "memory/MEMORY.md" "memory/USER.md" "memory/NOW.md"]]
               [(str "Workspace/" n) (io/file root n)]))
           (for [[idx {:keys [file path]}] (map-indexed vector sources)
                 :when (str/ends-with? path ".edn")]
             [(format "Config/%03d %s" idx (.getName file)) file])))))

(defn- protected? [k]
  (re-find #"(?i)(password|passwd|secret|credential|headers?|access[-_]?token|refresh[-_]?token|bot[-_]?token|api[-_]?token|authorization|cookie|bearer|private-key|api[-_]?key|access[-_]?key|(?:^|[:./_-])(?:env|args|key|token|dsn|command|auth)$)" (str k)))

(defn- hide [v]
  (cond
    (map? v) (into {} (for [[k x] v] [k (if (protected? k) marker (hide x))]))
    (vector? v) (mapv hide v)
    (list? v) (apply list (map hide v))
    (set? v) (set (map hide v))
    (and (string? v) (re-find #"(?i)(?:sk-|bearer |://[^/ ]+@|[?&](?:key|token|password|signature|api[-_]?key)=|-----BEGIN .*PRIVATE)" v)) marker
    :else v))

(defn- restore [original proposed]
  (let [visible (hide original)]
    (cond
      (= visible proposed) original
      (= visible marker) (check false "Protected fields are read-only.")
      (and (map? original) (map? proposed))
      (do (doseq [[k v] visible :when (str/includes? (pr-str v) marker)]
            (check (contains? proposed k) "Cannot remove protected fields."))
          (into {} (for [[k x] proposed]
                     [k (if (protected? k)
                          (do (check (and (contains? original k) (= marker x)) "Protected fields are read-only.")
                              (get original k))
                          (restore (get original k) x))])))
      (and (vector? original) (vector? proposed) (= (count original) (count proposed)))
      (mapv restore original proposed)
      :else (do (check (not (str/includes? (pr-str [visible proposed]) marker)) "Keep protected fields in place.")
                proposed))))

(defn- pretty [v] (with-out-str (pp/pprint v)))
(defn- display [edn? text] (if edn? (pretty (hide (config/read-complete-edn text))) text))
(defn- loader [m] (filterv #(or (= % :config) (= "config" (namespace %))) (filter keyword? (keys m))))
(defn- validate! [system file raw text]
  (let [old (config/read-complete-edn raw)
        proposed (config/read-complete-edn text)]
    (check (map? proposed) "Expected one EDN map.")
    (let [new (restore old proposed)]
      (check (= (select-keys old (loader old)) (select-keys new (loader new))) "Include paths are read-only.")
      (binding [config/*preview-files* {(.getCanonicalPath file) new}]
        (config/validate-effective-config (:config-path system)))
      (pretty new))))

(defn- document [system {:keys [id action text revision version]}]
  (let [file (guarded (or (get (catalog system) id) (check false "Unknown file.")))
        edn? (str/ends-with? id ".edn")
        default (when (str/starts-with? id "Global/") (config/default-file-content (.getName file)))
        raw (if (.isFile file) (slurp file) (or default ""))
        rev (security/sha256-hex (str (.exists file) raw))
        dir (guarded (io/file (config/global-config-dir) ".changes" (security/sha256-hex (.getCanonicalPath file))))
        versions (->> (.list dir) (filter #(re-matches #"\d+-[a-f0-9-]+" %)) sort reverse vec)
        shown (display edn? raw)]
    (case action
      "read" (do (when version (check (some #{version} versions) "Unknown version."))
                 {:id id :revision rev :exists (.exists file) :versions versions :default default
                  :text shown :draft (when version (display edn? (slurp (guarded (io/file dir version)))))})
      ("validate" "save")
      (do
        (check (= rev revision) "File changed on disk. Reload before saving.")
        (check (and (string? text) (<= (alength (.getBytes ^String text "UTF-8"))
                                       (cond (str/includes? id "/prompts/") 32768
                                             (str/includes? id "/memory/") 131072 :else 1048576))) "Invalid file size.")
        (let [new (if edn? (validate! system file raw text) text)]
          (if (= action "validate")
            {:valid true :text (display edn? new)}
            (do (when (not= shown text)
                  (write! (io/file dir (str (System/currentTimeMillis) "-" (random-uuid))) raw)
                  (write! file new))
                (document system {:id id :action "read"}))))))))

(defn- overview [system]
  (let [cfg (config/load-config (:config-path system))
        ws (get-in cfg [:tools :workspace])
        owner {:telegram-chat-id (:owner ws)}
        policy (turn/policy-messages {:config cfg})]
    {:files (mapv (fn [[id f]] {:id id :exists (.isFile f)}) (catalog system))
     :effective (pretty (hide (dissoc cfg :iris)))
     :active (vec (for [m policy :let [src (get-in m [:metadata :prompt-section :source])] :when (map? src)]
                    (str (str/capitalize (name (:scope src))) "/" (:name src))))
     :limits (board/limits cfg)
     :prompt (str/join "\n\n" (remove str/blank?
                                      (concat (map #(str "## " (pr-str (get-in % [:metadata :prompt-section :source]))
                                                         "\n" (:content %)) policy)
                                              [(workspace/instructions ws owner) (workspace/briefing ws owner)])))
     :sources (mapv (fn [{:keys [path stripped-config]}]
                      {:path path :keys (mapv str (keys stripped-config))})
                    (config/config-sources (:config-path system)))}))

(defn- fields [path value]
  (if (map? value)
    (mapcat (fn [[k v]] (fields (conj path k) v)) value)
    (when-not (str/includes? (pr-str value) marker)
      [{:path (pr-str path) :value (pr-str value)}])))

(defn- form [system {:keys [text changes id]}]
  (let [m (config/read-complete-edn text)
        _ (check (map? m) "Expected EDN map.")
        data (reduce (fn [acc {:keys [path value]}]
                       (let [ks (config/read-complete-edn path)]
                         (check (and (vector? ks) (seq ks)) "Invalid path.")
                         (assoc-in acc ks (config/read-complete-edn value)))) m changes)
        explicit (fields [] (hide data))
        existing (set (map :path explicit))
        global? (= (.getCanonicalPath (io/file (config/global-config-dir) "config.edn"))
                   (some-> (get (catalog system) id) .getCanonicalPath))
        cfg (config/load-config (:config-path system))
        base (if global? (select-keys cfg config/app-config-keys) {})
        model (-> base
                  (assoc-in [:chat :agents] (merge {:provider nil :model nil} (board/limits cfg)
                                                   (get-in cfg [:chat :agents])))
                  (assoc-in [:chat :board?] (get-in cfg [:chat :board?] true)))
        inherited (for [[k v] (hide model)
                        :let [alias (keyword "iris" (name k))
                              key (if (contains? data alias) alias k)]
                        field (fields [key] v)
                        :when (not (existing (:path field)))]
                    (assoc field :inherited true))]
    {:fields (vec (concat explicit inherited)) :text (pretty (hide data))}))

(defn handle [system request]
  (let [reply #(responses/json-response %1 %2 {"Cache-Control" "no-store"})]
    (try
      (locking mutex
        (if-let [{:keys [key session]} (authenticate request)]
          (let [{:keys [action mode] :as body} (h/read-json-body request)]
            (reply 200 (case action
                         "remember" (let [token (str (random-uuid) (random-uuid))]
                                      (check key "Admin key required.")
                                      (write! (session-file key token) "")
                                      {:token token})
                         "lock" (do (when session (Files/deleteIfExists (.toPath session)))
                                    {:locked true})
                         "list" (overview system)
                         "form" (form system body)
                         "preview" {:html (markdown/markdown->html (:text body))}
                         "reload" (do (check (#{"soft" "full"} mode) "Unknown mode.")
                                      (select-keys ((get-in system [:system-control :reload!])
                                                    system {:mode (keyword mode) :source "ui"}) [:status :mode]))
                         (document system body))))
          (reply 403 {:error "Enter IRIS_ADMIN_KEY or the contents of admin.key in the Iris config directory."})))
      (catch Exception e
        (reply 400 {:error (if (:ui (ex-data e)) (.getMessage e)
                               (str "Check EDN, settings and file permissions. "
                                    (str/join ", " (keep :path (:errors (ex-data e))))))})))))
