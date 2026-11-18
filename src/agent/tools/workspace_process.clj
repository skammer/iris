(ns agent.tools.workspace-process
  "Process isolation for delegated Coding work. Unsupported hosts fail closed."
  (:require [clojure.java.io :as io]))

(def ^:private seatbelt "/usr/bin/sandbox-exec")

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

(defn- workspace-directory! [workspace-root working-dir]
  (let [root (when workspace-root (.getCanonicalFile (io/file workspace-root)))
        directory (when working-dir (.getCanonicalFile (io/file working-dir)))]
    (when-not (and root directory (.isDirectory root) (.isDirectory directory)
                   (.getParent root)
                   (.startsWith (.toPath directory) (.toPath root)))
      (throw (ex-info "Delegated process requires a working directory inside its assigned workspace"
                      {:type :path-not-allowed})))
    [root directory]))

(defn process-builder!
  "Build a delegated process with only workspace access, system executable
   resources, and an explicit environment. Launch errors must propagate."
  [workspace-root working-dir argv]
  (let [[root directory] (workspace-directory! workspace-root working-dir)]
    (when-not (and (= "Mac OS X" (System/getProperty "os.name"))
                   (.canExecute (io/file seatbelt)))
      (throw (ex-info "Workspace-isolated shell execution is unavailable on this host"
                      {:type :workspace-isolation-unavailable})))
    (let [builder (doto (ProcessBuilder.
                          (into [seatbelt "-D" (str "WORKSPACE=" (.getPath root)) "-p" workspace-profile]
                                argv))
                    (.directory directory))
          environment (.environment builder)]
      (.clear environment)
      (.put environment "PATH" "/usr/bin:/bin")
      (.put environment "LANG" "C")
      (.put environment "TMPDIR" (.getPath root))
      builder)))
