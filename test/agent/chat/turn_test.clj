(ns agent.chat.turn-test
  "Characterization tests for agent.chat.turn/run-turn! at the seam used by
   agent.chat.queue. These pin the turn contract (result shape, persistence,
   event vocabulary, subscribers, approvals, recall, fallback) so the turn
   composition can be reshaped behind them."
  (:require
   [agent.chat.test-support :as chat-test]
   [agent.chat.service :as chat-service]
   [agent.chat.turn :as turn]
   [agent.llm.messages :as llm-messages]
   [agent.memory.core :as memory]
   [agent.persistence.sqlite :as sqlite]
   [agent.runtime.approval-wait :as approval-wait]
   [agent.runtime.compaction :as compaction]
   [agent.runtime.messages :as runtime-messages]
   [agent.sessions.service :as sessions]
   [agent.system.components :as components]
   [agent.telegram.sessions :as telegram-sessions]
   [agent.test.chat-harness :as harness]
   [agent.tools.common.memory :as memory-tools]
   [agent.tools.common.context :as context-tool]
   [agent.tools.core :as tools]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]])
  (:import
   (java.time Duration Instant)))
;; Reuse the chat-test system builder and response helpers instead of
;; duplicating them; they are private there, so go through the vars.

(def ^:private test-system @#'chat-test/test-system)
(def ^:private tool-call-response @#'chat-test/tool-call-response)
(def ^:private temp-dir @#'chat-test/temp-dir)

(defn- no-extractor [config]
  (assoc-in config [:memory :notes :extractor :enabled] false))

(defn- message-text [message]
  (llm-messages/content-text message))

(defn- session-events
  "Session events oldest-first (list-events returns newest-first)."
  [system session-id]
  (vec (reverse (sqlite/list-events (:store system)
                                    {:entity-type :session
                                     :entity-id session-id
                                     :limit 200}))))

(defn- ordered-subseq? [needle haystack]
  (loop [needle (seq needle)
         haystack (seq haystack)]
    (cond
      (nil? needle) true
      (nil? haystack) false
      (= (first needle) (first haystack)) (recur (next needle) (next haystack))
      :else (recur needle (next haystack)))))

(defn- invoke-requests [requests]
  (filterv #(= :invoke (:mode %)) requests))

(defn- first-invoke-messages [requests]
  (get-in (first (invoke-requests requests)) [:request :messages]))

(defn- compaction-fixture [window limit]
  (let [meter (atom {})
        requests (atom [])
        provider (assoc (chat-test/->PlannerProvider (atom ["Evidence preserved."]) requests)
                        :config {:type :ollama :context-window window :max-output-tokens 8192})
        pack (#'turn/context-pack-fn {:config {:llm {:active-provider :ollama}}}
              {:model "test" :provider-config provider :tool-context {:context-meter meter}
               :compaction-config {:max-context-tokens limit :reserve-output-tokens 256}})
        registry (tools/register-tool (tools/create-registry) (context-tool/create-tool))]
    {:requests requests
     :pack #(pack {:model "test" :messages % :step 1})
     :control #(tools/execute-tool registry :context % {:permissions #{} :context-meter meter})}))

(defn- long-task [evidence]
  [{:role "user" :content "Original task"}
   {:role "assistant" :content [{:type :thinking :text "private reasoning"}
                                {:type :tool-call :id "a" :name "read" :arguments {:path "evidence.md"}}]}
   {:role "tool" :content [{:type :tool-result :tool-call-id "a" :output-ref "stored"
                            :content evidence}]}
   {:role "assistant" :content [{:type :tool-call :id "b" :name "read" :arguments {}}]}
   {:role "tool" :content [{:type :tool-result :tool-call-id "b" :content "Latest result"}]}])

(deftest automatic-compaction-sees-the-full-tool-result
  (let [{:keys [requests pack]} (compaction-fixture 64000 9000)
        evidence (str (apply str (repeat 24000 "я")) "\n  decisive evidence at the end")
        packed (pack (long-task evidence))
        request (:request (first @requests))
        prompt (message-text (last (:messages request)))]
    (is (= 1 (count @requests)))
    (is (= 4096 (:max-tokens request)))
    (is (str/includes? prompt evidence))
    (is (str/includes? prompt "evidence.md"))
    (is (not (str/includes? prompt "private reasoning")))
    (is (= [:summarize-prefix] (mapv :action (:decisions packed))))
    (is (= :model (get-in packed [:decisions 0 :source])))
    (is (:ephemeral-compaction? packed))
    (is (= "Original task" (message-text (first (:messages packed)))))
    (is (str/includes? (message-text (second (:messages packed))) "stored"))
    (is (= "Latest result" (message-text (last (:messages packed)))))))

(deftest context-summary-is-consumed-once-without-an-extra-model-call
  (let [{:keys [requests pack control]} (compaction-fixture 64000 64000)
        task (long-task (apply str (repeat 16000 "x")))
        checkpoint "Read evidence.md. Keep the existing deployment and verify the date."]
    (is (empty? (:decisions (pack task))))
    (doseq [bad ["  " (apply str (repeat 17000 "x"))]]
      (is (thrown? clojure.lang.ExceptionInfo (control {:action "compact" :summary bad}))))
    (is (= {:requested true} (control {:action "compact" :summary checkpoint})))
    (is (not (contains? (control {:action "meter"}) :requested-summary)))
    (let [packed (pack task)]
      (is (= :agent (get-in packed [:decisions 0 :source])))
      (is (str/includes? (message-text (:meter-message packed)) "compact applied"))
      (is (pos? (get-in (control {:action "meter"}) [:compaction :saved-tokens])))
      (is (str/includes? (message-text (second (:messages packed))) checkpoint))
      (is (empty? (:decisions (pack task))))
      (is (empty? @requests)))
    (is (nil? (:compaction (control {:action "meter"}))))
    (control {:action "compact"})
    (is (= :model (get-in (pack task) [:decisions 0 :source])))
    (is (= 1 (count @requests)))))

(deftest telegram-turn-receives-recent-dialogue-and-can-retrieve-older-messages
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider (atom ["Continued." "Internal reply." "Retrieved if needed."]) requests)
        base (test-system path provider no-extractor)
        store (:store base)
        registry (-> (:tool-registry base)
                     (tools/register-tool (memory-tools/create-message-search-tool {:store store}))
                     (tools/register-tool (memory-tools/create-message-get-tool {:store store})))
        system (assoc base :tool-registry registry)
        chat {:id 100 :thread-id 5 :title "Project"}
        policy {:mode :idle :idle-minutes 60}
        start (Instant/parse "2026-01-01T10:00:00Z")]
    (try
      (let [previous (:session-id (telegram-sessions/ensure-session! store chat policy start))
            older (sqlite/append-message! store previous "user" "Use the cerulean shade.")
            _ (dotimes [n 12] (sqlite/append-message! store previous "user" (str "Earlier line " n)))
            _ (sqlite/append-message! store previous "user" (apply str (repeat 4000 "ж")))
            _ (sqlite/append-message! store previous "user" "Make the button wider.")
            _ (sqlite/append-message! store previous "assistant" ""
                                      {:content-blocks [{:type :thinking :text "private reasoning marker"}
                                                        {:type :tool-call :id "call" :name :edit
                                                         :arguments {:file "private arguments marker"}}
                                                        {:type :text :text "intermediate marker"}]})
            _ (sqlite/append-message! store previous "assistant" "I widened the button.")
            _ (sqlite/append-message! store previous "tool" "private tool result marker")
            other (:session-id (telegram-sessions/ensure-session! store (assoc chat :thread-id 8) policy start))
            _ (sqlite/append-message! store other "user" "unrelated topic marker")
            now (.plusSeconds start 7200)
            session-id (:session-id (telegram-sessions/ensure-session! store chat policy now))
            _ (telegram-sessions/ensure-session! store chat policy (.plusSeconds now 1))
            opts {:session-id session-id :messages [{:role "user" :content "What changed?"}]
                  :skip-memory? true}]
        (turn/run-turn! system (assoc opts :submission-scope :telegram))
        (let [sent (str/join "\n" (map message-text (first-invoke-messages @requests)))
              offered (set (map #(get-in % [:function :name])
                                (get-in (first (invoke-requests @requests)) [:request :tools])))
              context {:permissions #{:memory-read} :session-id session-id}]
          (is (every? offered ["message_search" "message_get"]))
          (is (str/includes? sent (str "session-id " previous)))
          (is (str/includes? sent "[Earlier text omitted]"))
          (is (str/includes? sent "жжж"))
          (is (str/includes? sent "Make the button wider."))
          (is (str/includes? sent "I widened the button."))
          (doseq [text ["intermediate marker" "private reasoning marker" "private arguments marker" "private tool result marker"
                        "unrelated topic marker" "cerulean" "Session reset after inactivity."]]
            (is (not (str/includes? sent text))))
          (is (str/includes? (tools/execute-tool registry :message_search
                                                 {:query "cerulean" :session-id previous} context)
                             (str "message #" (:id older))))
          (is (str/ends-with? (tools/execute-tool registry :message_get
                                                {:id (:id older) :session-id previous} context)
                             "Use the cerulean shade.")))
        (reset! requests [])
        (turn/run-turn! system (assoc opts :submission-scope :web))
        (is (not (str/includes? (str/join "\n" (map message-text (first-invoke-messages @requests)))
                               "Make the button wider.")))
        (reset! requests [])
        (turn/run-turn! (assoc-in system [:config :chat :compaction :budgets :memory] 1)
                        (assoc opts :submission-scope :telegram))
        (let [sent (str/join "\n" (map message-text (first-invoke-messages @requests)))]
          (is (str/includes? sent (str "session-id " previous)))
          (is (str/includes? sent "Make the button wider."))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest run-turn-plain-completion-contract-test
  (let [path (harness/temp-db-path)
        responses (atom ["done"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-plain")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "hello"}]})
            messages (sqlite/list-messages (:store system) (:id session))
            events (session-events system (:id session))
            final-end (last (filter #(and (= "message-end" (:event-type %))
                                          (get-in % [:payload :final?]))
                                    events))]
        (is (= "done" (:content result)))
        (is (= :completed (:stop-reason result)))
        (is (string? (:request-id result)))
        (is (false? (:stream? result)))
        (is (vector? (:trace result)))
        (is (map? (:usage result)))
        (is (= {:role "assistant" :content "done"} (last (:final-messages result))))
        (is (= ["user" "assistant"] (mapv :role messages)))
        (is (= ["hello" "done"] (mapv :content messages)))
        (is (ordered-subseq? ["agent-start" "turn-start" "message-start"
                              "turn-end" "message-end" "agent-end"]
                             (mapv :event-type events)))
        (is (= "assistant" (get-in final-end [:payload :role])))
        (is (= "done" (get-in final-end [:payload :content]))))
      (finally
        (io/delete-file path true)))))

(deftest explicit-prompt-template-keeps-original-transcript-and-source-revision
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider (atom ["Reviewed."]) requests)
        system (test-system path provider no-extractor)
        session-id (:id (sessions/create-session! system "Template"))
        original "/template review Check the literal {{request}}"]
    (try
      (is (= :completed (:stop-reason (turn/run-turn!
                                       system {:session-id session-id
                                               :messages [{:role "user" :content original}]}))))
      (is (= original (:content (first (sqlite/list-messages (:store system) session-id)))))
      (is (some #(and (str/includes? % "evidence-backed findings")
                      (str/includes? % "Check the literal {{request}}"))
                (map message-text (first-invoke-messages @requests))))
      (is (some #(and (= "review" (:name %)) (re-matches #"[0-9a-f]{64}" (:resource-revision %)))
                (mapcat (fn [event] (map :source (get-in event [:payload :sections])))
                        (session-events system session-id))))
      (finally
        (sqlite/close-store! (:store system))
        (io/delete-file path true)))))

(deftest run-turn-generates-title-for-blank-session-test
  (let [path (harness/temp-db-path)
        responses (atom ["done" "Debugging auth 500"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system nil)]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "debug auth 500"}]})
            _ (is (chat-service/await-drained! (:chat-service system) 3000))
            updated (sqlite/get-session (:store system) (:id session))
            title-request (second (invoke-requests @requests))
            events (session-events system (:id session))]
        (is (= "done" (:content result)))
        (is (= "Debugging auth 500" (:title updated)))
        (is (= 2 (count (invoke-requests @requests))))
        (is (true? (get-in title-request [:request :metadata :chat-title])))
        (is (ordered-subseq? ["session.created" "agent-start" "turn-start"
                              "message-start" "turn-end" "message-end"
                              "agent-end" "session.title.updated"]
                             (mapv :event-type events))))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-keeps-explicit-session-title-test
  (let [path (harness/temp-db-path)
        responses (atom ["done"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "Manual title")]
    (try
      (turn/run-turn! system {:session-id (:id session)
                              :messages [{:role "user" :content "debug auth 500"}]})
      (is (= "Manual title"
             (:title (sqlite/get-session (:store system) (:id session)))))
      (is (= 1 (count (invoke-requests @requests))))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-threads-request-id-through-persistence-and-events-test
  (let [path (harness/temp-db-path)
        responses (atom ["done"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-request-id")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "hello"}]
                                           :request-id "req-fixed"})
            [user-msg assistant-msg] (sqlite/list-messages (:store system) (:id session))
            turn-events (remove #(= "session.created" (:event-type %))
                                (session-events system (:id session)))]
        (is (= "req-fixed" (:request-id result)))
        (is (= "req-fixed" (get-in user-msg [:metadata :request-id])))
        (is (= "req-fixed" (get-in assistant-msg [:metadata :request-id])))
        (is (seq turn-events))
        (is (every? #(= "req-fixed" (:request-id %)) turn-events)))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-skips-user-persistence-when-message-pre-persisted-test
  (let [path (harness/temp-db-path)
        responses (atom ["done"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-no-persist-user")
        user-row (sqlite/append-message! (:store system) (:id session) "user" "already there")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "already there"}]
                                           :persist-user? false
                                           :user-message user-row})
            messages (sqlite/list-messages (:store system) (:id session))]
        (is (= "done" (:content result)))
        (is (= ["user" "assistant"] (mapv :role messages)))
        (is (= ["already there" "done"] (mapv :content messages))))
      (finally
        (io/delete-file path true)))))

(deftest magi-context-carries-user-request-and-recent-messages-test
  (let [ctx (@#'turn/magi-context
             {:session-id "session-1"
              :request-id "request-1"
              :prompt "curl my public ip"
              :history [{:role "system" :content "hidden"}
                        {:role "user" :content "curl my public ip"}
                        {:role "assistant" :content "I will check"}
                        {:role "tool" :content "blocked"}]})]
    (is (= "session-1" (:session-id ctx)))
    (is (= "request-1" (:request-id ctx)))
    (is (= "curl my public ip" (:user-request ctx)))
    (is (= [{:role "user" :content "curl my public ip"}
            {:role "assistant" :content "I will check"}
            {:role "tool" :content "blocked"}]
           (:recent-messages ctx)))))

(deftest run-turn-tool-call-turn-persists-protocol-and-notifies-callback-test
  (let [path (harness/temp-db-path)
        responses (atom [(tool-call-response "call_fs_1" :read {:path "deps.edn"})
                         "listed"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-tools")
        tool-calls (atom [])]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "list files"}]
                                           :on-tool-call #(swap! tool-calls conj %)})
            messages (sqlite/list-messages (:store system) (:id session))
            assistant-tool-call (some #(when (seq (:tool-calls %)) %) messages)
            tool-msg (some #(when (= "tool" (:role %)) %) messages)
            tool-end (some #(when (= "tool-execution-end" (:event-type %)) %)
                           (session-events system (:id session)))]
        (let [wire (get-in (second (invoke-requests @requests)) [:request :messages])]
          (is (str/includes? (message-text (last wire)) "[iris] step 2/"))
          (is (= "tool" (:role (last (butlast wire)))))
          (is (not-any? #(str/includes? (:content %) "[iris] step") messages)))
        (is (= "listed" (:content result)))
        (is (= :completed (:stop-reason result)))
        (is (= ["user" "assistant" "tool" "assistant"] (mapv :role messages)))
        (is (= "read" (:name (first (:tool-calls assistant-tool-call)))))
        (is (= "call_fs_1" (:id (first (:tool-calls assistant-tool-call)))))
        (is (= "call_fs_1" (:tool-call-id tool-msg)))
        (is (= "listed" (:content (last messages))))
        (is (= ["read"]
               (mapv #(some-> (get-in % [:receipt :tool-name]) name) @tool-calls)))
        (is (= "read" (get-in tool-end [:payload :receipt :tool-name]))))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-approval-required-creates-pending-request-with-default-ttl-test
  (let [path (harness/temp-db-path)
        responses (atom [(tool-call-response :bash {:command "whoami"})])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider
                            #(-> %
                                 no-extractor
                                 (assoc-in [:tools :permissions :chat] [:shell-exec])))
        session (sessions/create-session! system "turn-approval")
        before (Instant/now)]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "run shell"}]})
            approvals (sqlite/list-tool-approvals (:store system) {:status "pending"})
            approval (first approvals)
            ttl-seconds (.getSeconds (Duration/between before
                                                       (Instant/parse (:expires-at approval))))
            messages (sqlite/list-messages (:store system) (:id session))]
        (is (= :approval-required (:stop-reason result)))
        (is (re-find #"approval_id=" (:content result)))
        (is (seq (:approvals result)))
        (is (= 1 (count approvals)))
        (is (= "bash" (:tool-name approval)))
        (is (= (:id session) (:requested-by approval)))
        (is (= "Agent requested bash" (:reason approval)))
        (is (= {:phase :waiting :session-id (:id session) :request-id (:request-id result) :step 0}
               (select-keys (approval-wait/public-state (:store system) (:id approval))
                            [:phase :session-id :request-id :step])))
        ;; default TTL is [:tools :approvals :ttl-seconds] = 900
        (is (<= 895 ttl-seconds 960))
        (is (str/starts-with? (:content (last messages))
                              "Tool approval required: bash approval_id="))
        (is (= "assistant" (:role (last messages)))))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-injects-recalled-vault-notes-into-planner-request-test
  (let [path (harness/temp-db-path)
        root (temp-dir)
        note-file (io/file root "preferences/tabs.md")
        responses (atom ["done"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider #(-> %
                                               no-extractor
                                               (assoc-in [:memory :vault :paths] [(.getAbsolutePath root)])))
        session (sessions/create-session! system "turn-recall")]
    (try
      (.mkdirs (.getParentFile note-file))
      (spit note-file
            (str "---\n"
                 "id: mem_tabs\n"
                 "type: Preference\n"
                 "title: Tabs over spaces\n"
                 "iris:\n"
                 "  scope: global\n"
                 "  status: approved\n"
                 "---\n\n"
                 "# Tabs over spaces\n\n"
                 "User prefers tabs over spaces.\n"))
      (memory/reindex-vault! (:memory-service system))
      (turn/run-turn! system {:session-id (:id session)
                              :messages [{:role "user" :content "tabs"}]})
      (let [planner-messages (first-invoke-messages @requests)
            memory-msg (some #(when (str/starts-with? (message-text %)
                                                      "Relevant memory JSON: ")
                                %)
                             planner-messages)
            recalled (some #(when (= "memory-recalled" (get-in % [:payload :kind])) %)
                           (session-events system (:id session)))]
        (is (some? memory-msg))
        (is (str/includes? (message-text memory-msg) "tabs over spaces"))
        (is (= "tabs" (get-in recalled [:payload :query])))
        (is (= 1 (get-in recalled [:payload :surface-counts :vault-chunks]))))
      (finally
        (io/delete-file root true)
        (io/delete-file path true)))))

(deftest run-turn-orders-context-injectors-before-history-test
  (let [path (harness/temp-db-path)
        root (temp-dir)
        skill-dir (io/file root "review")
        _ (.mkdirs skill-dir)
        _ (spit (io/file skill-dir "SKILL.md")
                "---\nname: review\ndescription: Review code\n---\n# Review\n\nUse review checklist.")
        responses (atom ["done"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system0 (test-system path provider
                             #(-> %
                                  no-extractor
                                  (assoc-in [:iris :context] "IRIS CONTEXT")
                                  (assoc-in [:skills :dirs] [(.getAbsolutePath root)])))
        system (assoc system0 :skills-registry (components/create-skills-registry
                                                (:skills (:config system0))))
        session (sessions/create-session! system "turn-injectors")]
    (try
      (sqlite/set-session-active-mode! (:store system) (:id session) "code")
      (turn/run-turn! system {:session-id (:id session)
                              :messages [{:role "user" :content "please /review this"}]})
      (let [planner-messages (first-invoke-messages @requests)]
        (is (str/includes? (message-text (nth planner-messages 0)) "tool-calling loop"))
        (is (= "IRIS CONTEXT" (message-text (nth planner-messages 1))))
        (is (str/includes? (message-text (nth planner-messages 2)) "## Coding Mode"))
        (is (str/includes? (message-text (nth planner-messages 3)) "Use review checklist."))
        (is (not-any? #(str/starts-with? (message-text %) "Relevant memory JSON: ") planner-messages))
        (is (= "user" (:role (last planner-messages))))
        (is (= "please /review this" (message-text (last planner-messages)))))
      (finally
        (sqlite/close-store! (:store system))
        (io/delete-file (io/file skill-dir "SKILL.md") true)
        (.delete skill-dir)
        (.delete root)
        (io/delete-file path true)))))

(deftest run-turn-uses-only-request-context-compaction-test
  (let [path (harness/temp-db-path)
        responses (atom ["done"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-compaction")
        calls (atom [])]
    (try
      (with-redefs [compaction/auto-compact! (fn [& args]
                                               (swap! calls conj args)
                                               nil)]
        (turn/run-turn! system {:session-id (:id session)
                                :messages [{:role "user" :content "hello"}]}))
      (is (empty? @calls))
      (is (= "hello" (-> @requests first :request :messages last message-text)))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-streams-coalesced-deltas-and-clears-streaming-state-test
  (let [path (harness/temp-db-path)
        responses (atom [{:content "Hello world"
                          :stream-chunks ["Hello" " " "world"]}])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-stream")
        deltas (atom [])]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "hi"}]
                                           :on-delta #(swap! deltas conj %)})]
        (is (= "Hello world" (:content result)))
        (is (true? (:stream? result)))
        (is (some? (get-in (first (invoke-requests @requests))
                           [:request :on-content-delta])))
        (is (= ["Hello" " world"] @deltas))
        (is (nil? (chat-service/streaming-state system (:id session)))))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-records-streaming-callback-failure-and-completes-test
  (let [path (harness/temp-db-path)
        responses (atom [{:content "done"
                          :stream-chunks ["partial"]}])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-callback-failure")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "hello"}]
                                           :on-delta (fn [_]
                                                       (throw (ex-info "delta callback failed"
                                                                       {:type :callback-down})))})
            failures (filter #(= "chat.operation.failed" (:event-type %))
                             (session-events system (:id session)))]
        (is (= "done" (:content result)))
        (is (= ["streaming-callback"]
               (mapv #(get-in % [:payload :operation]) failures)))
        (is (= "delta callback failed" (get-in (first failures) [:payload :message])))
        (is (= "callback-down" (get-in (first failures) [:payload :type]))))
      (finally
        (io/delete-file path true)))))

(deftest final-message-publication-failure-keeps-the-durable-answer
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider (atom ["Persisted answer."]) requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "Observer failure")
        prior-sink (:event-sink system)
        modified (assoc system :event-sink
                        (fn [event]
                          (if (and (= :message-end (:event-type event)) (get-in event [:payload :final?]))
                            (throw (ex-info "observer disconnected" {}))
                            (when prior-sink (prior-sink event)))))]
    (try
      (let [result (turn/run-turn! modified {:session-id (:id session)
                                             :messages [{:role "user" :content "Finish the task"}]})]
        (is (= :completed (:stop-reason result)))
        (is (= ["Finish the task" "Persisted answer."]
               (mapv :content (sqlite/list-messages (:store system) (:id session)))))
        (is (= 1 (count (invoke-requests @requests)))))
      (finally
        (sqlite/close-store! (:store system))
        (io/delete-file path true)))))

(deftest run-turn-fallback-recovers-when-planner-throws-test
  (let [path (harness/temp-db-path)
        ;; First invoke (the planner step) throws; the second invoke is the
        ;; fallback completion issued by fallback-content!.
        responses (atom [(delay (throw (ex-info "planner boom" {:type :planner-down})))
                         "recovered by fallback"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-fallback")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "hello"}]})
            messages (sqlite/list-messages (:store system) (:id session))
            events (session-events system (:id session))
            fallback-start (some #(when (and (= "message-start" (:event-type %))
                                             (get-in % [:payload :fallback?]))
                                    %)
                                 events)]
        (is (= "recovered by fallback" (:content result)))
        (is (true? (:fallback? result)))
        (is (= :completed (:stop-reason result)))
        (is (not (:error? result)))
        (is (= ["hello" "recovered by fallback"] (mapv :content messages)))
        (is (= "planner boom" (get-in fallback-start [:payload :reason])))
        (is (some #(and (= "agent-end" (:event-type %))
                        (true? (get-in % [:payload :fallback?]))
                        (= "completed" (get-in % [:payload :stop-reason])))
                  events)))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-streaming-fallback-emits-normal-content-test
  (let [path (harness/temp-db-path)
        responses (atom [(delay (throw (ex-info "planner boom" {:type :planner-down})))
                         {:content "recovered by fallback"
                          :stream-chunks ["recovered " "by fallback"]}])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-streaming-fallback")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "hello"}]
                                           :stream? true})
            deltas (->> (session-events system (:id session))
                        (filter #(and (= "message-update" (:event-type %))
                                      (contains? (:payload %) :delta)))
                        (mapv #(get-in % [:payload :delta])))]
        (is (= "recovered by fallback" (:content result)))
        (is (= "recovered by fallback" (apply str deltas)))
        (is (true? (:fallback? result)))
        (is (not (:error? result))))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-error-result-when-planner-and-fallback-fail-test
  (let [path (harness/temp-db-path)
        provider (chat-test/->FailingProvider)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-failing")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "hello"}]})
            messages (sqlite/list-messages (:store system) (:id session))
            events (session-events system (:id session))]
        (is (true? (:error? result)))
        (is (= :error (:stop-reason result)))
        (is (str/includes? (:content result) "Chat failed: LLM request failed: 400"))
        (is (= "LLM request failed: 400" (:initial-error result)))
        (is (= ["user" "assistant"] (mapv :role messages)))
        (is (= (:content result) (:content (last messages))))
        (is (some #(and (= "agent-end" (:event-type %))
                        (= "error" (get-in % [:payload :stop-reason]))
                        (true? (get-in % [:payload :fallback?])))
                  events)))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-fallback-does-not-leak-dsml-tool-markup-test
  (let [path (harness/temp-db-path)
        leaked (str "<｜｜DSML｜｜tool_calls>"
                    "<｜｜DSML｜｜invoke name=\"homeassistant\">"
                    "<｜｜DSML｜｜parameter name=\"action\">get_state</｜｜DSML｜｜parameter>"
                    "</｜｜DSML｜｜invoke>"
                    "</｜｜DSML｜｜tool_calls>")
        responses (atom [(delay (throw (ex-info "LLM request failed: 503"
                                                {:type :http-error :status 503})))
                         {:content ""
                          :tool-calls [{:id "dsml_call"
                                        :type "function"
                                        :function {:name "homeassistant"
                                                   :arguments "{\"action\":\"get_state\"}"}}]
                          :stream-chunks ["<｜" "｜DSML｜｜tool_calls>" leaked]}])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-fallback-dsml")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "report"}]
                                           :stream? true})
            messages (sqlite/list-messages (:store system) (:id session))
            fallback-request (second (invoke-requests @requests))]
        (is (true? (:error? result)))
        (is (= :error (:stop-reason result)))
        (is (str/starts-with? (:content result) "Chat failed: LLM request failed: 503"))
        (is (str/includes? (:content result) "Fallback response attempted tool calls"))
        (is (some #(and (= "agent-end" (:event-type %))
                        (= "LLM request failed: 503" (get-in % [:payload :initial-error]))
                        (str/includes? (get-in % [:payload :fallback-error] "")
                                       "Fallback response attempted tool calls"))
                  (session-events system (:id session))))
        (is (not-any? #(str/includes? (str (:content %)) "DSML") messages))
        (is (str/includes? (message-text (first (get-in fallback-request [:request :messages])))
                           "Do not call tools")))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-continues-after-string-tool-result-test
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider
                  (atom [(tool-call-response :skills_read {:value 1}) "skill loaded"])
                  requests)
        system (assoc (test-system path provider no-extractor)
                      :tool-registry (chat-test/custom-registry
                                      (chat-test/custom-tool
                                       :skills_read (fn [_ _] "skill instructions")
                                       {:operation :observe})))
        session (sessions/create-session! system "string tool result")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                          :messages [{:role "user" :content "read skill"}]})
            second-messages (get-in (second (invoke-requests @requests)) [:request :messages])]
        (is (= "skill loaded" (:content result)))
        (is (not (:fallback? result)))
        (is (= 2 (count (invoke-requests @requests))))
        (is (some #(and (= "tool" (:role %))
                        (str/includes? (message-text %) "skill instructions")) second-messages)))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-stops-after-terminating-tool-without-another-model-call-test
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider
                  (atom [(tool-call-response :system_reload {:value 1})
                         "must not answer before reload"])
                  requests)
        system (assoc (test-system path provider no-extractor)
                      :tool-registry (chat-test/custom-registry
                                      (chat-test/custom-tool
                                       :system_reload
                                       (fn [_ _] {:status :scheduled :mode :full
                                                  :terminate true
                                                  :content "Iris runtime reload scheduled."})
                                       {:operation :observe})))
        session (sessions/create-session! system "reload boundary")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                          :messages [{:role "user" :content "reload"}]})]
        (is (= "Iris runtime reload scheduled." (:content result)))
        (is (= :completed (:stop-reason result)))
        (is (= 1 (count (invoke-requests @requests)))))
      (finally
        (io/delete-file path true)))))

