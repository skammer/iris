(ns agent.runtime.compaction-test
  (:require
   [agent.llm.messages :as messages]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.sessions.entries :as entries]
   [agent.runtime.compaction :as compaction]
   [agent.runtime.context-pack :as context-pack]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]))

(defn temp-db-path []
  (.getAbsolutePath (java.io.File/createTempFile "iris-compact-" ".db")))

(defn with-store [f]
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})]
    (try
      (f store)
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest normal-compaction-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "compact")]
        (dotimes [idx 8]
          (sqlite/append-entry! store (:id session) :message {:role "user"
                                                              :content (apply str (repeat 80 (char (+ 65 idx))))}))
        (let [result (compaction/compact-session! store (:id session)
                                                  {:max-context-tokens 80
                                                   :reserve-output-tokens 10
                                                   :keep-recent-tokens 20
                                                   :max-summary-input-tokens 200})]
          (is (true? (:compacted? result)))
          (is (= :compaction (:type result)))
          (is (string? (get-in result [:payload :summary])))
          (is (pos? (get-in result [:payload :tokens-before]))))))))

(deftest repeated-compaction-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "repeat")]
        (dotimes [idx 10]
          (sqlite/append-entry! store (:id session) :message {:role "user"
                                                              :content (str idx " " (apply str (repeat 100 "x")))}))
        (let [thresholds {:max-context-tokens 100
                          :reserve-output-tokens 10
                          :keep-recent-tokens 20}
              first-result (compaction/compact-session! store (:id session) thresholds)
              first-kept (get-in first-result [:plan :first-kept-entry-id])]
          (is (true? (:compacted? first-result)))
          (is (= {:compacted? false :reason :no-progress}
                 (compaction/compact-session! store (:id session) thresholds)))
          (dotimes [idx 8]
            (sqlite/append-entry! store (:id session) :message
                                  {:role "assistant"
                                   :content (str idx " " (apply str (repeat 100 "y")))}))
          (sqlite/append-entry! store (:id session) :message {:role "user" :content "next request"})
          (let [next-result (compaction/compact-session! store (:id session) thresholds)]
            (is (true? (:compacted? next-result)))
            (is (not= first-kept
                      (get-in next-result [:plan :first-kept-entry-id]))))
          (is (= 2 (count (filter #(= :compaction (:type %))
                                  (sqlite/list-entries store (:id session)))))))))))

(deftest split-turn-compaction-avoids-tool-result-start-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "split")]
        (sqlite/append-entry! store (:id session) {:id "a" :type :message :payload {:role "assistant" :content (apply str (repeat 120 "a"))}})
        (sqlite/append-entry! store (:id session) {:id "t" :type :message :payload {:role "tool" :content "tool-result"}})
        (sqlite/append-entry! store (:id session) {:id "u" :type :message :payload {:role "user" :content "next"}})
        (let [result (compaction/compact-session! store (:id session)
                                                  {:max-context-tokens 40
                                                   :reserve-output-tokens 1
                                                   :keep-recent-tokens 5})]
          (is (= "u" (get-in result [:plan :first-kept-entry-id]))))))))

(deftest branch-summary-from-common-ancestor-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "branch")]
        (sqlite/append-entry! store (:id session) {:id "a" :type :message :payload {:role "user" :content "root"}})
        (sqlite/append-entry! store (:id session) {:id "b" :type :message :payload {:role "assistant" :content "old"}})
        (sqlite/append-entry! store (:id session) {:id "c" :parent-id "a" :type :message
                                                   :select-leaf? false
                                                   :payload {:role "assistant" :content "new"}})
        (let [entry (compaction/store-branch-summary! store (:id session) "b" "c")
              context (sqlite/current-llm-context store (:id session))]
          (is (= "a" (get-in entry [:payload :from-id])))
          (is (= [(:id entry) "c" "b"]
                 [(:id (sqlite/leaf-entry store (:id session)))
                  (:parent-id entry)
                  (get-in entry [:payload :source-leaf-id])]))
          (is (= ["root" "new"] (mapv :content (take 2 context))))
          (is (str/includes? (:content (last context)) "assistant: old"))
          (is (= "user" (:role (last context)))))))))

