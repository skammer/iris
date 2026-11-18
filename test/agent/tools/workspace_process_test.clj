(ns agent.tools.workspace-process-test
  (:require [agent.tools.workspace-process :as workspace-process]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]])
  (:import (java.net InetAddress ServerSocket SocketTimeoutException)
           (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.util.concurrent TimeUnit)))

(defn- with-workspace [f]
  (let [dir (.toFile (Files/createTempDirectory "iris-delegated-shell-" (make-array FileAttribute 0)))
        workspace (io/file dir "workspace with spaces")
        outside (io/file dir "sibling")]
    (.mkdir workspace)
    (.mkdir outside)
    (try
      (f workspace outside)
      (finally
        (doseq [file (reverse (file-seq dir))]
          (io/delete-file file true))))))

(defn- seatbelt? []
  (and (= "Mac OS X" (System/getProperty "os.name"))
       (.canExecute (io/file "/usr/bin/sandbox-exec"))))

(deftest canonical-working-directory-stays-within-assigned-root
  (with-workspace
    (fn [root outside]
      (let [link (.toPath (io/file root "outside"))]
        (try
          (Files/createSymbolicLink link (.toPath outside) (make-array FileAttribute 0))
          (doseq [directory [outside (.toFile link)]]
            (is (= :path-not-allowed
                   (try
                     (workspace-process/process-builder! root directory ["/usr/bin/true"])
                     (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))
          (finally
            (Files/deleteIfExists link)))))))

(deftest delegated-process-builder-clears-inherited-environment
  (with-workspace
    (fn [root _]
      (if (seatbelt?)
        (let [builder (workspace-process/process-builder! root root ["/usr/bin/true"])]
          (is (= {"PATH" "/usr/bin:/bin" "LANG" "C" "TMPDIR" (.getCanonicalPath root)}
                 (into {} (.environment builder))))
          (is (= "/usr/bin/sandbox-exec" (first (.command builder))))
          (is (= (.getCanonicalFile root) (.directory builder))))
        (is (= :workspace-isolation-unavailable
               (try
                 (workspace-process/process-builder! root root ["/usr/bin/true"])
                 (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))))))))

(deftest deployed-profile-confines-native-working-directory-and-network
  ;; Nested launch is unavailable in outer Seatbelt sandboxes. Enable this
  ;; test on a Darwin host where the JVM itself runs outside Seatbelt.
  (when (and (seatbelt?) (= "1" (System/getenv "IRIS_TEST_WORKSPACE_PROCESS")))
    (with-workspace
      (fn [root outside]
        (let [protected (doto (io/file outside "sentinel") (spit "protected"))
              address (InetAddress/getByName "127.0.0.1")]
          (with-open [server (ServerSocket. 0 8 address)]
            (let [script (str "set -e\n"
                              "printf 'workspace-owned' > local.txt\n"
                              "if /bin/cat \"$1\" >/dev/null 2>&1; then exit 81; fi\n"
                              "if (printf changed > \"$1\") 2>/dev/null; then exit 82; fi\n"
                              "if /usr/bin/nc -z -G 1 127.0.0.1 \"$2\" >/dev/null 2>&1; then exit 83; fi\n"
                              "/bin/cat local.txt")
                  argv ["/bin/bash" "-c" script "iris-workspace-check"
                        (.getCanonicalPath protected) (str (.getLocalPort server))]
                  process (.start (doto (workspace-process/process-builder! root root argv)
                                    (.redirectErrorStream true)))]
              (try
                (let [finished? (.waitFor process 8 TimeUnit/SECONDS)]
                  (is finished?)
                  (when finished?
                    (let [output (slurp (.getInputStream process))]
                      (is (= 0 (.exitValue process)) output)
                      (is (= "workspace-owned" output)))))
                (is (= "protected" (slurp protected)))
                (.setSoTimeout server 300)
                (is (thrown? SocketTimeoutException (.accept server)))
                (finally
                  (when (.isAlive process) (.destroyForcibly process)))))))))))
