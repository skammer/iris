(ns agent.skills
  "Filesystem-backed skill discovery. Reads SKILL.md files from configured
   roots, extracts metadata/frontmatter, and returns paged summaries for API,
   UI, and prompt construction."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   (java.nio.charset StandardCharsets)
   (java.nio.file Files StandardCopyOption)
   (java.security MessageDigest)))

(def default-page-size 50)
(def max-page-size 200)

(defn- existing-dir [path]
  (let [file (io/file path)]
    (when (.isDirectory file)
      file)))

(defn- parse-frontmatter* [content]
  (let [lines (str/split-lines content)]
    (if (= "---" (first lines))
      (let [[frontmatter-lines rest-lines] (split-with #(not= "---" %) (rest lines))]
        (if (seq rest-lines)
          [(loop [remaining frontmatter-lines
                  meta {}]
             (if-let [line (first remaining)]
               (if (str/blank? line)
                 (recur (rest remaining) meta)
                 (let [[k v] (str/split line #":" 2)
                       value (some-> v str/trim)]
                   (if (and k (#{">" ">-" "|" "|-"} value))
                     (let [[block tail] (split-with #(or (str/blank? %)
                                                        (re-find #"^\s" %))
                                                    (rest remaining))
                           block-lines (map str/trim block)
                           block-value (if (str/starts-with? value ">")
                                         (str/join " " block-lines)
                                         (str/join "\n" block-lines))]
                       (recur tail (assoc meta (keyword (str/trim k)) block-value)))
                     (recur (rest remaining)
                            (if (and k v)
                              (assoc meta (keyword (str/trim k)) value)
                              meta)))))
               meta))
           (str/trim (str/join "\n" (rest rest-lines)))]
          [nil content]))
      [nil content])))

(defn- first-markdown-blurb [content]
  (loop [lines (str/split-lines (or content ""))
         in-fence? false]
    (when-let [line (first lines)]
      (let [trimmed (str/trim line)]
        (cond
          (str/starts-with? trimmed "```")
          (recur (rest lines) (not in-fence?))

          (or in-fence?
              (str/blank? trimmed)
              (= "---" trimmed)
              (str/starts-with? trimmed "#"))
          (recur (rest lines) in-fence?)

          (> (count trimmed) 160)
          (str (subs trimmed 0 157) "...")

          :else trimmed)))))

(defn slash-command-name? [value]
  (boolean (and (string? value)
                (re-matches #"[A-Za-z0-9][A-Za-z0-9_-]*" value))))

(declare content-revision)

(defn- load-source [skill-file source]
  (let [skill-dir (.getParentFile ^java.io.File skill-file)]
    (when (and (.isFile skill-file) (not (Files/isSymbolicLink (.toPath skill-file))))
      (let [content (slurp skill-file :encoding "UTF-8")
            [frontmatter body] (parse-frontmatter* content)
            frontmatter (or frontmatter {})
            name (or (:name frontmatter) (.getName skill-dir))
            description (or (:description frontmatter)
                            (first-markdown-blurb body))]
        (when (and (slash-command-name? name)
                   (not (str/blank? description))
                   (not (str/blank? body)))
          {:name name
           :description description
           :body body
           :revision (content-revision content)
           :manual-only? (= "true" (some-> (:disable-model-invocation frontmatter) str/lower-case))
           :path (.getAbsolutePath skill-file)
           :base-dir (.getAbsolutePath skill-dir)
           :source source})))))

(defn- load-skill-file [skill-dir source]
  (load-source (io/file skill-dir "SKILL.md") source))

(defn load-skills-from-dir
  [dir source]
  (if-let [root (some-> (existing-dir dir) .getCanonicalFile)]
    (let [direct (load-skill-file root source)
          children (->> (.listFiles root)
                        (filter #(and (.isDirectory %)
                                      (not (Files/isSymbolicLink (.toPath %)))))
                        (map #(load-skill-file % source))
                        (remove nil?))]
      (->> (cond-> children direct (conj direct))
           (sort-by :name)
           vec))
    []))

(defn- file-stamp [^java.io.File file]
  (when (.isFile file)
    [(.getAbsolutePath file) (.lastModified file) (.length file)
     (try (Files/getAttribute (.toPath file) "unix:ctime" (make-array java.nio.file.LinkOption 0))
          (catch UnsupportedOperationException _ nil)
          (catch java.io.IOException _ nil))]))

(defn- dir-fingerprint
  "Cheap staleness stamp. Track ctime on platforms that expose it."
  [dir]
  (if-let [root (existing-dir dir)]
    (let [root-skill (io/file root "SKILL.md")]
      (->> (cond-> (vec (.listFiles root))
             (.isFile root-skill) (conj root))
           (filter #(.isDirectory %))
           (keep #(file-stamp (io/file % "SKILL.md")))
           set))
    #{}))

(defn- registry-fingerprint [registry]
  [(mapv dir-fingerprint (:dirs registry))
   (mapv #(file-stamp (io/file (:skill-path %))) (:bundle-sources registry))])

(defn create-registry
  [{:keys [dirs bundle-dirs bundle-sources write-dir]
    :or {dirs ["skills"]}}]
  {:dirs (vec (distinct (concat dirs (when write-dir [write-dir]) bundle-dirs)))
   :bundle-sources (vec bundle-sources)
   :write-dir (or write-dir (last dirs))
   ;; Registry-scoped scan cache: {:fingerprint <registry-fingerprint>
   ;;                              :skills <list-skills result>}.
   :cache (atom nil)})

(declare list-skills skill-map)

(defn content-revision [content]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes (str content) StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and (int %) 0xff)) digest))))

(defn validate-proposed-skill! [content]
  (let [[frontmatter body] (parse-frontmatter* content)
        name (:name frontmatter)
        description (:description frontmatter)]
    (when-not (and (slash-command-name? name)
                   (not (str/blank? description))
                   (not (str/blank? body)))
      (throw (ex-info "Invalid proposed SKILL.md"
                      {:type :invalid-skill-proposal
                       :name name
                       :description-present? (not (str/blank? description))})))
    {:name name :description description :body body}))

(def ^:private skill-write-lock (Object.))

(defn- publish! [^java.io.File path content new?]
  (let [target (.toPath path)
        parent (.getParent target)
        attrs (make-array java.nio.file.attribute.FileAttribute 0)]
    (Files/createDirectories parent attrs)
    (let [temp (Files/createTempFile parent ".skill-" ".md" attrs)]
      (try
        (spit (.toFile temp) content :encoding "UTF-8")
        (if new?
          (Files/createLink target temp)
          (Files/move temp target
                      (into-array java.nio.file.CopyOption
                                  [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING])))
        (finally (Files/deleteIfExists temp))))))

(defn install-proposed-skill!
  "Publish a reviewed skill atomically in the writable filesystem root."
  [registry content]
  (locking skill-write-lock
    (let [{:keys [name]} (validate-proposed-skill! content)
          root (some-> (:write-dir registry) io/file .getCanonicalFile)]
      (when-not root
        (throw (ex-info "No writable skill directory" {:type :invalid-skill-proposal :name name})))
      (when (get (skill-map registry) name)
        (throw (ex-info "Skill already exists; propose an update instead" {:type :skill-exists :name name})))
      (let [dir (io/file root name)
            file (io/file dir "SKILL.md")]
        (when (or (Files/isSymbolicLink (.toPath dir))
                  (Files/isSymbolicLink (.toPath file)))
          (throw (ex-info "Skill target must not be a symbolic link" {:type :invalid-skill-proposal :name name})))
        (try
          (publish! file content true)
          (catch java.nio.file.FileAlreadyExistsException _
            (throw (ex-info "Skill target already exists" {:type :skill-exists :name name}))))
        (some-> (:cache registry) (reset! nil))
        (load-source file :filesystem)))))

(defn update-proposed-skill!
  "Atomically replace one reviewed filesystem skill at the recorded revision."
  ([registry skill-name expected-revision content]
   (update-proposed-skill! registry skill-name nil expected-revision content))
  ([registry skill-name expected-path expected-revision content]
   (locking skill-write-lock
     (let [{proposed-name :name} (validate-proposed-skill! content)
           skill (get (skill-map registry) skill-name)]
       (when-not skill
         (throw (ex-info "Skill not found" {:type :not-found :skill-name skill-name})))
       (when-not (= skill-name proposed-name)
         (throw (ex-info "Skill update cannot rename a skill"
                         {:type :skill-rename-not-supported :skill-name skill-name :proposed-name proposed-name})))
       (let [file (io/file (:path skill))
             canonical (.getCanonicalPath file)
             actual (content-revision (slurp file :encoding "UTF-8"))]
         (when (or (not= :filesystem (:source skill))
                   (not= canonical (.getAbsolutePath file))
                   (and expected-path (not= canonical (.getCanonicalPath (io/file expected-path)))))
           (throw (ex-info "Skill source changed after proposal creation"
                           {:type :stale-skill-source :skill-name skill-name})))
         (when-not (= expected-revision actual)
           (throw (ex-info "Skill changed after proposal creation"
                           {:type :stale-skill-revision :skill-name skill-name
                            :expected-revision expected-revision :actual-revision actual})))
         (publish! file content false)
         (some-> (:cache registry) (reset! nil))
         (load-source file :filesystem))))))

(defn uninstall-proposed-skill! [registry path]
  (let [file (io/file path)
        dir (.getParentFile file)]
    (when (.isFile file) (io/delete-file file true))
    (when (and dir (.isDirectory dir) (empty? (seq (.listFiles dir))))
      (io/delete-file dir true))
    (some-> (:cache registry) (reset! nil))))

(defn- scan-skills [registry]
  (->> (concat (mapcat #(load-skills-from-dir % :filesystem) (:dirs registry))
               (keep (fn [{:keys [skill-path id version]}]
                       (when-let [skill (load-source (io/file skill-path) :bundle)]
                         (assoc skill :bundle-id id :bundle-version version)))
                     (:bundle-sources registry)))
       (sort-by :name)
       vec))

(defn list-skills
  [registry]
  (if-let [cache (:cache registry)]
    (let [fingerprint (registry-fingerprint registry)
          cached @cache]
      (if (and cached (= fingerprint (:fingerprint cached)))
        (:skills cached)
        (let [skills (scan-skills registry)]
          ;; Concurrent rescans may race; the single atomic reset! keeps the
          ;; cache consistent (last writer wins) without locking.
          (reset! cache {:fingerprint fingerprint :skills skills})
          skills)))
    (scan-skills registry)))

(defn- dedupe-by-name [skills]
  (->> skills
       (reduce (fn [{:keys [seen out] :as acc} skill]
                 (let [name (:name skill)]
                   (if (contains? seen name)
                     acc
                     {:seen (conj seen name)
                      :out (conj out skill)})))
               {:seen #{} :out []})
       :out))

(defn skill-catalog
  [registry]
  (->> (list-skills registry)
       dedupe-by-name
       (mapv #(select-keys % [:name :description :path :base-dir :source :revision :manual-only?]))))

(defn skill-map
  [registry]
  (into {}
        (map (juxt :name identity))
        (dedupe-by-name (list-skills registry))))

(defn model-catalog [registry]
  (filterv (complement :manual-only?) (skill-catalog registry)))

(defn read-skill [registry name]
  (when-let [{:keys [path source]} (get (skill-map registry) name)]
    (let [fresh (load-source (io/file path) source)]
      (when (= name (:name fresh)) fresh))))

(defn filter-catalog
  [catalog prefix]
  (let [prefix* (str/lower-case (str/trim (or prefix "")))]
    (if (str/blank? prefix*)
      (vec catalog)
      (filterv #(str/starts-with? (str/lower-case (:name %)) prefix*) catalog))))

(defn paginate
  [items {:keys [page page-size]}]
  (let [page* (max 1 (long (or page 1)))
        page-size* (min max-page-size
                        (max 1 (long (or page-size default-page-size))))
        total (count items)
        start (* (dec page*) page-size*)
        page-items (if (>= start total)
                     []
                     (subvec (vec items) start (min total (+ start page-size*))))]
    {:items page-items
     :total total
     :has-more (< (+ start page-size*) total)
     :page page*
     :page-size page-size*}))

(defn slash-commands-page
  [registry {:keys [prefix page page-size]}]
  (let [filtered (filter-catalog (skill-catalog registry) prefix)]
    (paginate filtered {:page page :page-size page-size})))

(def ^:private slash-token-re
  #"(^|[\t ])\/([A-Za-z0-9][A-Za-z0-9_-]*)(?=$|[\t ,:;!?)]|\.(?=$|\s))")

(def ^:private skill-link-re
  #"\[\/([A-Za-z0-9][A-Za-z0-9_-]*)\]\((?:iris|coddy)-skill:([A-Za-z0-9][A-Za-z0-9_-]*)\)")

(defn parse-invoked-skill-names
  [text]
  (let [seen (atom #{})
        add! (fn [acc name]
               (if (or (str/blank? name) (contains? @seen name))
                 acc
                 (do (swap! seen conj name)
                     (conj acc name))))]
    (loop [lines (str/split-lines (or text ""))
           in-fence? false
           acc []]
      (if-let [line (first lines)]
        (let [trimmed-leading (str/triml line)
              fence? (str/starts-with? (str/trim trimmed-leading) "```")]
          (cond
            fence?
            (recur (rest lines) (not in-fence?) acc)

            (or in-fence? (str/starts-with? trimmed-leading ">"))
            (recur (rest lines) in-fence? acc)

            :else
            (let [line (str/replace line #"`+[^`]*`+" " ")
                  acc* (reduce (fn [acc [_ label href]]
                                 (if (= label href) (add! acc label) acc))
                               acc
                               (re-seq skill-link-re line))
                  scratch (str/replace line skill-link-re " ")
                  acc** (reduce (fn [acc [_ _ name]]
                                  (add! acc name))
                                acc*
                                (re-seq slash-token-re scratch))]
              (recur (rest lines) in-fence? acc**))))
        acc))))

(defn invoked-skills
  [registry text]
  (into [] (keep #(read-skill registry %)) (parse-invoked-skill-names text)))

(defn invoked-skills-section
  [registry text]
  (let [skills (invoked-skills registry text)]
    (when (seq skills)
      (str "## User-invoked slash skill instructions\n\n"
           (str/join "\n\n"
                     (map (fn [{:keys [name body base-dir revision]}]
                            (str "### /" name "\nRevision: " revision
                                 "\nBase directory: " base-dir "\n\n" (str/trim body)))
                          skills))))))

(defn registry-health
  [registry]
  (let [skills (list-skills registry)]
    {:healthy true
     :count (count skills)
     :dirs (vec (:dirs registry))}))
