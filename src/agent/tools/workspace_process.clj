(ns agent.tools.workspace-process
  "Process isolation for delegated Coding work. Unsupported hosts fail closed."
  (:require [clojure.java.io :as io])
  (:import (java.io File)
           (java.nio ByteBuffer ByteOrder)))

(def ^:private seatbelt "/usr/bin/sandbox-exec")
(def ^:private bubblewrap "/usr/bin/bwrap")

(def ^:private workspace-profile
  "(version 1)
   (deny default)
   (import \"dyld-support.sb\")
   (allow process-fork process-exec)
   (allow sysctl-read)
   (allow file-read* file-test-existence file-map-executable
     (subpath (param \"WORKSPACE\"))
     (subpath \"/System/Library\")
     (subpath \"/usr/bin\")
     (subpath \"/usr/lib\")
     (subpath \"/bin\")
     (subpath \"/usr/share/locale\")
     (literal \"/dev/null\")
     (literal \"/dev/urandom\"))
   (allow file-write*
     (subpath (param \"WORKSPACE\"))
     (literal \"/dev/null\"))
   (deny network*)")

(def ^:private linux-runtime-paths
  ["/bin" "/lib" "/lib64" "/usr/bin" "/usr/lib" "/usr/lib64" "/usr/libexec"
   "/usr/share/locale" "/usr/share/zoneinfo" "/usr/share/git-core"])

(def ^:private linux-abis
  ;; AUDIT_ARCH and syscall numbers from the Linux UAPI. Socket creation,
  ;; io_uring and kernel keyrings remain inaccessible across all descendants.
  {"amd64"   {:arch 0xc000003e :blocked [41 248 249 250 425]}
   "aarch64" {:arch 0xc00000b7 :blocked [198 217 218 219 425]}})

(defn- seccomp-filter [{:keys [arch blocked]}]
  ;; A network namespace does not isolate filesystem Unix sockets, including
  ;; sockets in the workspace. Deny socket() and io_uring_setup() while allowing
  ;; anonymous socket pairs for IPC within the sandbox. Check the ABI before
  ;; syscall numbers, including the x32 bit and pre-5.4 x32 aliases.
  (let [load-word 0x20
        jump-equal 0x15
        jump-ge 0x35
        deny [0x06 0 0 0x00050001]       ; SECCOMP_RET_ERRNO | EPERM
        allow [0x06 0 0 0x7fff0000]     ; SECCOMP_RET_ALLOW
        instructions (concat [[load-word 0 0 4] ; seccomp_data.arch
                              [jump-equal 1 0 arch]
                              deny
                              [load-word 0 0 0] ; seccomp_data.nr
                              [jump-ge 0 1 0x40000000]
                              deny
                              [jump-ge 0 2 512]
                              [jump-ge 1 0 548]
                              deny]
                             (mapcat (fn [number] [[jump-equal 0 1 number] deny]) blocked)
                             [allow])
        buffer (doto (ByteBuffer/allocate (* 8 (count instructions)))
                 (.order ByteOrder/LITTLE_ENDIAN))]
    (doseq [[code jump-true jump-false value] instructions]
      (doto buffer
        (.putShort (short code))
        (.put (byte jump-true))
        (.put (byte jump-false))
        (.putInt (unchecked-int value))))
    ;; Ship raw sock_filter instructions to bwrap via an anonymous pipe. Bash's
    ;; printf decodes octal escapes, including null bytes that argv cannot carry.
    (apply str (map #(format "\\0%03o" (bit-and 0xff %)) (.array buffer)))))

(defn- workspace-directory! [workspace-root working-dir]
  (let [root (when workspace-root (.getCanonicalFile (io/file workspace-root)))
        directory (when working-dir (.getCanonicalFile (io/file working-dir)))]
    (when-not (and root directory (.isDirectory root) (.isDirectory directory)
                   (.getParent root)
                   (.startsWith (.toPath directory) (.toPath root)))
      (throw (ex-info "Delegated process requires a working directory inside its assigned workspace"
                      {:type :path-not-allowed})))
    [root directory]))

(defn- isolation-unavailable! []
  (throw (ex-info "Workspace-isolated shell execution is unavailable on this host"
                  {:type :workspace-isolation-unavailable})))

(defn- linux-command [^File root ^File directory environment argv]
  (let [abi (linux-abis (System/getProperty "os.arch"))]
    (when-not (and abi (.canExecute (io/file bubblewrap)))
      (isolation-unavailable!))
    (when (some (fn [reserved]
                  (let [path (.toPath (io/file reserved))]
                    (or (.startsWith (.toPath root) path)
                        (.startsWith path (.toPath root)))))
                (into ["/proc" "/dev" "/sys"] linux-runtime-paths))
      (throw (ex-info "Workspace overlaps Linux sandbox system paths"
                      {:type :path-not-allowed})))
    (into ["/bin/bash" "--noprofile" "--norc" "-c"
           "filter=$1; shift; exec \"$@\" 3< <(printf '%b' \"$filter\")"
           "iris-workspace" (seccomp-filter abi) bubblewrap "--seccomp" "3"
           "--unshare-all" "--unshare-user" "--disable-userns" "--cap-drop" "ALL"
           "--die-with-parent" "--new-session" "--clearenv"
           "--proc" "/proc" "--remount-ro" "/proc"
           "--dev" "/dev" "--perms" "01777" "--tmpfs" "/tmp"]
          (concat (mapcat #(vector "--ro-bind-try" % %) linux-runtime-paths)
                  ["--bind" (.getPath root) (.getPath root)
                   "--remount-ro" "/"
                   "--chdir" (.getPath directory)]
                  (mapcat (fn [[k v]] ["--setenv" k v]) environment)
                  ["--"]
                  argv))))

(defn process-builder!
  "Build a delegated process with only workspace access, system executable
   resources, and an explicit environment. Launch errors must propagate."
  [workspace-root working-dir argv]
  (let [[^File root ^File directory] (workspace-directory! workspace-root working-dir)
        environment {"PATH" "/usr/bin:/bin" "LANG" "C" "TMPDIR" (.getPath root)}
        command (case (System/getProperty "os.name")
                  "Mac OS X" (if (.canExecute (io/file seatbelt))
                               (into [seatbelt "-D" (str "WORKSPACE=" (.getPath root))
                                      "-p" workspace-profile]
                                     argv)
                               (isolation-unavailable!))
                  "Linux" (linux-command root directory environment argv)
                  (isolation-unavailable!))
        builder (doto (ProcessBuilder. command) (.directory directory))
        process-environment (.environment builder)]
    (.clear process-environment)
    (.putAll process-environment environment)
    builder))
