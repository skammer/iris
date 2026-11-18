(ns agent.persistence.session-entries-test
  (:require
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.common :as common]
   [agent.persistence.sqlite.sessions :as session-store]
   [agent.persistence.sqlite.sessions.entries :as entries]
   [agent.sessions.service :as sessions]
   [agent.tools.common.tool-results :as tool-results]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]))

(defn temp-db-path []
  (.getAbsolutePath (java.io.File/createTempFile "iris-entries-" ".db")))

(defn with-store [f]
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})]
    (try
      (f store)
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest append-entry-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "entries")
            entry (sqlite/append-entry! store (:id session) :custom {:x 1})]
        (is (= :custom (:type entry)))
        (is (= {:x 1} (:payload entry)))
        (is (= [(:id entry)] (mapv :id (sqlite/branch-path store (:id session)))))))))

(deftest branch-from-prior-entry-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "branch")
            a (sqlite/append-entry! store (:id session) :custom {:n 1})
            b (sqlite/append-entry! store (:id session) :custom {:n 2})
            c (sqlite/append-entry! store (:id session)
                                    {:type :custom
                                     :parent-id (:id a)
                                     :payload {:n 3}})]
        (is (= [(:id a) (:id c)]
               (mapv :id (sqlite/branch-path store (:id session)))))
        (is (= (:id b) (:id (sqlite/select-leaf! store (:id session) (:id b)))))
        (is (= [(:id a) (:id b)]
               (mapv :id (sqlite/branch-path store (:id session)))))))))

(deftest read-current-path-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "path")
            a (sqlite/append-entry! store (:id session) :message {:role "user" :content "hi"})
            b (sqlite/append-entry! store (:id session) :message {:role "assistant" :content "ok"})]
        (is (= [(:id a) (:id b)]
               (mapv :id (sqlite/branch-path store (:id session)))))
        (is (= [{:role "user" :content "hi"}
                {:role "assistant" :content "ok"}]
               (sqlite/current-llm-context store (:id session))))))))

(deftest message-entry-preserves-rich-content-blocks-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "media")
            blocks [{:type :text :text "look"}
                    {:type :image
                     :source {:type :base64
                              :media-type "image/jpeg"
                              :value "abcd"}
                     :alt "photo"}]
            message (sqlite/append-message! store (:id session) "user" "look"
                                            {:content-blocks blocks})]
        (is (= "look\nphoto" (:content message)))
        (is (= [{:role "user" :content [{:type "text" :text "look"}
                                         {:type "image"
                                          :source {:type "base64"
                                                   :media-type "image/jpeg"
                                                   :value "abcd"}
                                          :alt "photo"}]}]
               (sqlite/current-llm-context store (:id session))))))))

(deftest labels-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "labels")
            a (sqlite/append-entry! store (:id session) :custom {:n 1})
            _ (sqlite/append-entry! store (:id session)
                                    {:type :label
                                     :payload {:target-id (:id a)
                                               :label "keep"}})
            tree (sqlite/session-tree store (:id session))]
        (is (= "keep" (:label (first tree))))))))

(deftest custom-entries-ignored-custom-messages-included-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "ctx")]
        (sqlite/append-entry! store (:id session) :message {:role "user" :content "visible"})
        (sqlite/append-entry! store (:id session) :custom {:content "hidden"})
        (sqlite/append-entry! store (:id session) :custom_message {:content "injected"})
        (is (= [{:role "user" :content "visible"}
                {:role "user" :content "injected"}]
               (sqlite/current-llm-context store (:id session))))))))

(deftest current-llm-context-applies-latest-compaction-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "ctx")
            old (sqlite/append-entry! store (:id session) :message {:role "user" :content "old"})
            kept (sqlite/append-entry! store (:id session) :message {:role "user" :content "kept"})
            _ (sqlite/append-entry! store (:id session) :compaction {:summary "old summary"
                                                                     :first-kept-entry-id (:id kept)
                                                                     :tokens-before 100})
            after (sqlite/append-entry! store (:id session) :message {:role "assistant" :content "after"})]
        (is (= [{:role "user"
                 :content "Context summary for compacted earlier conversation:\nold summary"
                 :metadata {:context-summary {:kind "compaction"
                                              :first-kept-entry-id (:id kept)}}}
                {:role "user" :content "kept"}
                {:role "assistant" :content "after"}]
               (sqlite/current-llm-context store (:id session))))
        (is (= [(:id kept) (:id after)]
               (mapv :id (filter :id (sqlite/current-llm-context store
                                                                  (:id session)
                                                                  {:include-entry-id? true})))))
        (is (not-any? #(= (:id old) (:id %))
                      (sqlite/current-llm-context store
                                                  (:id session)
                                                  {:include-entry-id? true})))))))

