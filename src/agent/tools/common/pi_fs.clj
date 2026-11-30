(ns agent.tools.common.pi-fs
  "Bounded model-facing tools for an assigned filesystem workspace."
  (:require
   [agent.tools.common.fs :as fs]
   [agent.tools.core :as tools]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   [java.io BufferedInputStream BufferedReader ByteArrayInputStream ByteArrayOutputStream
    IOException InputStream InputStreamReader]
   [java.nio ByteBuffer CharBuffer]
   [java.nio.charset StandardCharsets]
   [java.nio.file AtomicMoveNotSupportedException CopyOption Files NoSuchFileException Path
    StandardCopyOption]
   [java.nio.file.attribute FileAttribute PosixFileAttributeView]
   [java.security MessageDigest]
   [java.util Base64 HexFormat Locale]
   [java.util.concurrent TimeUnit]))

(def ^:private preview-bytes (* 50 1024))
(def ^:private preview-lines 2000)
(def ^:private utf8 StandardCharsets/UTF_8)

(defn- as-bytes [^String text] (.getBytes text utf8))
(defn- byte-count [text] (alength (as-bytes text)))
(defn- from-bytes [^bytes data] (String. data utf8))

(defn- check-interrupt! []
  (when (.isInterrupted (Thread/currentThread))
    (throw (InterruptedException. "Filesystem operation interrupted"))))

(defn- open-file ^BufferedInputStream [{:keys [nio-path]}]
  (BufferedInputStream. (Files/newInputStream nio-path (fs/nofollow-open-options))))

(defn- read-until!
  "Read one delimited record, keeping a bounded byte slice of it."
  [^InputStream in delimiter skip keep]
  (let [buffer (ByteArrayOutputStream.)]
    (loop [size 0 previous -1]
      (when (zero? (bit-and size 16383)) (check-interrupt!))
      (let [byte (.read in)]
        (cond
          (= byte delimiter)
          {:size (if (and (= delimiter 10) (= previous 13)) (dec size) size)
           :bytes (.toByteArray buffer)}

          (= byte -1)
          (when (pos? size) {:size size :bytes (.toByteArray buffer)})

          :else
          (do
            (when (and (>= size skip) (< (- size skip) keep))
              (.write buffer byte))
            (recur (inc size) byte)))))))

(defn- utf8-boundary [^bytes bytes limit]
  (loop [end (min (alength bytes) limit)]
    (if (and (pos? end) (< end (alength bytes))
             (= 128 (bit-and 192 (aget bytes end))))
      (recur (dec end))
      end)))

(defn- text-page [^BufferedInputStream in offset limit byte-offset]
  (loop [line 1 shown [] bytes 0]
    (let [selected? (>= line offset)
          skip (if (= line offset) byte-offset 0)
          row (read-until! in 10 skip (if selected? (+ preview-bytes 4) 0))]
      (cond
        (nil? row)
        (do
          (when (and (< line offset) (> offset 1))
            (throw (tools/validation-error "offset is beyond the end of the file"
                                           {:offset offset :last-line (dec line)})))
          {:content (str/join "\n" shown)
           :span (when (seq shown) {:start offset :end (dec line)})})

        (not selected?) (recur (inc line) shown bytes)

        (and (= line offset) (pos? skip) (>= skip (:size row)))
        (throw (tools/validation-error "byteOffset is beyond the end of the line"
                                       {:offset offset :byteOffset skip}))

        (and (= line offset) (pos? skip) (= 128 (bit-and 192 (aget ^bytes (:bytes row) 0))))
        (throw (tools/validation-error "byteOffset must start at a UTF-8 character"
                                       {:offset offset :byteOffset skip}))

        (>= (count shown) limit)
        {:content (str/join "\n" shown) :span {:start offset :end (dec line)}
         :truncation-reason (if (= limit preview-lines) :line-cap :limit) :next-offset line}

        (> (+ bytes (- (:size row) skip) (if (seq shown) 1 0)) preview-bytes)
        (if (seq shown)
          {:content (str/join "\n" shown) :span {:start offset :end (dec line)}
           :truncation-reason :byte-cap :next-offset line}
          (let [^bytes row-bytes (:bytes row)
                end (utf8-boundary row-bytes preview-bytes)]
            {:content (String. row-bytes 0 end utf8) :span {:start line :end line}
             :truncation-reason :oversized-line :next-offset line
             :next-byte-offset (+ skip end)}))

        :else
        (let [size (- (:size row) skip)]
          (recur (inc line)
                 (conj shown (String. ^bytes (:bytes row) 0 size utf8))
                 (+ bytes size (if (seq shown) 1 0))))))))

