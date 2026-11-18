(ns agent.tools.common.shell-test
  (:require
   [agent.runtime.messages :as messages]
   [agent.runtime.tools :as runtime-tools]
   [agent.tools.common.shell :as shell-tool]
   [agent.tools.common.tool-results :as results]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [agent.tools.core :as tools]
   [clojure.test :refer [deftest is]]))

(defn temp-dir []
  (.toFile (java.nio.file.Files/createTempDirectory
            "iris-shell-"
            (make-array java.nio.file.attribute.FileAttribute 0))))

(deftest shell-tool-executes-command-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000})
        registry (-> (tools/create-registry)
                     (tools/register-tool tool))
        result (tools/execute-tool registry :shell {:argv ["printf" "hello"]}
                                   {:permissions #{:shell-exec}})]
    (is (= 0 (:exit result)))
    (is (= "hello" (:stdout result)))
    (.delete root)))

(deftest shell-tool-command-supports-shell-syntax-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000})
        registry (-> (tools/create-registry {:approval-check (constantly {:allow true})})
                     (tools/register-tool tool))
        result (tools/execute-tool registry
                                   :shell
                                   {:command "printf hello | tr a-z A-Z"}
                                   {:permissions #{:shell-exec}})]
    (is (= ["/bin/bash" "-lc" "printf hello | tr a-z A-Z"] (:argv result)))
    (is (= 0 (:exit result)))
    (is (= "HELLO" (:stdout result)))
    (.delete root)))

(deftest shell-tool-requires-exactly-one-input-form-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)})
        registry (-> (tools/create-registry)
                     (tools/register-tool tool))]
    (doseq [input [{}
                   {:argv ["pwd"] :command "pwd"}
                   {:command "  "}]]
      (is (thrown? clojure.lang.ExceptionInfo
                   (tools/execute-tool registry :shell input
                                       {:permissions #{:shell-exec}}))))
    (.delete root)))

(deftest shell-tool-blocks-non-allowlisted-command-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000
                                            :allowed-commands ["printf"]})
        registry (-> (tools/create-registry {:approval-check (fn [_] nil)})
                     (tools/register-tool tool))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"allowlist"
                          (tools/execute-tool registry :shell {:argv ["uname" "-a"]}
                                              {:permissions #{:shell-exec}})))
    (.delete root)))

(deftest shell-tool-blocks-blocklisted-command-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000
                                            :allowed-commands ["printf"]
                                            :blocked-commands ["printf"]})
        registry (-> (tools/create-registry {:approval-check (fn [_] nil)})
                     (tools/register-tool tool))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"blocklist"
                          (tools/execute-tool registry :shell {:argv ["printf" "hello"]}
                                              {:permissions #{:shell-exec}})))
    (.delete root)))

(deftest shell-tool-asks-for-unknown-rule-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000})
        registry (-> (tools/create-registry)
                     (tools/register-tool tool))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"approval policy"
                          (tools/execute-tool registry :shell {:argv ["whoami"]}
                                              {:permissions #{:shell-exec}})))
    (.delete root)))

(deftest shell-tool-denies-destructive-rule-before-approval-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000})
        registry (-> (tools/create-registry)
                     (tools/register-tool tool))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"authoritative shell safety rule"
                          (tools/execute-tool registry :shell {:argv ["rm" "-rf" "/tmp/iris-shell-deny-test"]}
                                              {:permissions #{:shell-exec}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"authoritative shell safety rule"
                          (tools/execute-tool registry :shell {:argv ["/bin/rm" "-rf" "/tmp/iris-shell-deny-test"]}
                                              {:permissions #{:shell-exec}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"authoritative shell safety rule"
                          (tools/execute-tool registry :shell {:argv ["sh" "-c" "rm -rf /tmp/iris-shell-deny-test"]}
                                              {:permissions #{:shell-exec}})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"authoritative shell safety rule"
                          (tools/execute-tool registry :shell
                                              {:command "printf ok; rm -rf /tmp/iris-shell-deny-test"}
                                              {:permissions #{:shell-exec}
                                               :yolo? true})))
    (.delete root)))

(deftest shell-tool-default-script-build-commands-require-approval-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000})
        registry (-> (tools/create-registry)
                     (tools/register-tool tool))]
    (doseq [argv [["npm" "run" "build"]
                  ["cargo" "build"]
                  ["cargo" "test"]
                  ["cargo" "clippy"]]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo
                            #"approval policy"
                            (tools/execute-tool registry :shell {:argv argv}
                                                {:permissions #{:shell-exec}}))))
    (.delete root)))

(deftest shell-tool-yolo-does-not-bypass-deny-rule-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000})
        registry (-> (tools/create-registry)
                     (tools/register-tool tool))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo
                          #"authoritative shell safety rule"
                          (tools/execute-tool registry :shell {:argv ["dd" "if=/dev/zero" "of=/tmp/iris-shell-deny-test"]}
                                              {:permissions #{:shell-exec}
                                               :yolo? true})))
    (.delete root)))