(deftest run-turn-max-steps-opt-overrides-config-test
  (let [path (harness/temp-db-path)
        responses (atom [(tool-call-response :read {:path "deps.edn"})
                         "should not be reached"])
        requests (atom [])
        provider (chat-test/->PlannerProvider responses requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "turn-max-steps")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "list files"}]
                                           :max-steps 1})
            messages (sqlite/list-messages (:store system) (:id session))]
        (is (= runtime-messages/max-steps-content (:content result)))
        (is (= :max-steps (:stop-reason result)))
        (is (= 1 (count (invoke-requests @requests))))
        (is (= runtime-messages/max-steps-content (:content (last messages))))
        (is (= "assistant" (:role (last messages)))))
      (finally
        (io/delete-file path true)))))

(defn- offered-tool-names [request]
  (into #{} (map #(get-in % [:function :name])) (:tools request)))

(deftest context-is-local-even-when-no-private-tools-are-available
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider
                  (atom [(tool-call-response "context" {:action "compact" :summary "keep"})
                         "Done."]) requests)
        system (test-system path provider no-extractor)
        sid (:id (sessions/create-session! system "isolated"))]
    (try
      (let [result (turn/run-turn! system {:session-id sid :messages [{:role "user" :content "hello"}]
                                          :allowed-tools #{} :context {:permissions #{} :delegated? true}
                                          :chat-profile {:tool-routing? true :tool-categories [:web]}})
            planners (mapv :request (invoke-requests @requests))
            second-call (:messages (second planners))]
        (is (= "Done." (:content result)))
        (is (= #{"context"} (offered-tool-names (first planners))))
        (is (some #(str/includes? (message-text %) "requested") second-call))
        (is (str/includes? (message-text (last second-call)) "compact skipped, ~0 tokens freed"))
        (is (not-any? #(str/includes? (message-text %) "compact skipped")
                      (sqlite/current-llm-context (:store system) sid))))
      (finally
        (sqlite/close-store! (:store system))
        (io/delete-file path true)))))

(deftest delegated-agent-edits-only-the-current-run
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider
                  (atom [(tool-call-response "read-view" "context" {:action "read"})
                         (tool-call-response "replace-view" "context"
                                             {:action "replace" :revision 1
                                              :blocks [{:note "Release held."} {:ref 3}]})
                         (tool-call-response "meter" "context" {:action "meter"})
                         "Done." "Fresh."]) requests)
        system (-> (test-system path provider
                                #(-> % no-extractor (assoc-in [:chat :compaction :max-context-tokens] 64000)))
                   (assoc-in [:tool-registry :authority] {:owner 42}))
        store (:store system)
        sid (:id (sessions/create-session! system "working view"))
        original (apply str (repeat 1000 "evidence "))
        run! #(turn/run-turn! system {:session-id sid :messages [{:role "user" :content %}]
                                      :allowed-tools #{} :context {:permissions #{} :delegated? true}})
        texts #(mapv message-text (get-in (nth (invoke-requests @requests) %) [:request :messages]))]
    (try
      (sqlite/append-message! store sid "user" original)
      (sqlite/append-message! store sid "assistant" "noted")
      (is (= "Done." (:content (run! "continue"))))
      (is (= 4 (count (invoke-requests @requests))))
      (is (some #{original} (texts 1)))
      (is (str/includes? (last (texts 2)) "replace applied"))
      (doseq [i [2 3]]
        (is (not-any? #{original} (texts i)))
        (is (some #{"[Working note]\nRelease held."} (texts i)))
        (is (some #{"continue"} (texts i))))
      (is (some #(= original (:content %)) (sqlite/list-messages store sid)))
      (is (= "Fresh." (:content (run! "new request"))))
      (is (some #{original} (texts 4)))
      (is (not-any? #{"[Working note]\nRelease held."} (texts 4)))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest delegated-agent-can-compact-even-after-a-smaller-provider-estimate
  (let [path (harness/temp-db-path)
        requests (atom [])
        checkpoint "Keep the user's release criteria."
        provider (chat-test/->PlannerProvider
                  (atom [(assoc (tool-call-response "context" {:action "compact" :summary checkpoint})
                                :usage {:prompt-tokens 1500 :completion-tokens 50 :tokens 1550})
                         "Done."]) requests)
        system (test-system path provider
                            #(-> % no-extractor (assoc-in [:chat :compaction :max-context-tokens] 64000)))
        store (:store system)
        sid (:id (sessions/create-session! system "small estimate"))
        original (apply str (repeat 18000 "x"))]
    (try
      (sqlite/append-message! store sid "user" original)
      (sqlite/append-message! store sid "assistant" "noted")
      (let [result (turn/run-turn! system {:session-id sid :messages [{:role "user" :content "continue"}]
                                          :allowed-tools #{} :context {:permissions #{} :delegated? true}})
            calls (mapv :request (invoke-requests @requests))
            second-call (:messages (second calls))]
        (is (= "Done." (:content result)))
        (is (= 2 (count calls)))
        (is (str/includes? (message-text (last second-call)) "compact applied"))
        (is (not-any? #(= original (message-text %)) second-call))
        (is (some #(str/includes? (message-text %) (str "conversation:\n" checkpoint))
                  (sqlite/current-llm-context store sid)))
        (is (some #(= original (:content %)) (sqlite/list-messages store sid))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest adopted-read-only-bundle-and-foreground-child-test
  (let [path (harness/temp-db-path)
        root (temp-dir)
        parent-call (tool-call-response "subagent" {:task "Inspect the source." :bundle "read-only"})
        requests (atom [])
        provider (chat-test/->PlannerProvider (atom [parent-call "Child evidence." "Parent result."]) requests)
        system (test-system path provider
                            #(-> %
                                 no-extractor
                                 (assoc-in [:tools :permissions :chat] [:filesystem-read :agent-delegate])))
        session (sessions/create-session! system "Parent")]
    (try
      (let [result (turn/run-turn! system
                                  {:session-id (:id session)
                                   :messages [{:role "user" :content "Delegate source review."}]
                                   :tool-bundle :read-only
                                   :chat-profile {:subagents? true}
                                   :context {:workspace-root (.getPath root)}})
            planners (map :request (invoke-requests @requests))
            child (some #(when (= :subagent (keyword (get-in % [:metadata :session-role]))) %)
                        (sqlite/list-sessions (:store system)))]
        (is (= "Parent result." (:content result)))
        (is (contains? (offered-tool-names (first planners)) "subagent"))
        (is (= #{"find" "grep" "ls" "read" "context"}
               (disj (offered-tool-names (second planners)) "tool_result_read")))
        (is (= (:id session) (get-in child [:metadata :parent-session-id])))
        (is (= ["Inspect the source." "Child evidence."]
               (mapv :content (sqlite/list-messages (:store system) (:id child))))))
      (finally
        (sqlite/close-store! (:store system))
        (io/delete-file root true)
        (io/delete-file path true)))))

(deftest search-activates-an-authorized-tool-for-the-following-request
  (let [path (harness/temp-db-path)
        requests (atom [])
        provider (chat-test/->PlannerProvider
                  (atom [(tool-call-response "tool_search" {:query "ls" :limit 1}) "Done."])
                  requests)
        system (test-system path provider no-extractor)
        session (sessions/create-session! system "Discovery")]
    (try
      (let [result (turn/run-turn! system {:session-id (:id session)
                                           :messages [{:role "user" :content "Find a directory tool."}]
                                           :chat-profile {:tool-discovery? true :core-tools []}})
            planners (map :request (invoke-requests @requests))]
        (is (= "Done." (:content result)))
        (is (contains? (offered-tool-names (first planners)) "tool_search"))
        (is (not (contains? (offered-tool-names (first planners)) "ls")))
        (is (contains? (offered-tool-names (second planners)) "ls")))
      (finally
        (sqlite/close-store! (:store system))
        (io/delete-file path true)))))
