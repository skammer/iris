(ns agent.tools.workspace-process-test
  (:require [agent.tools.workspace-process :as workspace-process]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]])
  (:import (java.net InetAddress ServerSocket SocketTimeoutException
                     StandardProtocolFamily UnixDomainSocketAddress)
           (java.nio.channels ServerSocketChannel)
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

(defn- linux? []
  (= "Linux" (System/getProperty "os.name")))

(defn- native-test? []
  (= "1" (System/getenv "IRIS_TEST_WORKSPACE_PROCESS")))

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
      (let [argv ["/usr/bin/true"]
            builder (try
                      (workspace-process/process-builder! root root argv)
                      (catch clojure.lang.ExceptionInfo error (:type (ex-data error))))]
        (if (keyword? builder)
          (do
            (is (= :workspace-isolation-unavailable builder))
            (is (not (or (seatbelt?) (and (linux?) (native-test?))))))
          (do
            (is (= {"PATH" "/usr/bin:/bin" "LANG" "C" "TMPDIR" (.getCanonicalPath root)}
                   (into {} (.environment builder))))
            (is (= (if (linux?) "/bin/bash" "/usr/bin/sandbox-exec")
                   (first (.command builder))))
            (is (= (.getCanonicalFile root) (.directory builder)))))))))

(deftest linux-missing-bubblewrap-fails-closed
  (when (linux?)
    (with-workspace
      (fn [root _]
        (with-redefs [workspace-process/bubblewrap (.getPath (io/file root "not-installed"))]
          (is (= :workspace-isolation-unavailable
                 (try
                   (workspace-process/process-builder! root root ["/bin/true"])
                   (catch clojure.lang.ExceptionInfo error (:type (ex-data error)))))))))))