(defn- sha256 [^bytes bytes]
  (.formatHex (HexFormat/of) (.digest (MessageDigest/getInstance "SHA-256") bytes)))

(defn- starts-with-bytes? [^bytes bytes offset signature]
  (and (<= (+ offset (count signature)) (alength bytes))
       (every? (fn [[i byte]] (= byte (bit-and 255 (aget bytes (+ offset i)))))
               (map-indexed vector signature))))

(defn- image-mime [^bytes bytes]
  (cond
    (starts-with-bytes? bytes 0 [137 80 78 71 13 10 26 10]) "image/png"
    (starts-with-bytes? bytes 0 [255 216 255]) "image/jpeg"
    (or (starts-with-bytes? bytes 0 [71 73 70 56 55 97])
        (starts-with-bytes? bytes 0 [71 73 70 56 57 97])) "image/gif"
    (and (starts-with-bytes? bytes 0 [82 73 70 70])
         (starts-with-bytes? bytes 8 [87 69 66 80])) "image/webp"
    (starts-with-bytes? bytes 0 [66 77]) "image/bmp"))

(defn- text-bytes? [^bytes bytes complete?]
  (and (not-any? zero? bytes)
       (let [decoder (.newDecoder utf8)
             result (.decode decoder (ByteBuffer/wrap bytes)
                             (CharBuffer/allocate (alength bytes)) complete?)]
         (not (.isError result)))))