(deftest shell-tool-later-rule-overrides-broad-rule-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000
                                            :default-decision :ask
                                            :rules [{:argv ["printf" "**"] :decision :ask}
                                                    {:argv ["printf" "ok"] :decision :allow}]})
        registry (-> (tools/create-registry)
                     (tools/register-tool tool))
        result (tools/execute-tool registry :shell {:argv ["printf" "ok"]}
                                   {:permissions #{:shell-exec}})]
    (is (= 0 (:exit result)))
    (is (= "ok" (:stdout result)))
    (.delete root)))

(deftest shell-tool-normalizes-command-string-test
  (let [root (temp-dir)
        tool (shell-tool/create-shell-tool {:roots [(.getAbsolutePath root)]
                                            :working-dir (.getAbsolutePath root)
                                            :timeout-ms 5000})
        registry (-> (tools/create-registry {:approval-check (fn [_] nil)})
                     (tools/register-tool tool))]
    (let [result (tools/execute-tool registry :shell {:command "printf hello"}
                                     {:permissions #{:shell-exec}})]
      (is (= ["/bin/bash" "-lc" "printf hello"] (:argv result)))
      (is (= 0 (:exit result)))
      (is (= "hello" (:stdout result))))
    (.delete root)))

(deftest bash-tail-and-durable-output
  (let [root (temp-dir)
        root-path (.getPath root)
        registry (fn [limit]
                   (tools/register-tool (tools/create-registry {:approval-check (constantly {:allow true})})
                                        (shell-tool/create-bash-tool {:roots [root-path]
                                                                      :working-dir root-path
                                                                      :max-output-bytes limit})))
        receipt (fn [reg input]
                  (first (:results
                          (runtime-tools/execute-batch!
                           reg [{:tool-name :bash :input input}]
                           {:permissions #{:shell-exec}}
                           {:save-tool-output! (fn [_ write!] (results/save! root-path "session" write!))}))))]
    (try
      (let [reg (registry 8)
            output (receipt reg {:command "printf HEAD1234REALTAIL"})
            failed (receipt reg {:command "exit 3"})
            timed-out (receipt reg {:command "printf partial; sleep 4" :timeout 0.2})
            line-capped (receipt (registry 8192)
                                 {:command "printf 'first\n'; for ((i=0; i<2000; i++)); do printf 'x\n'; done"})
            read-ref #(results/read-result root-path "session" {:result_id (:output-ref %)})]
        (is (= :ok (:status output)))
        (is (= "REALTAIL" (get-in output [:result :stdout])))
        (is (= "HEAD1234REALTAIL" (:content (read-ref output))))
        (is (str/includes? (messages/tool-output-content output) (:output-ref output)))
        (is (= :process-exit (:error-type failed)))
        (is (= 3 (get-in failed [:result :exit])))
        (is (= :timeout (:error-type timed-out)))
        (is (= "partial" (get-in timed-out [:result :stdout])))
        (is (true? (get-in line-capped [:result :capture-complete?])))
        (is (= 2000 (count (str/split-lines (get-in line-capped [:result :stdout])))))
        (is (str/starts-with? (:content (read-ref line-capped)) "first\n")))
      (finally
        (doseq [file (reverse (file-seq root))] (io/delete-file file true))))))