(deftest deployed-profile-confines-native-working-directory-and-network
  ;; Nested launch is unavailable in outer Seatbelt sandboxes. Enable this
  ;; test on a Darwin host where the JVM itself runs outside Seatbelt.
  (when (and (seatbelt?) (native-test?))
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

(defn- start-bash! [root directory script & args]
  (let [argv (into ["/bin/bash" "-c" script "iris-workspace-check"] args)]
    (.start (doto (workspace-process/process-builder! root directory argv)
              (.redirectErrorStream true)))))

(deftest linux-profile-confines-files-environment-and-host-sockets
  (when (and (linux?) (native-test?))
    (with-workspace
      (fn [root outside]
        (let [directory (doto (io/file root "nested") .mkdir)
              protected (doto (io/file outside "sentinel") (spit "protected"))
              link (.toPath (io/file root "link"))
              socket (.toPath (io/file root "host.sock"))
              address (InetAddress/getByName "127.0.0.1")
              namespaces (mapv #(str (Files/readSymbolicLink (.toPath (io/file "/proc/self/ns" %))))
                               ["pid" "ipc" "net"])]
          (try
            (Files/createSymbolicLink link (.toPath protected) (make-array FileAttribute 0))
            (with-open [tcp (ServerSocket. 0 8 address)
                        unix (ServerSocketChannel/open StandardProtocolFamily/UNIX)]
              (.bind unix (UnixDomainSocketAddress/of socket))
              (.configureBlocking unix false)
              (let [process (start-bash! root directory
                                         (str "set -e\n"
                                              "test \"$PWD\" = \"$1\"\n"
                                              "test \"$TMPDIR\" = \"$2\"\n"
                                              "test \"$LANG\" = C\n"
                                              "test \"$PATH\" = /usr/bin:/bin\n"
                                              "test -z \"${HOME+x}${SSH_AUTH_SOCK+x}${IRIS_TEST_WORKSPACE_PROCESS+x}\"\n"
                                              "test \"$9\" = --bind\n"
                                              "printf workspace-owned > local.txt\n"
                                              "test ! -e /etc/passwd\n"
                                              "test \"$(readlink /proc/self/ns/pid)\" != \"$6\"\n"
                                              "test \"$(readlink /proc/self/ns/ipc)\" != \"$7\"\n"
                                              "test \"$(readlink /proc/self/ns/net)\" != \"$8\"\n"
                                              "if cat \"$3\" >/dev/null 2>&1; then exit 81; fi\n"
                                              "if cat ../link >/dev/null 2>&1; then exit 82; fi\n"
                                              "if (printf changed > \"$3\") 2>/dev/null; then exit 83; fi\n"
                                              "if (printf changed > ../link) 2>/dev/null; then exit 84; fi\n"
                                              "if (printf changed > /usr/bin/iris-isolation-test) 2>/dev/null; then exit 85; fi\n"
                                              "if (: > /dev/tcp/127.0.0.1/\"$4\") 2>/dev/null; then exit 86; fi\n"
                                              "python3 - \"$5\" <<'PY'\n"
                                              "import errno, socket, sys\n"
                                              "from pathlib import Path\n"
                                              "assert Path(sys.argv[1]).is_socket()\n"
                                              "try:\n"
                                              "    socket.socket(socket.AF_UNIX).connect(sys.argv[1])\n"
                                              "except OSError as exc:\n"
                                              "    assert exc.errno == errno.EPERM, exc\n"
                                              "else:\n"
                                              "    raise SystemExit('host Unix socket was reachable')\n"
                                              "left, right = socket.socketpair()\n"
                                              "with left, right:\n"
                                              "    left.sendall(b'ok')\n"
                                              "    assert right.recv(2) == b'ok'\n"
                                              "PY\n"
                                              "cat local.txt")
                                         (.getCanonicalPath directory) (.getCanonicalPath root)
                                         (.getCanonicalPath protected) (str (.getLocalPort tcp))
                                         (str socket) (namespaces 0) (namespaces 1) (namespaces 2) "--bind")]
                (try
                  (let [finished? (.waitFor process 8 TimeUnit/SECONDS)]
                    (is finished?)
                    (when finished?
                      (let [output (slurp (.getInputStream process))]
                        (is (= 0 (.exitValue process)) output)
                        (is (= "workspace-owned" output)))))
                  (let [local (io/file directory "local.txt")]
                    (is (.isFile local))
                    (when (.isFile local)
                      (is (= "workspace-owned" (slurp local)))))
                  (is (= "protected" (slurp protected)))
                  (.setSoTimeout tcp 300)
                  (is (thrown? SocketTimeoutException (.accept tcp)))
                  (is (nil? (.accept unix)))
                  (finally
                    (when (.isAlive process) (.destroyForcibly process))))))
            (finally
              (Files/deleteIfExists socket)
              (Files/deleteIfExists link))))))))

(deftest linux-profile-reaps-background-processes
  (when (and (linux?) (native-test?))
    (with-workspace
      (fn [root _]
        (doseq [kill? [false true]]
          (let [directory (doto (io/file root (str kill?)) .mkdir)
                ready (io/file directory "ready")
                process (start-bash! root directory
                                     (str "( touch ready; sleep 1; touch leaked ) >/dev/null 2>&1 &\n"
                                          "while [ ! -f ready ]; do sleep 0.01; done\n"
                                          (when kill? "sleep 10\n")))]
            (try
              (when kill?
                (loop [attempts 200]
                  (when (and (pos? attempts) (.isAlive process) (not (.isFile ready)))
                    (Thread/sleep 10)
                    (recur (dec attempts))))
                (.destroyForcibly process))
              (let [finished? (.waitFor process 5 TimeUnit/SECONDS)]
                (is finished?)
                (when (and finished? (not kill?))
                  (is (= 0 (.exitValue process)) (slurp (.getInputStream process)))))
              (is (.isFile ready))
              (Thread/sleep 1200)
              (is (not (.exists (io/file directory "leaked"))))
              (finally
                (when (.isAlive process) (.destroyForcibly process))))))))))