(defn- opaque-file? [bytes mime]
  (or (and mime (re-find #"^(?:audio/|video/|image/(?!svg)|application/(?:pdf|zip|gzip|x-tar|x-executable))" mime))
      (starts-with-bytes? bytes 0 [37 80 68 70 45])))

(defn- opaque-result [path size mime]
  {:path path :size-bytes size :kind :opaque :media-type mime
   :result-text (str "Opaque file " path " (" size " bytes, " mime ").")})

(defn- page-result [path offset byte-offset page revision]
  (let [{:keys [content span next-offset next-byte-offset truncation-reason]} page]
    (cond-> (assoc page :path path :kind :text :offset offset
                   :truncated (boolean truncation-reason)
                   :result-text
                   (str content
                        (when revision (str "\n\n[Revision " revision "]"))
                        (when truncation-reason
                          (str "\n\n[Showing lines " (:start span) "-" (:end span)
                               (when (pos? byte-offset) (str ", starting at byteOffset=" byte-offset))
                               ". " (name truncation-reason)
                               ". Continue with offset=" next-offset
                               (when next-byte-offset (str " and byteOffset=" next-byte-offset)) ".]"))))
      revision (assoc :revision revision))))

(defn- read-page! [{:keys [path nio-path] :as info} input max-read-bytes]
  (let [size (.size (fs/regular-file-attrs! info))
        {:keys [offset limit byteOffset] :or {offset 1 limit preview-lines byteOffset 0}} input
        limit (min limit preview-lines)]
    (with-open [in (open-file info)]
      (.mark in 8193)
      (let [sample (.readNBytes in 8192)
            image (image-mime sample)
            mime (or image (Files/probeContentType nio-path))]
        (.reset in)
        (cond
          (and image (not= image "image/bmp") (<= size max-read-bytes))
          (let [bytes (.readNBytes in (inc (int max-read-bytes)))]
            (if (> (alength bytes) max-read-bytes)
              (opaque-result path (alength bytes) image)
              {:path path :size-bytes (alength bytes) :kind :image :media-type image
               :result-text (str "Read image " path " (" image ").")
               :content-blocks [{:type :image
                                 :filename (str (.getFileName ^Path nio-path))
                                 :source {:type :base64 :media-type image
                                          :value (.encodeToString (Base64/getEncoder) bytes)}}]}))

          (or (opaque-file? sample mime) (not (text-bytes? sample (<= size 8192))))
          (opaque-result path size (or mime "application/octet-stream"))

          (<= size max-read-bytes)
          (let [bytes (.readNBytes in (inc (int max-read-bytes)))]
            (if (> (alength bytes) max-read-bytes)
              (with-open [fresh (open-file info)]
                (page-result path offset byteOffset (text-page fresh offset limit byteOffset) nil))
              (if (text-bytes? bytes true)
                (with-open [body (BufferedInputStream. (ByteArrayInputStream. bytes))]
                  (page-result path offset byteOffset (text-page body offset limit byteOffset) (sha256 bytes)))
                (opaque-result path (alength bytes) "application/octet-stream"))))

          :else
          (page-result path offset byteOffset (text-page in offset limit byteOffset) nil))))))

(def ^:private no-attrs (make-array FileAttribute 0))

(defn- read-edit-bytes! [{:keys [path] :as info} max-bytes]
  (let [too-large #(tools/tool-error :file-too-large "File exceeds the edit size limit"
                                      {:path path :max-write-bytes max-bytes})]
    (when (> (.size (fs/regular-file-attrs! info)) max-bytes)
      (throw (too-large)))
    (with-open [in (open-file info)]
      (let [bytes (.readNBytes in (inc (int max-bytes)))]
        (when (> (alength bytes) max-bytes) (throw (too-large)))
        bytes))))

(defn- write-bytes! [{:keys [nio-path path] :as info} ^bytes bytes create-parent? check-revision!]
  (fs/ensure-no-symlink-segments! info)
  (check-interrupt!)
  (let [^Path target nio-path
        parent (.getParent target)
        exists (Files/exists target (fs/nofollow-link-options))]
    (when exists
      (fs/regular-file-attrs! info)
      (when-not (Files/isWritable target)
        (throw (tools/tool-error :permission-denied "File is not writable" {:path path}))))
    (when create-parent? (Files/createDirectories parent no-attrs))
    (let [temp (Files/createTempFile parent ".iris-" ".tmp" no-attrs)]
      (try
        (Files/write temp bytes (fs/nofollow-open-options))
        (let [view (when exists
                     (Files/getFileAttributeView target PosixFileAttributeView (fs/nofollow-link-options)))
              attrs (when view (.readAttributes ^PosixFileAttributeView view))
              temp-view (when attrs
                          (Files/getFileAttributeView temp PosixFileAttributeView (fs/nofollow-link-options)))
              attrs-preserved? (when attrs
                                 (try
                                   (let [temp-attrs (.readAttributes ^PosixFileAttributeView temp-view)]
                                     (when-not (= (.owner attrs) (.owner temp-attrs))
                                       (.setOwner ^PosixFileAttributeView temp-view (.owner attrs)))
                                     (when-not (= (.group attrs) (.group temp-attrs))
                                       (.setGroup ^PosixFileAttributeView temp-view (.group attrs)))
                                     true)
                                   (catch IOException _ false)))]
          (when attrs (Files/setPosixFilePermissions temp (.permissions attrs)))
          (fs/ensure-no-symlink-segments! info)
          (when check-revision! (check-revision!))
          (check-interrupt!)
          (let [atomic? (try
                          (Files/move temp target (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING
                                                                          StandardCopyOption/ATOMIC_MOVE]))
                          true
                          (catch AtomicMoveNotSupportedException _
                            (Files/move temp target (into-array CopyOption [StandardCopyOption/REPLACE_EXISTING]))
                            false))]
            {:atomic atomic?
             :created (not exists)
             :metadata (when exists {:posix-permissions (boolean attrs)
                                     :owner-and-group (boolean attrs-preserved?)
                                     :acl-and-xattrs false})}))
        (finally (Files/deleteIfExists temp))))))

(defn- checked-write-bytes [content path max-bytes]
  (let [bytes (as-bytes content)]
    (when (> (alength bytes) max-bytes)
      (throw (tools/tool-error :file-too-large "Content exceeds max-write-bytes"
                               {:path path :size (alength bytes) :max-write-bytes max-bytes})))
    bytes))