(deftest file-tracking-accumulation-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "files")]
        (sqlite/append-entry! store (:id session)
                              {:type :custom
                               :payload {:content (apply str (repeat 120 "x"))
                                         :details {:files-read ["a.clj"]
                                                   :files-touched ["b.clj"]}}})
        (sqlite/append-entry! store (:id session)
                              {:type :custom
                               :payload {:content (apply str (repeat 120 "y"))
                                         :metadata {:read-files ["c.clj"]
                                                    :touched-files ["d.clj"]}}})
        (sqlite/append-entry! store (:id session)
                              {:type :message
                               :payload {:role "user" :content "keep"}})
        (let [result (compaction/compact-session! store (:id session)
                                                  {:max-context-tokens 40
                                                   :reserve-output-tokens 1
                                                   :keep-recent-tokens 1})
              history (get-in result [:payload :details :file-history])]
          (is (= ["a.clj" "c.clj"] (:files-read history)))
          (is (= ["b.clj" "d.clj"] (:files-touched history))))))))

(defn- write-oversized-history! [store sid]
  (sqlite/append-entry! store sid :message
                        {:role "user" :content (str "Unique rule: keep tests isolated. " (apply str (repeat 900 "x")))})
  (sqlite/append-entry! store sid :message
                        {:role "assistant"
                         :content [{:type :tool-call :id "call-1" :name "read" :arguments {}}]})
  (sqlite/append-entry! store sid :message
                        {:role "tool"
                         :content [{:type :tool-result :tool-call-id "call-1"
                                    :output-ref "ref-1" :content "tool evidence"}]})
  (sqlite/append-entry! store sid :message {:role "user" :content "first retained request"}))

(deftest successive-compactions-preserve-context-on-reopen
  (with-store
    (fn [store]
      (let [sid (:id (sqlite/create-session! store "replay"))]
        (write-oversized-history! store sid)
        (let [initial (compaction/compact-session!
                       store sid {:max-context-tokens 150 :reserve-output-tokens 0
                                  :keep-recent-tokens 25
                                  :summarizer-fn (constantly "Unique rule: keep tests isolated.")})]
          (is (true? (:compacted? initial)))
          (is (= ["ref-1"] (get-in initial [:payload :result-references])))
          (sqlite/append-entry! store sid :message
                                {:role "assistant" :content (apply str (repeat 1400 "y"))})
          (sqlite/append-entry! store sid :message {:role "user" :content "newest intent"})
          (let [prompt (atom nil)
                pack (context-pack/pack-context
                      {:branch-state (entries/branch-state store sid)
                       :messages (sqlite/current-llm-context store sid {:include-entry-id? true})
                       :config {:max-context-tokens 170 :reserve-output-tokens 0}
                       :summarizer-fn (fn [input]
                                        (reset! prompt (:prompt input))
                                        {:content "Unique rule: keep tests isolated. Prior request answered."
                                         :stop-reason :stop :model "test-model"})})
                result (compaction/commit-compaction! store sid (:compaction pack))]
            (is (str/includes? @prompt "Unique rule: keep tests isolated."))
            (is (str/includes? @prompt "first retained request"))
            (is (= (:id initial) (get-in result [:payload :previous-compaction-id])))
            (is (= ["ref-1"] (get-in result [:payload :result-references])))
            (is (= "test-model" (get-in result [:payload :summary-model])))
            (is (< (:tokens-after pack) (:tokens-before pack)))
            (let [reopened (sqlite/create-store {:path (:path store)})]
              (try
                (is (= (:messages pack)
                       (messages/messages->internal
                         (sqlite/current-llm-context reopened sid {:include-entry-id? true}))))
                (is (= "newest intent" (messages/content-text (last (:messages pack)))))
                (finally
                  (sqlite/close-store! reopened))))))))))

(deftest moving-the-leaf-during-summary-fences-the-commit
  (with-store
    (fn [store]
      (let [sid (:id (sqlite/create-session! store "race"))
            retained (write-oversized-history! store sid)
            initial-path (sqlite/branch-path store sid)
            result (compaction/compact-session!
                    store sid {:max-context-tokens 150 :reserve-output-tokens 0
                               :keep-recent-tokens 20
                               :summarizer-fn (fn [_]
                                                (sqlite/select-leaf! store sid (:id (first initial-path)))
                                                (sqlite/select-leaf! store sid (:id retained))
                                                "new summary")})]
        (is (= {:compacted? false :reason :stale-branch} result))
        (is (= initial-path (sqlite/branch-path store sid)))))))
