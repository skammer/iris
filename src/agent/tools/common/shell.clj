(ns agent.tools.common.shell
  "Local shell execution tool with bounded working roots."
  (:require
   [agent.runtime.cancel :as cancel]
   [agent.tools.core :as tools]
   [agent.tools.shell-policy :as policy]
   [agent.tools.workspace-process :as workspace-process]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   (java.io ByteArrayOutputStream File)
   (java.lang ProcessHandle)
   (java.nio.charset StandardCharsets)
   (java.nio.file Files)
   (java.nio.file.attribute FileAttribute)
   (java.util.concurrent TimeUnit)
   (java.util.regex Pattern)))

(def default-rules policy/default-rules)

(defn- canonical-path [path]
  (.getCanonicalPath (io/file path)))

(defn- within-root? [roots path]
  (let [target (canonical-path path)]
    (some #(or (= target %)
               (str/starts-with? target (str % java.io.File/separator)))
          roots)))

(defn- resolve-working-dir! [roots path]
  (let [candidate (canonical-path path)]
    (when-not (within-root? roots candidate)
      (throw (tools/tool-error :path-not-allowed
                               "Working directory is outside allowed roots"
                               {:path candidate
                                :roots roots})))
    candidate))

(defn- split-command [command]
  (vec (remove str/blank? (str/split (str/trim (or command "")) #"\s+"))))

(defn- command-argv [command]
  ["/bin/bash" "-lc" command])

(defn- binary-basename [value]
  (.getName (io/file (or value ""))))

(defn- policy-argv [argv]
  (if (seq argv)
    (update argv 0 binary-basename)
    argv))

(def ^:private shell-wrapper-binaries #{"sh" "bash" "zsh" "dash"})
(def ^:private always-denied-binaries #{"dd" "mkfs" "fdisk" "mkswap"})

(defn- shell-script [args]
  (when (and (str/starts-with? (or (first args) "") "-")
             (str/includes? (first args) "c"))
    (second args)))

(defn- simple-shell-script? [script]
  (not (re-find #"[|&;<>()`$\n\r]" (or script ""))))

(defn- policy-command-argv [argv]
  (let [[binary & args] (policy-argv argv)
        script (when (contains? shell-wrapper-binaries binary)
                 (shell-script args))]
    (if (and script (simple-shell-script? script))
      (split-command script)
      argv)))

(defn- rm-recursive-force? [args]
  (let [options (filter #(str/starts-with? % "-") args)
        recursive? (some #(or (str/includes? % "r")
                              (str/includes? % "R")) options)
        force? (some #(str/includes? % "f") options)]
    (boolean (and recursive? force?))))

(defn- script-tokens [script]
  (->> (str/split (or script "") #"[^A-Za-z0-9_./=+-]+")
       (remove str/blank?)
       vec))

(defn- authoritative-script-deny [script argv]
  (let [tokens (script-tokens script)
        binaries (mapv binary-basename tokens)
        dangerous-binary (some #(when (contains? always-denied-binaries %) %) binaries)
        recursive-rm? (some (fn [[idx binary]]
                              (when (= "rm" binary)
                                (rm-recursive-force? (subvec tokens (inc idx)))))
                            (map-indexed vector binaries))]
    (when (or dangerous-binary recursive-rm?)
      {:decision :deny
       :reason "Command denied by authoritative shell safety rule"
       :details {:binary (or dangerous-binary "rm")
                 :argv argv}})))

(defn- authoritative-deny [argv]
  (let [[binary & args] (policy-argv argv)]
    (cond
      (nil? binary) nil

      (= "sudo" binary)
      (authoritative-deny (vec args))

      (and (contains? shell-wrapper-binaries binary)
           (shell-script args))
      (or (authoritative-script-deny (shell-script args) argv)
          (authoritative-deny (split-command (shell-script args))))

      (and (= "rm" binary)
           (rm-recursive-force? args))
      {:decision :deny
       :reason "Command denied by authoritative shell safety rule"
       :details {:binary binary
                 :argv argv}}

      (contains? always-denied-binaries binary)
      {:decision :deny
       :reason "Command denied by authoritative shell safety rule"
       :details {:binary binary
                 :argv argv}}

      :else nil)))

(defn- normalize-decision [decision]
  (cond
    (keyword? decision) decision
    (string? decision) (keyword (str/lower-case decision))
    :else decision))

(defn- legacy-policy-config? [config]
  (and (map? config)
       (or (contains? config :allowed-commands)
           (contains? config :blocked-commands)
           (contains? config :deny-by-default?))))

(defn- normalize-rule-pattern [rule]
  (let [pattern (or (:argv rule) (:pattern rule) (:command rule))]
    (cond
      (vector? pattern) (mapv str pattern)
      (string? pattern) (split-command pattern)
      :else [])))

(defn- normalize-rule [rule]
  (when (map? rule)
    {:argv (normalize-rule-pattern rule)
     :decision (normalize-decision (or (:decision rule) (:action rule)))}))

(defn- glob-token-matches? [pattern value]
  (if (= "*" pattern)
    true
    (let [pieces (str/split pattern #"\*" -1)
          regex (str "^" (str/join ".*" (map #(Pattern/quote %) pieces)) "$")]
      (boolean (re-matches (re-pattern regex) value)))))

(defn- argv-pattern-matches? [pattern argv]
  (letfn [(matches? [ps as]
            (cond
              (empty? ps) (empty? as)
              (= "**" (first ps)) (or (matches? (rest ps) as)
                                      (and (seq as) (matches? ps (rest as))))
              (empty? as) false
              (glob-token-matches? (first ps) (first as)) (matches? (rest ps) (rest as))
              :else false))]
    (matches? pattern argv)))

(defn- legacy-policy-decision [config argv]
  (let [allowed (set (:allowed-commands config))
        blocked (set (:blocked-commands config))
        binary (binary-basename (first argv))]
    (cond
      (contains? blocked binary) {:decision :deny
                                  :reason "Command is in shell blocklist"
                                  :details {:command binary
                                            :blocked-commands (vec (:blocked-commands config))}}
      (and (:deny-by-default? config)
           (not (contains? allowed binary))) {:decision :deny
                                              :reason "Command is not in shell allowlist"
                                              :details {:command binary
                                                        :allowed-commands (vec (:allowed-commands config))}}
      :else {:decision :allow})))

(defn- rule-policy-decision [config argv]
  (let [rules (keep normalize-rule (:rules config))
        argv* (policy-argv argv)
        matches (filter #(argv-pattern-matches? (:argv %) argv*) rules)
        rule (last matches)]
    {:decision (or (:decision rule)
                   (normalize-decision (or (:default-decision config)
                                           (:default-action config)))
                   :ask)
     :rule rule}))

(defn- shell-policy-decision [config argv]
  (if-let [deny (authoritative-deny argv)]
    deny
    (let [policy-argv* (policy-command-argv argv)]
      (if (legacy-policy-config? config)
        (legacy-policy-decision config policy-argv*)
        (rule-policy-decision config policy-argv*)))))

(defn- validate-input [input]
  (let [argv? (contains? input :argv)
        command? (contains? input :command)
        command (:command input)
        _ (when (= argv? command?)
            (throw (tools/validation-error
                    "provide exactly one of argv or command"
                    {:input input})))
        _ (when (and command? (str/blank? command))
            (throw (tools/validation-error "command must be non-blank" {:input input})))
        argv (if argv? (:argv input) (command-argv command))]
    (when-not (and (vector? argv) (seq argv) (every? string? argv))
      (throw (tools/validation-error "argv must be a non-empty vector of strings" {:input input})))
    (-> input
        (dissoc :command)
        (assoc :argv (vec argv)))))

(defn- ensure-not-denied! [config argv]
  (let [{:keys [decision reason details rule]} (shell-policy-decision config argv)]
    (when (= :deny decision)
      (throw (tools/tool-error :command-not-allowed
                               (or reason "Command denied by shell rule")
                               (merge {:argv argv
                                       :rule rule}
                                      details))))))

(defn- preview-bytes [^ByteArrayOutputStream buffer tail? limit]
  (let [bytes (.toByteArray buffer)
        count (alength bytes)
        from (if tail? (max 0 (- count limit)) 0)]
    ;; A tail begins arbitrarily in the byte stream. Skip continuation bytes.
    (loop [start from]
      (if (and (pos? from) (< start count) (= 128 (bit-and 192 (aget bytes start))))
        (recur (inc start))
        (String. bytes start (- count start) StandardCharsets/UTF_8)))))

(defn- capture-stream [stream file limit capture-limit tail?]
  (let [progress (atom {:bytes 0 :captured-bytes 0 :complete? false})
        preview (ByteArrayOutputStream.)
        capture (future
                  (try
                    (with-open [in stream
                                out (when file (io/output-stream file))]
                      (let [buffer (byte-array 8192)]
                        (loop [seen 0 saved 0]
                          (let [n (.read in buffer)]
                            (if (neg? n)
                              (swap! progress assoc :complete? true)
                              (let [spool (if out (min n (max 0 (- capture-limit saved))) 0)]
                                (when (pos? spool) (.write out buffer 0 spool))
                                (locking preview
                                  (let [keep (if tail? n (min n (max 0 (- limit (.size preview)))))]
                                    (when (pos? keep) (.write preview buffer 0 keep)))
                                  (when (and tail? (> (.size preview) (* 2 limit)))
                                    (let [bytes (.toByteArray preview)]
                                      (.reset preview)
                                      (.write preview bytes (- (alength bytes) limit) limit)))
                                  (swap! progress assoc :bytes (+ seen n) :captured-bytes (+ saved spool)))
                                (recur (+ seen n) (+ saved spool))))))))
                    (catch java.io.IOException _
                      @progress)))]
    {:capture capture :progress progress :file file
     :snapshot #(locking preview (assoc @progress :text (preview-bytes preview tail? limit)))}))

(defn- remember-descendants! [^Process process tracked]
  (try
    (with-open [children (.descendants (.toHandle process))]
      (doseq [^ProcessHandle child (.toArray children)]
        (vswap! tracked assoc (.pid child) child)))
    (catch RuntimeException _
      ;; Some sandboxes permit executing children but deny the process listing.
      nil)))

(defn- kill-owned! [^Process process tracked]
  (remember-descendants! process tracked)
  (doseq [^ProcessHandle child (vals @tracked)]
    (when (.isAlive child) (.destroyForcibly child)))
  (when (.isAlive process) (.destroyForcibly process)))

(defn- await-process! [^Process process streams context timeout-ms tracked]
  (let [deadline (+ (System/nanoTime) (* 1000000 timeout-ms))]
    (loop []
      (remember-descendants! process tracked)
      (cond
        (cancel/cancelled? context) :chat-cancelled
        (and (not (.isAlive process)) (every? #(realized? (:capture %)) streams)) nil
        (>= (System/nanoTime) deadline) :timeout
        :else (do
                (if (.isAlive process)
                  (.waitFor process 15 TimeUnit/MILLISECONDS)
                  (Thread/sleep 15))
                (recur))))))

(defn- temp-capture-file []
  (.toFile (Files/createTempFile "iris-shell-" ".log" (make-array FileAttribute 0))))

(defn- save-capture! [save! streams preview-truncated?]
  (when (and save!
             (or preview-truncated?
                 (some (fn [{:keys [progress limit]}]
                         (let [{:keys [bytes complete?]} @progress]
                           (or (> bytes limit) (not complete?))))
                       streams)))
    (try
      {:output-ref
       (save! (fn [writer]
                {:capture
                 (mapv (fn [{:keys [file label progress]}]
                         (let [{:keys [bytes captured-bytes complete?] :as captured} @progress]
                           (when label (.write ^java.io.Writer writer (str label ":\n")))
                           (with-open [reader (io/reader file :encoding "UTF-8")]
                             (io/copy reader writer))
                           (when (or (not complete?) (< captured-bytes bytes))
                             (.write ^java.io.Writer writer
                                     (str "\n[Capture incomplete. Saved " captured-bytes " of " bytes " observed bytes.]")))
                           (when label (.write ^java.io.Writer writer "\n"))
                           (assoc captured :stream (or label "combined"))))
                       streams)}))}
      (catch Exception e {:capture-storage-error (or (:type (ex-data e)) :artifact-write-failed)}))))

(defn- tail-lines [text]
  (->> (str/split-lines text) (take-last 2000) (str/join "\n")))

(defn- capture-file! [saved-files]
  (let [file (temp-capture-file)]
    (vswap! saved-files conj file)
    file))

(defn- run-process! [config roots input context bash?]
  (let [workspace (some->> (:workspace-root context) (resolve-working-dir! roots))
        base (or workspace (:working-dir config))
        requested (or (:working-dir input) (:working-dir context) base)
        directory (if (and (not= requested base) (not (.isAbsolute (io/file requested))))
                    (io/file base requested)
                    requested)
        working-dir (resolve-working-dir! (if workspace [workspace] roots) directory)
        timeout-ms (min (long (or (:timeout-ms input) (:timeout-ms config)))
                        (long (:max-timeout-ms config)))
        argv (:argv input)
        _ (ensure-not-denied! config argv)
        _ (cancel/throw-if-cancelled! context)
        save! (:save-tool-output! context)
        preview-limit (max 1 (min (long (:max-output-bytes config)) (if bash? 51200 Long/MAX_VALUE)))
        capture-limit (long (or (:max-capture-bytes config) (* 16 1024 1024)))
        saved-files (volatile! [])]
    (try
      (let [stdout-file (when save! (capture-file! saved-files))
            stderr-file (when (and save! (not bash?)) (capture-file! saved-files))
            ^ProcessBuilder builder (if (or (:delegated? context) (and bash? workspace))
                                      (workspace-process/process-builder! workspace working-dir argv)
                                      (doto (ProcessBuilder. argv)
                                        (.directory (io/file working-dir))))
            process (.start (.redirectErrorStream builder bash?))
            tracked (volatile! {})]
        (try
          (.close (.getOutputStream process))
          (let [stdout (assoc (capture-stream (.getInputStream process) stdout-file preview-limit capture-limit bash?)
                              :label (when-not bash? "stdout") :limit preview-limit)
                stderr (when-not bash?
                         (assoc (capture-stream (.getErrorStream process) stderr-file preview-limit capture-limit false)
                                :label "stderr" :limit preview-limit))
                streams (cond-> [stdout] stderr (conj stderr))
                stopped (try
                          (await-process! process streams context timeout-ms tracked)
                          (catch InterruptedException _ :chat-cancelled))]
            (when stopped
              (kill-owned! process tracked)
              (doseq [{:keys [capture]} streams]
                (when (= ::pending (deref capture 200 ::pending))
                  (future-cancel capture))))
            (let [out ((:snapshot stdout))
                  err (when stderr ((:snapshot stderr)))
                  preview (if bash? (tail-lines (:text out)) (:text out))
                  stdout-truncated? (or (> (:bytes out) preview-limit)
                                        (< (count preview) (count (str/replace (:text out) #"\r?\n$" ""))))
                  {:keys [output-ref capture-storage-error]} (save-capture! save! streams stdout-truncated?)
                  exit (when-not (.isAlive process) (.exitValue process))
                  message (case stopped
                            :timeout (str "Command timed out after " timeout-ms " ms")
                            :chat-cancelled "Command cancelled"
                            (when (and exit (not (zero? exit)))
                              (str "Command exited with code " exit)))
                  result (cond-> {:argv argv :working-dir working-dir :exit exit
                                  :stdout preview :stderr (or (:text err) "")
                                  :stdout-bytes (:bytes out) :stderr-bytes (or (:bytes err) 0)
                                  :capture-complete? (and (:complete? out) (or (nil? err) (:complete? err))
                                                          (or (not stdout-truncated?) (and output-ref (= (:bytes out) (:captured-bytes out))))
                                                          (or (nil? err) (<= (:bytes err) preview-limit)
                                                              (and output-ref (= (:bytes err) (:captured-bytes err)))))
                                  :stdout-truncated? stdout-truncated?
                                  :stderr-truncated? (> (or (:bytes err) 0) preview-limit)}
                           output-ref (assoc :output-ref output-ref)
                           capture-storage-error (assoc :capture-storage-error capture-storage-error)
                           stopped (assoc :error-type stopped :reason message)
                           bash? (assoc :result-text
                                        (str preview
                                             (when stdout-truncated? "\n[Showing the end of command output.]")
                                             (when capture-storage-error
                                               (str "\n[Full output storage failed (" (name capture-storage-error) ").]"))
                                             (when message (str "\n" message)))))]
              (if (and stopped (not bash?))
                (throw (tools/tool-error stopped message {:argv argv :timeout-ms timeout-ms :result result}))
                result)))
          (finally (kill-owned! process tracked))))
      (finally
        (doseq [^File file @saved-files]
          (Files/deleteIfExists (.toPath file)))))))

(defn- create-process-tool
  [opts bash?]
  (let [legacy-opts? (legacy-policy-config? opts)
        config (merge {:roots ["."]
                       :working-dir "."
                       :timeout-ms 30000
                       :max-timeout-ms 30000
                       :max-output-bytes 65536}
                      (if legacy-opts?
                        {:deny-by-default? true
                         :allowed-commands ["printf" "pwd" "ls" "echo" "cat" "rg" "git" "df"]
                         :blocked-commands []}
                        {:default-decision :ask
                         :rules default-rules})
                      opts)
        roots (mapv canonical-path (:roots config))]
    (tools/create-tool
     {:description
      (tools/create-tool-description
       (if bash? :bash :shell)
       (if bash?
         "Execute a bash command in the session workspace. Returns the end of combined stdout and stderr, with a recovery reference for longer output. Timeout is in seconds."
         "Run a local process. Pass exactly one top-level field: argv for an executable plus literal arguments, or command for shell syntax such as pipes, redirects, variables, and &&. Never wrap input inside an arguments field.")
       :category :system
       :timeout-ms (:timeout-ms config)
       :required-permissions #{:shell-exec}
       :input-schema (if bash?
                       [:map {:closed true} [:command :string]
                        [:timeout {:optional true} number?]]
                       [:map {:closed true}
                      [:argv {:optional true
                              :description "Exact executable and arguments, e.g. [\"rg\" \"TODO\" \"src\"]. No shell parsing."}
                       [:vector {:min 1} :string]]
                      [:command {:optional true
                                 :description "Shell command string for pipes, redirects, variables, globs, or &&; executed with /bin/bash -lc."}
                       :string]
                      [:working-dir {:optional true} :string]
                      [:timeout-ms {:optional true} [:int {:min 1}]]])
       :operation :act
       :approval-sensitive? true
       :sensitive (fn [input]
                    (= :ask (:decision (shell-policy-decision config (if bash? (command-argv (:command input)) (:argv input))))))
       :source :builtin)
      :validate-fn (if bash?
                     (fn [{:keys [command timeout] :as input}]
                       (when (str/blank? command)
                         (throw (tools/validation-error "command must be non-blank" {})))
                       (when (and timeout (not (and (pos? timeout) (Double/isFinite (double timeout)))))
                         (throw (tools/validation-error "timeout must be finite and positive" {})))
                       input)
                     validate-input)
      :health-fn (fn []
                   {:healthy true
                    :details {:roots roots
                              :working-dir (canonical-path (:working-dir config))
                              :default-decision (:default-decision config)
                              :rules (:rules config)
                              :max-timeout-ms (:max-timeout-ms config)}})
      :execute-fn (fn [{:keys [command timeout] :as input} context]
                    (run-process! config roots
                                  (if bash?
                                    (cond-> {:argv (command-argv command)}
                                      timeout (assoc :timeout-ms (max 1 (long (* timeout 1000)))))
                                    input)
                                  context bash?))})))

(defn create-shell-tool [opts]
  (create-process-tool opts false))

(defn create-bash-tool [opts]
  (create-process-tool opts true))