(deftest linear-messages-migrate-to-entry-chain-test
  (with-store
    (fn [store]
      (let [session (sqlite/create-session! store "legacy")
            m1 (sqlite/append-message! store (:id session) "user" "one")
            m2 (sqlite/append-message! store (:id session) "assistant" "two")
            entries (sqlite/list-entries store (:id session))]
        (is (= 2 (count entries)))
        (is (= ["one" "two"] (mapv #(get-in % [:payload :content]) entries)))
        (is (= [(:id m1) (:id m2)] (mapv #(get-in % [:payload :message-id]) entries)))))))

(deftest selected-context-keeps-excluded-messages-out
  (with-store
    (fn [store]
      (let [sid (:id (sqlite/create-session! store "excluded"))
            a (sqlite/append-entry! store sid :message {:role "user" :content "kept"})
            _ (sqlite/append-entry! store sid :message {:role "user" :content "queued" :excluded-from-context? true})
            b (sqlite/append-entry! store sid :message {:role "assistant" :content "answer"})]
        (is (= [{:role "user" :content "kept"} {:role "assistant" :content "answer"}]
               (sqlite/current-llm-context store sid)))
        (sqlite/select-leaf! store sid (:id a))
        (is (= [{:role "user" :content "kept"}] (sqlite/current-llm-context store sid)))
        (sqlite/select-leaf! store sid (:id b))
        (is (= 2 (count (sqlite/current-llm-context store sid))))))))

(deftest branch-mutations-reject-foreign-entries
  (with-store
    (fn [store]
      (let [session (:id (sqlite/create-session! store "local"))
            other-session (:id (sqlite/create-session! store "other"))
            local (sqlite/append-entry! store session :message {:role "user" :content "current"})
            foreign (sqlite/append-entry! store other-session :message {:role "user" :content "other"})
            state (entries/branch-state store session)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Session entry not found"
                              (sqlite/append-entry! store session {:type :message
                                                                  :parent-id (:id foreign)
                                                                  :payload {:role "user" :content "bad parent"}})))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Session entry not found"
                              (sessions/select-leaf! {:store store} session (:id foreign)
                                                     {:branch-summary? true})))
        (is (= [local] (sqlite/list-entries store session)))
        (is (= 1 (count (sqlite/list-messages store session))))
        (is (= state (entries/branch-state store session)))
        (is (= {:compacted? false :reason :invalid-boundary}
               (entries/commit-compaction! store session
                                           {:branch-state state :first-kept-entry-id (:id foreign)
                                            :summary "foreign cut"})))
        (is (= {:compacted? false :reason :invalid-boundary}
               (entries/commit-compaction! store session
                                           {:branch-state state :summary "missing cut"})))))))

(deftest malformed-persisted-compaction-is-ignored
  (with-store
    (fn [store]
      (let [sid (:id (sqlite/create-session! store "invalid cuts"))
            old (sqlite/append-entry! store sid :message {:role "user" :content "old"})
            retained (sqlite/append-entry! store sid :message {:role "user" :content "retain"})
            valid (sqlite/append-entry! store sid :compaction
                                        {:first-kept-entry-id (:id retained) :summary "valid summary"})]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid session compaction"
                              (sqlite/append-entry! store sid :compaction {:summary "missing cut"})))
        ;; Bypass the new write guard to represent an already persisted row.
        (common/with-transaction
          store
          (fn [conn]
            (let [invalid (entries/insert-entry-row! conn
                                                    {:type :compaction :session-id sid :parent-id (:id valid)
                                                     :payload {:first-kept-entry-id "missing"
                                                               :summary "invalid summary"}})]
              (entries/upsert-leaf! conn sid (:id invalid) (:created-at invalid)))))
        (is (= [(:id old) (:id retained) (:id valid)]
               (mapv :id (take 3 (sqlite/branch-path store sid)))))
        (is (= ["Context summary for compacted earlier conversation:\nvalid summary" "retain"]
               (mapv :content (sqlite/current-llm-context store sid))))))))

(deftest branch-edits-wait-until-request-ownership-ends
  (with-store
    (fn [store]
      (let [sid (:id (sqlite/create-session! store "owned branch"))
            older (sqlite/append-entry! store sid :message {:role "user" :content "older"})
            latest (sqlite/append-entry! store sid :message {:role "user" :content "active"})
            runtimes (atom {sid {:active {:request-id "running"}}})
            system {:store store
                    :chat-service {:manager-lock (Object.)
                                   :accepting? (atom true)
                                   :stopping? (atom false)
                                   :session-runtimes runtimes}}]
        (doseq [mutate [#(sessions/select-leaf! system sid (:id older) {:branch-summary? true})
                        #(sessions/append-entry! system sid {:type :custom :payload {}})
                        #(sessions/compact! system sid)]]
          (is (= :session-busy (try (mutate) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
        (is (= (:id latest) (:id (sqlite/leaf-entry store sid))))
        (reset! runtimes {})
        (is (= (:id older) (get-in (sessions/select-leaf! system sid (:id older) {}) [:entry :id])))))))

(deftest fork-copies-only-the-selected-lineage-and-preserves-result-ownership
  (with-store
    (fn [store]
      (let [system {:store store}
            source (:id (sqlite/create-session! store "source"))
            other (:id (sqlite/create-session! store "other"))
            foreign (sqlite/append-entry! store other :message {:role "user" :content "foreign"})
            root (sqlite/append-entry! store source :message {:role "user" :content "old instruction"})
            _ (sqlite/append-entry! store source :message
                                    {:role "assistant" :tool-calls [{:id "old-call" :name "read" :arguments {}}]})
            reference "9c4e5122-29a2-480c-a51f-011994f2940b"
            _ (sqlite/append-entry! store source :message
                                    {:role "tool" :content [{:type :tool-result :tool-call-id "old-call"
                                                             :content "source preview" :output-ref reference}]})
            kept (sqlite/append-entry! store source :message
                                       {:role "user" :content "latest selected intent"
                                        :metadata {:request-id "old-request"}})
            summary (sqlite/append-entry! store source :compaction
                                          {:summary "Keep the earlier instruction."
                                           :first-kept-entry-id (:id kept)
                                           :result-references [reference]})
            _ (sqlite/append-entry! store source {:type :message :parent-id (:id root) :select-leaf? false
                                                    :payload {:role "assistant" :content "departed"}})
            _ (session-store/upsert-channel-session-mapping!
               store {:source :telegram :external-chat-id "test-chat" :session-id source})
            count-before (session-store/count-sessions store)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Session ancestry is incomplete"
                              (sessions/fork! system source {:entry-id (:id foreign)})))
        (is (= count-before (session-store/count-sessions store)))
        (let [fork (sessions/fork! system source {:title "forked"})
              sid (:id fork)
              path (sqlite/branch-path store sid)
              context (sqlite/current-llm-context store sid)
              tool-entry (first (filter #(= "tool" (get-in % [:payload :role])) path))
              expected [{:session-id source :result-id reference}]]
          (is (not= source sid))
          (is (= "forked" (:title fork)))
          (is (= {:session-id source :entry-id (:id summary)} (get-in fork [:metadata :forked-from])))
          (is (= (:id summary) (:id (sqlite/leaf-entry store source))))
          (is (= source (:session-id (sqlite/get-channel-session-mapping store :telegram "test-chat"))))
          (is (= ["user" "assistant" "tool" "user"] (mapv :role (sqlite/list-messages store sid))))
          (is (nil? (get-in tool-entry [:payload :content-blocks 0 :output-ref])))
          (is (= expected (get-in tool-entry [:payload :metadata :inherited-result-references])))
          (is (not-any? #(= "old-request" (get-in % [:payload :metadata :request-id])) path))
          (is (= expected (get-in (first context) [:metadata :context-summary :inherited-result-references])))
          (is (nil? (get-in (first context) [:metadata :context-summary :result-references])))
          (is (.contains ^String (:content (first context)) "Open that session to recover it."))
          (is (= "latest selected intent" (:content (last context)))))))))

(deftest inherited-result-remains-readable-only-from-its-owner
  (with-store
    (fn [store]
      (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                         "iris-fork-result-" (make-array java.nio.file.attribute.FileAttribute 0)))
            source (:id (sqlite/create-session! store "result owner"))]
        (try
          (let [result-id (tool-results/save! (.getPath dir) source
                                              #(.write ^java.io.Writer % "source-only bytes"))
                _ (sqlite/append-entry! store source :message
                                        {:role "tool" :content [{:type :tool-result :tool-call-id "call"
                                                                 :output-ref result-id :content "preview"}]})
                fork (:id (sessions/fork! {:store store} source {}))]
            (is (= "source-only bytes" (:content (tool-results/read-result (.getPath dir) source {:result_id result-id}))))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Result not found in this session"
                                  (tool-results/read-result (.getPath dir) fork {:result_id result-id}))))
          (finally
            (doseq [file (reverse (file-seq dir))]
              (io/delete-file file true))))))))