(defn- normalize-eol [text]
  (str/replace text #"\r\n|\r" "\n"))

(defn- line-starts [text]
  (int-array (into [0] (keep-indexed (fn [i c] (when (= c \newline) (inc i)))) text)))

(defn- line-number [^ints starts offset]
  (let [idx (java.util.Arrays/binarySearch starts (int offset))]
    (if (neg? idx) (- (inc idx)) (inc idx))))

(defn- replacement-ranges [^String text edits]
  (let [starts (line-starts text)
        ranges (->> edits
                    (map-indexed
                     (fn [i {:keys [oldText newText]}]
                       (let [old (normalize-eol oldText)
                             start (.indexOf text old)]
                         (when (= -1 start)
                           (throw (tools/tool-error :not-found "oldText not found. Read the current file and copy the exact text." {:edit i})))
                         (let [other (.indexOf text old (inc start))]
                           (when (not= -1 other)
                             (let [lines (mapv (partial line-number starts) [start other])]
                               (throw (tools/tool-error :ambiguous-replace
                                                        (str "oldText matches at lines " (str/join ", " lines)
                                                             ". Include more surrounding text.")
                                                        {:edit i :lines lines})))))
                         {:edit i :start start :end (+ start (count old)) :new (normalize-eol newText)
                          :old old})))
                    (sort-by :start)
                    vec)]
    (doseq [[left right] (partition 2 1 ranges)]
      (when (> (:end left) (:start right))
        (throw (tools/tool-error :overlapping-edits "Edit ranges overlap"
                                 {:edits [(:edit left) (:edit right)]}))))
    ranges))

(defn- bounded-prefix [text limit]
  (let [bytes (as-bytes text)
        end (utf8-boundary bytes limit)]
    (String. bytes 0 end utf8)))

(defn- apply-edits [^String original ranges]
  (let [crlfs (int-array (map-indexed (fn [i match] (- match i))
                                    (keep-indexed (fn [i c]
                                                    (when (and (= c \return)
                                                               (< (inc i) (count original))
                                                               (= \newline (.charAt original (inc i))))
                                                      i))
                                                  original)))
        original-index (fn [i]
                         (let [idx (java.util.Arrays/binarySearch crlfs (int i))]
                           (+ i (if (neg? idx) (- (inc idx)) idx))))
        ending-pattern #"\r\n|\r|\n"
        default-ending (or (re-find ending-pattern original) "\n")
        buffer (StringBuilder.)
        append! (fn [^String part]
                  (when (and (pos? (.length buffer)) (str/starts-with? part "\n")
                             (= \return (.charAt buffer (dec (.length buffer)))))
                    (.append buffer "\n"))
                  (.append buffer part))]
    (loop [cursor 0 remaining ranges]
      (if-let [{:keys [start end new]} (first remaining)]
        (let [left (original-index start)
              right (original-index end)
              line-end (.matcher ending-pattern original)
              eol (if (.find line-end left) (.group line-end) default-ending)]
          (append! (subs original cursor left))
          (append! (str/replace new "\n" eol))
          (recur right (next remaining)))
        (do
          (append! (subs original cursor))
          (.toString buffer))))))

(defn- line-slice [text]
  (if (empty? text)
    []
    (cond-> (str/split text #"\n" -1)
      (str/ends-with? text "\n") pop)))

(defn- diff-side [prefix text lines]
  (cond-> (mapv #(str prefix %) lines)
    (and (seq lines) (not (str/ends-with? text "\n")))
    (conj "\\ No newline at end of file")))

(defn- edit-preview [path text ranges]
  (let [starts (line-starts text)
        changed (mapv (fn [{:keys [start end]}]
                        {:start (line-number starts start) :end (line-number starts end)})
                      ranges)
        groups (reduce (fn [groups [range {:keys [start end]}]]
                         (let [group (peek groups)]
                           (if (and group (<= start (:end group)))
                             (conj (pop groups) (-> group (assoc :end end) (update :ranges conj range)))
                             (conj groups {:start start :end end :ranges [range]}))))
                       [] (map vector ranges changed))
        {:keys [hunks]}
        (reduce (fn [{:keys [delta hunks]} {:keys [start end ranges]}]
                  (let [left (aget starts (dec start))
                        right (if (< end (alength starts)) (aget starts end) (count text))
                        before (subs text left right)
                        after (apply-edits before (mapv #(-> % (update :start - left) (update :end - left)) ranges))
                        old-lines (line-slice before)
                        new-lines (line-slice after)
                        new-start (+ start delta (if (seq new-lines) 0 -1))
                        hunk (into [(str "@@ -" start "," (count old-lines)
                                         " +" new-start "," (count new-lines) " @@")]
                                   (concat (diff-side "-" before old-lines)
                                           (diff-side "+" after new-lines)))]
                    {:delta (+ delta (- (count new-lines) (count old-lines)))
                     :hunks (into hunks hunk)}))
                {:delta 0 :hunks [(str "--- " path) (str "+++ " path)]}
                groups)
        diff (str (str/join "\n" hunks) "\n")
        preview (bounded-prefix diff 8192)]
    {:affected-lines changed :first-changed-line (:start (first changed))
     :diff preview :diff-truncated (not= diff preview)}))

(defn- write-result [path verb state revision]
  (let [{:keys [created atomic metadata]} state]
    {:path path :revision revision :created created :atomic atomic :metadata metadata
     :result-text (str verb " " path ".\nRevision " revision
                       (when-not atomic "\nAtomic replacement unavailable.")
                       (when metadata
                         (str "\nPOSIX permissions " (if (:posix-permissions metadata) "preserved" "unavailable")
                              ". Owner/group " (if (:owner-and-group metadata) "preserved" "unavailable")
                              ". ACLs and extended attributes are outside the preservation scope.")))}))

(defn- write! [{:keys [path] :as info} content max-bytes]
  (let [bytes (checked-write-bytes content path max-bytes)]
    (fs/with-mutation-guard path
      #(let [state (write-bytes! info bytes true nil)]
         (assoc (write-result path (if (:created state) "Created" "Replaced") state (sha256 bytes))
                :written true :size-bytes (alength bytes))))))

(defn- edit! [{:keys [path] :as info} {:keys [edits expectedRevision]} max-bytes]
  (fs/with-mutation-guard path
    (fn []
      (let [bytes (read-edit-bytes! info max-bytes)
            revision (sha256 bytes)
            stale! #(throw (tools/tool-error :stale-revision "File revision changed. Read it again before editing."
                                            {:path path :expected-revision (or expectedRevision revision)}))]
        (when (and expectedRevision (not= revision expectedRevision)) (stale!))
        (when-not (text-bytes? bytes true)
          (throw (tools/tool-error :unsupported-file "File is not UTF-8 text" {:path path})))
        (let [raw (from-bytes bytes)
              bom? (str/starts-with? raw "\uFEFF")
              original (if bom? (subs raw 1) raw)
              normalized (normalize-eol original)
              ranges (replacement-ranges normalized edits)
              final-content (str (when bom? "\uFEFF") (apply-edits original ranges))
              updated (checked-write-bytes final-content path max-bytes)
              preview (edit-preview path normalized ranges)]
          (when (= raw final-content)
            (throw (tools/tool-error :unchanged-file "No changes to apply" {:path path})))
          (let [state (write-bytes! info updated false
                                    #(when (not= revision (sha256 (read-edit-bytes! info max-bytes)))
                                       (stale!)))
                result (write-result path (str "Edited " (count edits) " block(s) in") state (sha256 updated))]
            (-> (merge result preview {:edited true})
                (update :result-text str "\n" (:diff preview)
                        (when (:diff-truncated preview) "\n[Diff truncated]")))))))))

(defn- start-command! [programs args ^Path cwd]
  (loop [[program & alternatives] programs]
    (let [builder (doto (ProcessBuilder. ^java.util.List (into [program] args))
                    (.directory (.toFile cwd)))
          process (try
                    (.start builder)
                    (catch IOException _ nil))]
      (cond
        process process
        (seq alternatives) (recur alternatives)
        :else (throw (tools/tool-error :tool-unavailable
                                       (str (str/join " or " programs) " is required")
                                       {:programs programs}))))))

(defn- consume-command!
  "Consume a bounded native search, stopping the child on limit, timeout or cancellation."
  [programs args cwd timeout-ms consume!]
  (let [process (start-command! programs args cwd)
        stderr (future
                 (with-open [in (.getErrorStream process)]
                   (let [prefix (.readNBytes in 8192)]
                     (.transferTo in (java.io.OutputStream/nullOutputStream))
                     (from-bytes prefix))))
        reader (future
                 (with-open [in (BufferedInputStream. (.getInputStream process))]
                   (consume! in)))]
    (try
      (.close (.getOutputStream process))
      (let [outcome (deref reader timeout-ms ::timeout)]
        (cond
          (= outcome ::timeout) :timeout
          (= outcome :stopped) nil
          (not (.waitFor process 1000 TimeUnit/MILLISECONDS)) :timeout
          (#{0 1} (.exitValue process))
          (when (not-empty (deref stderr 1000 ""))
            :search-errors)
          :else
          (throw (tools/tool-error :search-failed
                                   (str (first programs) " failed: " (str/trim (deref stderr 1000 "")))
                                   {:exit (.exitValue process)}))))
      (finally
        (when (.isAlive process) (.destroyForcibly process))
        (future-cancel reader)
        (future-cancel stderr)))))

(defn- append-result-row [state key row line]
  (let [total (+ (:output-bytes state 0) (byte-count line) 1)]
    (if (> total preview-bytes)
      (assoc state :truncation-reason :byte-cap)
      (-> state
          (update key (fnil conj []) row)
          (update :preview (fnil conj []) line)
          (assoc :output-bytes total)))))

(defn- search-result [path state coverage]
  (let [{:keys [preview truncation-reason long-lines]} state]
    (-> state
        (dissoc :preview :output-bytes :stats :last-match :extra-match?)
        (assoc :path path :truncated (boolean truncation-reason)
               :coverage (assoc coverage :complete (not truncation-reason))
               :result-text
               (str (if (seq preview) (str/join "\n" preview) "(no results)")
                    (when truncation-reason
                      (str "\n\n[Partial search coverage: " (name truncation-reason) ".]"))
                    (when long-lines
                      "\n[Long lines shortened. Use read with the reported path and line.]"))))))

(defn- relative-result-path [^Path cwd path]
  (let [path (.toPath (io/file path))
        candidate (.normalize (.resolve cwd path))]
    (when (.startsWith candidate cwd)
      (let [relative (.relativize cwd candidate)]
        (str/replace (str relative) java.io.File/separator "/")))))

(defn- rg-text [{:keys [text bytes]}]
  (or text (when bytes (from-bytes (.decode (Base64/getDecoder) ^String bytes)))))

(defn- rg-row [cwd max-line-chars kind data]
  (let [file (some->> (:path data) rg-text (relative-result-path cwd))
        line (:line_number data)
        text (str/replace (or (rg-text (:lines data)) "") #"\r?\n$" "")
        code-points (.codePointCount text 0 (count text))
        shortened? (> code-points max-line-chars)]
    (when (and file line)
      {:path file :line line :match (= kind "match") :shortened shortened?
       :text (if shortened?
               (str (subs text 0 (.offsetByCodePoints text 0 max-line-chars)) " [truncated]")
               text)})))

(defn- grep-progress [state row limit context]
  (let [match? (:match row)
        capped? (>= (count (:matches state)) limit)
        last-match (:last-match state)
        last-context (+ (:line last-match 0) context)
        within? (and (= (:path row) (:path last-match)) (<= (:line row) last-context))
        extra-match? (or (:extra-match? state) (and capped? match?))]
    (if (and capped? (not within?))
      (cond-> state extra-match? (assoc :truncation-reason :match-limit))
      (let [{:keys [line path text shortened] :as row*} (assoc row :match (and match? (not capped?)))
            delimiter (if (:match row*) ":" "-")
            next-state (append-result-row state :lines row* (str path delimiter line delimiter " " text))
            result (cond-> next-state
                     shortened (assoc :long-lines true)
                     (and (:match row*) (not (:truncation-reason next-state)))
                     (-> (update :matches conj row*)
                         (assoc :last-match row*))
                     extra-match? (assoc :extra-match? true))]
        (if (and extra-match? (>= line last-context) (not (:truncation-reason result)))
          (assoc result :truncation-reason :match-limit)
          result)))))

(defn- grep! [{:keys [path nio-path] :as info}
              {:keys [pattern glob ignoreCase literal context limit] :or {context 0 limit 100}}
              {:keys [max-search-file-bytes max-search-results max-search-line-chars search-timeout-ms]}]
  (fs/ensure-no-symlink-segments! info)
  (let [directory? (Files/isDirectory nio-path (fs/nofollow-link-options))
        cwd (if directory? nio-path (.getParent ^Path nio-path))
        attrs (when-not directory? (fs/regular-file-attrs! info))
        file-limit (or max-search-file-bytes 1048576)
        match-limit (min limit max-search-results)
        glob (some-> glob (str/replace #"^(!?)(?:\./)+" "$1"))
        args (cond-> ["--no-config" "--json" "--line-number" "--color=never" "--hidden"
                     "--no-require-git" "--threads" "1" "--max-filesize" (str file-limit)]
               ignoreCase (conj "--ignore-case")
               literal (conj "--fixed-strings")
               (not (str/blank? glob)) (conj "--glob" glob)
               true (conj "--glob" "!**/.git/**")
               (pos? context) (conj "--context" (str context))
               true (conj "--" pattern (if directory? "." (str nio-path))))
        state (atom {:lines [] :matches []})
        outcome (if (and attrs (> (.size attrs) file-limit))
                  :file-size-cap
                  (consume-command!
                   ["rg"] args cwd search-timeout-ms
                   (fn [in]
                     (let [reader (BufferedReader. (InputStreamReader. in utf8))]
                       (loop []
                         (when-let [line (.readLine reader)]
                           (let [{kind :type data :data} (json/parse-string line true)]
                             (case kind
                               "summary" (swap! state assoc :stats (:stats data))
                               ("match" "context")
                               (when-let [row (rg-row cwd max-search-line-chars kind data)]
                                 (swap! state grep-progress row match-limit context))
                               nil))
                           (if (:truncation-reason @state) :stopped (recur))))))))
        final (cond-> @state
                outcome (assoc :truncation-reason outcome)
                (and (nil? outcome) (:extra-match? @state) (nil? (:truncation-reason @state)))
                (assoc :truncation-reason :match-limit))]
    (assoc (search-result path final
                          {:searched-files (get-in final [:stats :searches])
                           :searched-bytes (get-in final [:stats :bytes_searched])
                           :max-file-bytes file-limit
                           :ignores :project
                           :binary-files :skipped})
           :pattern pattern)))

(defn- directory! [{:keys [path nio-path] :as info}]
  (fs/ensure-no-symlink-segments! info)
  (when-not (Files/isDirectory nio-path (fs/nofollow-link-options))
    (throw (tools/tool-error :not-directory "Path is not a directory" {:path path}))))

(defn- lower-case [^String text]
  (.toLowerCase text Locale/ROOT))

(defn- find! [{:keys [path nio-path] :as info} {:keys [pattern limit] :or {limit 1000}} timeout-ms]
  (directory! info)
  (let [limit (min limit 1000)
        pattern (str/replace pattern #"^(?:\./)+" "")
        path-pattern? (str/includes? pattern "/")
        absolute? (.isAbsolute (io/file pattern))
        escaped-root (str/replace path #"[\\*?\[\]{}]" #(str "\\" %))
        native-pattern (if (and path-pattern? (not absolute?)) (str escaped-root "/" pattern) pattern)
        args (cond-> ["--glob" "--color=never" "--hidden" "--print0" "--absolute-path"
                     "--no-require-git" "--exclude" ".git" "--threads" "1" "--show-errors"
                     "--max-results" (str (inc limit))]
               path-pattern? (conj "--full-path"
                                   (if (= pattern (lower-case pattern)) "--ignore-case" "--case-sensitive"))
               true (conj "--" native-pattern path))
        state (atom {:paths []})
        outcome (consume-command!
                 ["fd" "fdfind"] args nio-path timeout-ms
                 (fn [in]
                   (loop []
                     (when-let [{:keys [size bytes]} (read-until! in 0 0 preview-bytes)]
                       (if (>= (count (:paths @state)) limit)
                         (swap! state assoc :truncation-reason :result-limit)
                         (if (> size preview-bytes)
                           (swap! state assoc :truncation-reason :byte-cap)
                           (when-let [relative (relative-result-path nio-path (from-bytes bytes))]
                             (swap! state append-result-row :paths relative relative))))
                       (if (:truncation-reason @state) :stopped (recur))))))]
    (search-result path (cond-> @state outcome (assoc :truncation-reason outcome))
                   {:ignores :project :result-limit limit})))

(defn- ls! [{:keys [path nio-path] :as info} {:keys [limit] :or {limit 500}}]
  (directory! info)
  (let [limit (min limit 500)
        {:keys [total entries]}
        (with-open [stream (Files/newDirectoryStream nio-path)]
          (reduce (fn [{:keys [total entries]} ^Path entry]
                    (check-interrupt!)
                    (let [label (str (.getFileName entry)
                                     (when (Files/isDirectory entry (fs/nofollow-link-options)) "/"))
                          entries (conj entries [(lower-case label) label])]
                      {:total (inc total)
                       :entries (if (> (count entries) limit) (disj entries (last entries)) entries)}))
                  {:total 0 :entries (sorted-set)}
                  stream))
        state (reduce (fn [state [_ label]]
                        (let [next-state (append-result-row state :entries label label)]
                          (if (:truncation-reason next-state) (reduced next-state) next-state)))
                      {:entries []} entries)
        state (cond-> state
                (and (nil? (:truncation-reason state)) (> total limit))
                (assoc :truncation-reason :entry-limit))]
    (search-result path state {:total-entries total :entry-limit limit})))

(def ^:private positive-int [:int {:min 1}])
(def ^:private path-required [:path :string])
(def ^:private path-optional [:path {:optional true} :string])
(def ^:private limit-optional [:limit {:optional true} positive-int])

(defn- coerce-edit-input [input]
  (if-not (map? input)
    input
    (update input :edits
            (fn [edits]
              (let [parsed (if (string? edits)
                             (try (json/parse-string-strict edits true)
                                  (catch Exception _ edits))
                             edits)]
                (if (map? parsed) [parsed] parsed))))))

(defn- filesystem-tool [name description argv operation timeout-ms execute!]
  (let [read? (= :read operation)]
    (tools/create-tool
     {:description
      (tools/create-tool-description
       name description
       :category :system
       :input-schema (into [:map {:closed true}] argv)
       :required-permissions #{(if read? :filesystem-read :filesystem-write)}
       :sensitive (not read?)
       :approval-sensitive? false
       :operation operation
       :parallel-safe? read?
       :timeout-ms timeout-ms)
      :recovery-fn (when read? (constantly {:strategy :repeat-read :contract "workspace-read/v1"}))
      :coerce-fn (when (= name :edit) coerce-edit-input)
      :execute-fn (fn [input context]
                    (try
                      (execute! input context)
                      (catch NoSuchFileException e
                        (throw (tools/tool-error :not-found "File not found" {:path (.getFile e)})))))})))

(defn create-pi-tools [opts]
  (let [{:keys [max-read-bytes max-write-bytes search-timeout-ms] :as config}
        (merge {:max-read-bytes 1048576 :max-write-bytes 1048576
                :max-search-file-bytes 1048576 :max-search-results 200
                :max-search-line-chars 500 :search-timeout-ms 5000}
               opts)
        roots (fs/configured-roots opts)
        info (fn [input context]
               (fs/workspace-path! roots (get input :path ".") context (:working-dir config)))]
    [(filesystem-tool :read "Read text by 1-based lines, or open an image. Continue at the returned offset."
                      [path-required [:offset {:optional true} positive-int] limit-optional
                       [:byteOffset {:optional true} [:int {:min 0}]]]
                      :read 30000
                      (fn [input context] (read-page! (info input context) input max-read-bytes)))
     (filesystem-tool :edit "Replace unique, nonoverlapping text blocks in a single file."
                      [path-required
                       [:edits [:vector {:min 1}
                                [:map {:closed true} [:oldText [:string {:min 1}]] [:newText :string]]]]
                       [:expectedRevision {:optional true} :string]]
                      :act 30000
                      (fn [input context] (edit! (info input context) input max-write-bytes)))
     (filesystem-tool :write "Create or replace a file with the supplied content."
                      [path-required [:content :string]]
                      :act 30000
                      (fn [input context] (write! (info input context) (:content input) max-write-bytes)))
     (filesystem-tool :grep "Search file contents with a regex or literal, respecting project ignores."
                      [[:pattern :string] path-optional [:glob {:optional true} :string]
                       [:ignoreCase {:optional true} :boolean] [:literal {:optional true} :boolean]
                       [:context {:optional true} [:int {:min 0 :max 100}]] limit-optional]
                      :read (+ search-timeout-ms 3000)
                      (fn [input context] (grep! (info input context) input config)))
     (filesystem-tool :find "Find relative paths by glob, respecting project ignores."
                      [[:pattern [:string {:min 1}]] path-optional limit-optional]
                      :read (+ search-timeout-ms 3000)
                      (fn [input context] (find! (info input context) input search-timeout-ms)))
     (filesystem-tool :ls "List sorted directory entries, including dotfiles. Directories end in /."
                      [path-optional limit-optional] :read 30000
                      (fn [input context] (ls! (info input context) input)))]))
