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
        matches (filter (fn [{pattern :argv}]
                          (argv-pattern-matches? pattern
                                                 (if (str/includes? (or (first pattern) "") "/")
                                                   argv
                                                   argv*)))
                        rules)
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

(defn- preview-bytes [^ByteArrayOutputStream buffer limit]
  (let [bytes (.toByteArray buffer)
        count (alength bytes)
        from (max 0 (- count limit))]
    ;; A tail begins arbitrarily in the byte stream. Skip continuation bytes.
    (loop [start from]
      (if (and (pos? from) (< start count) (= 128 (bit-and 192 (aget bytes start))))
        (recur (inc start))
        (String. bytes start (- count start) StandardCharsets/UTF_8)))))

(defn- capture-stream [stream file limit capture-limit]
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
                                  (.write preview buffer 0 n)
                                  (when (> (.size preview) (* 2 limit))
                                    (let [bytes (.toByteArray preview)]
                                      (.reset preview)
                                      (.write preview bytes (- (alength bytes) limit) limit)))
                                  (swap! progress assoc :bytes (+ seen n) :captured-bytes (+ saved spool)))
                                (recur (+ seen n) (+ saved spool))))))))
                    (catch java.io.IOException _
                      @progress)))]
    {:capture capture
     :snapshot #(locking preview (assoc @progress :text (preview-bytes preview limit)))}))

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

(defn- await-process! [^Process process capture context timeout-ms tracked]
  (let [deadline (+ (System/nanoTime) (* 1000000 timeout-ms))]
    (loop []
      (remember-descendants! process tracked)
      (cond
        (cancel/cancelled? context) :chat-cancelled
        (and (not (.isAlive process)) (realized? capture)) nil
        (>= (System/nanoTime) deadline) :timeout
        :else (do
                (if (.isAlive process)
                  (.waitFor process 15 TimeUnit/MILLISECONDS)
                  (Thread/sleep 15))
                (recur))))))

(defn- temp-capture-file []
  (.toFile (Files/createTempFile "iris-shell-" ".log" (make-array FileAttribute 0))))

(defn- save-capture! [save! ^File file capture preview-truncated?]
  (let [{:keys [bytes captured-bytes complete?]} capture]
    (when (and save! (or preview-truncated? (not complete?)))
      (try
        {:output-ref
         (save! (fn [writer]
                  (with-open [reader (io/reader file :encoding "UTF-8")]
                    (io/copy reader writer))
                  (when (or (not complete?) (< captured-bytes bytes))
                    (.write ^java.io.Writer writer
                            (str "\n[Capture incomplete. Saved " captured-bytes " of " bytes " observed bytes.]")))
                  {:capture [(assoc (dissoc capture :text) :stream "combined")]}))}
        (catch Exception e
          {:capture-storage-error (or (:type (ex-data e)) :artifact-write-failed)})))))

(defn- tail-lines [text]
  (->> (str/split-lines text) (take-last 2000) (str/join "\n")))

(defn- run-process! [config roots {:keys [command timeout]} context]
  (let [workspace (some->> (:workspace-root context) (resolve-working-dir! roots))
        base (or workspace (:working-dir config))
        requested (or (:working-dir context) base)
        directory (if (and (not= requested base) (not (.isAbsolute (io/file requested))))
                    (io/file base requested)
                    requested)
        working-dir (resolve-working-dir! (if workspace [workspace] roots) directory)
        timeout-ms (min (if timeout (max 1 (long (* timeout 1000))) (:timeout-ms config))
                        (:max-timeout-ms config))
        argv (or (:scheduled-argv context) (command-argv command))
        _ (cancel/throw-if-cancelled! context)
        save! (:save-tool-output! context)
        preview-limit (max 1 (min (long (:max-output-bytes config)) 51200))
        capture-limit (long (or (:max-capture-bytes config) (* 16 1024 1024)))
        file (when save! (temp-capture-file))]
    (try
      (let [^ProcessBuilder builder (if (or (:delegated? context) workspace)
                                      (workspace-process/process-builder! workspace working-dir argv)
                                      (doto (ProcessBuilder. argv)
                                        (.directory (io/file working-dir))))
            process (.start (.redirectErrorStream builder true))
            tracked (volatile! {})]
        (try
          (.close (.getOutputStream process))
          (let [{:keys [capture snapshot]} (capture-stream (.getInputStream process) file preview-limit capture-limit)
                stopped (try
                          (await-process! process capture context timeout-ms tracked)
                          (catch InterruptedException _ :chat-cancelled))
                _ (when stopped
                    (kill-owned! process tracked)
                    (when (= ::pending (deref capture 200 ::pending))
                      (future-cancel capture)))
                out (snapshot)
                preview (tail-lines (:text out))
                truncated? (or (> (:bytes out) preview-limit)
                               (< (count preview) (count (str/replace (:text out) #"\r?\n$" ""))))
                {:keys [output-ref capture-storage-error]} (save-capture! save! file out truncated?)
                exit (when-not (.isAlive process) (.exitValue process))
                message (case stopped
                          :timeout (str "Command timed out after " timeout-ms " ms")
                          :chat-cancelled "Command cancelled"
                          (when (and exit (not (zero? exit)))
                            (str "Command exited with code " exit)))]
            (cond-> {:argv argv :working-dir working-dir :exit exit
                     :stdout preview :stderr "" :stdout-bytes (:bytes out) :stderr-bytes 0
                     :stdout-truncated? truncated? :stderr-truncated? false
                     :capture-complete? (and (:complete? out)
                                             (or (not truncated?) (and output-ref (= (:bytes out) (:captured-bytes out)))))
                     :result-text (str preview
                                       (when truncated? "\n[Showing the end of command output.]")
                                       (when capture-storage-error
                                         (str "\n[Full output storage failed (" (name capture-storage-error) ").]"))
                                       (when message (str "\n" message)))}
              output-ref (assoc :output-ref output-ref)
              capture-storage-error (assoc :capture-storage-error capture-storage-error)
              stopped (assoc :error-type stopped :reason message)))
          (finally (kill-owned! process tracked))))
      (finally
        (when file (Files/deleteIfExists (.toPath file)))))))

(defn create-bash-tool [opts]
  (let [config (merge {:roots ["."]
                       :working-dir "."
                       :timeout-ms 30000
                       :max-timeout-ms 30000
                       :max-output-bytes 65536}
                      (if (legacy-policy-config? opts)
                        {:deny-by-default? true
                         :allowed-commands ["printf" "pwd" "ls" "echo" "cat" "rg" "git" "df"]
                         :blocked-commands []}
                        {:default-decision :ask
                         :rules default-rules})
                      opts)
        roots (mapv canonical-path (:roots config))
        policy (fn [{:keys [command]}]
                 (let [argv (command-argv command)
                       verdict (shell-policy-decision config argv)]
                   (if (= :deny (:decision verdict))
                     (merge verdict {:error-type :command-not-allowed
                                     :reason (or (:reason verdict) "Command denied by shell rule")
                                     :details (merge {:argv argv :rule (:rule verdict)} (:details verdict))})
                     verdict)))]
    (tools/create-tool
     {:description
      (tools/create-tool-description
       :bash
       "Execute a bash command in the session workspace. Returns the end of combined stdout and stderr, with a recovery reference for longer output. Timeout is in seconds."
       :category :system
       :timeout-ms (:timeout-ms config)
       :required-permissions #{:shell-exec}
       :input-schema [:map {:closed true} [:command :string]
                      [:timeout {:optional true} number?]]
       :operation :act
       :approval-sensitive? true
       :sensitive (fn [input] (= :ask (:decision (policy input))))
       :source :builtin)
      :validate-fn (fn [{:keys [command timeout] :as input}]
                     (when (str/blank? command)
                       (throw (tools/validation-error "command must be non-blank" {})))
                     (when (and timeout (not (and (pos? timeout) (Double/isFinite (double timeout)))))
                       (throw (tools/validation-error "timeout must be finite and positive" {})))
                     input)
      :health-fn (fn [] {:healthy true
                         :details {:roots roots
                                   :working-dir (canonical-path (:working-dir config))
                                   :default-decision (:default-decision config)
                                   :rules (:rules config)
                                   :max-timeout-ms (:max-timeout-ms config)}})
      :policy-fn policy
      :execute-fn (partial run-process! config roots)})))
