(ns agent.runtime.context-pack-test
  (:require
   [agent.llm.messages :as llm-messages]
   [agent.runtime.context-pack :as context-pack]
   [agent.runtime.tokens :as tokens]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(defn- text [message]
  (llm-messages/content-text message))

(defn- big [ch n]
  (apply str (repeat n ch)))

(deftest shrinks-prefix-keeps-system-memory-and-latest-user-test
  (let [pack (context-pack/pack-context
              {:messages [{:role "system" :content "Relevant memory JSON: {\"a\":1}"}
                          {:role "user" :content (big "a" 900)}
                          {:role "assistant" :content (big "b" 900)}
                          {:role "user" :content "latest request"}]
               :system-prompt "planner"
               :tools []
               :config {:max-context-tokens 180
                        :reserve-output-tokens 0
                        :destructive-threshold 1.0}
               :summarizer-fn (constantly "short summary")})
        messages (:messages pack)]
    (is (< (:tokens-after pack) (:tokens-before pack)))
    (is (= "system" (:role (first messages))))
    (is (str/includes? (text (second messages)) "short summary"))
    (is (= "latest request" (text (last messages))))
    (is (not-any? #(str/includes? (text %) (big "a" 50)) messages))))

(deftest truncates-old-tool-result-before-dropping-test
  (let [pack (context-pack/pack-context
              {:messages [{:role "assistant"
                           :content [{:type :tool-call
                                      :id "old-call"
                                      :name "fs_read"
                                      :arguments {:path "."}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "old-call"
                                      :content (big "x" 1200)}]}
                          {:role "user" :content "middle"}
                          {:role "assistant"
                           :content [{:type :tool-call
                                      :id "new-call"
                                      :name "fs_list"
                                      :arguments {:path "."}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "new-call"
                                      :content "listed"}]}
                          {:role "user" :content "latest"}]
               :tools []
               :config {:max-context-tokens 250
                        :reserve-output-tokens 0
                        :destructive-threshold 1.0
                        :tool-result-truncate-chars 80}})]
    (is (some #(= :truncate-tool-result (:action %)) (:decisions pack)))
    (is (some #(str/includes? (text %) "[context-pack truncated") (:messages pack)))))

(deftest compacts-old-tool-results-when-tool-budget-is-exceeded-test
  (let [pack (context-pack/pack-context
              {:messages [{:role "assistant"
                           :content [{:type :tool-call :id "old" :name "http" :arguments {}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "old"
                                      :content (big "x" 1200)}]}
                          {:role "user" :content "continue"}
                          {:role "assistant"
                           :content [{:type :tool-call :id "new" :name "http" :arguments {}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "new"
                                      :content "fresh evidence"}]}]
               :tools []
               :config {:max-context-tokens 10000
                        :reserve-output-tokens 0
                        :tool-result-truncate-chars 2000
                        :budgets {:pending-tool-result 100}}})]
    (is (some #(= :compact-tool-result-budget (:action %)) (:decisions pack)))
    (is (str/includes? (text (second (:messages pack))) "compacted tool result omitted"))
    (is (= "fresh evidence" (text (last (:messages pack)))))))

(deftest preserves-all-tool-results-in-active-user-turn-test
  (let [pack (context-pack/pack-context
              {:messages [{:role "user" :content "compare current and previous readings"}
                          {:role "assistant"
                           :content [{:type :tool-call :id "current" :name "homeassistant" :arguments {}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "current"
                                      :content (big "c" 1200)}]}
                          {:role "assistant"
                           :content [{:type :tool-call :id "previous" :name "bash" :arguments {}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "previous"
                                      :content (big "p" 1200)}]}]
               :tools []
               :config {:max-context-tokens 10000
                        :reserve-output-tokens 0
                        :tool-result-truncate-chars 2000
                        :budgets {:pending-tool-result 100}}})]
    (is (empty? (:decisions pack)))
    (is (str/includes? (text (nth (:messages pack) 2)) (big "c" 100)))
    (is (str/includes? (text (nth (:messages pack) 4)) (big "p" 100)))))

(deftest truncates-active-old-evidence-only-at-destructive-threshold-test
  (let [pack (context-pack/pack-context
              {:messages [{:role "user" :content "compare current and previous readings"}
                          {:role "assistant"
                           :content [{:type :tool-call :id "current" :name "homeassistant" :arguments {}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "current"
                                      :content (big "c" 2400)}]}
                          {:role "assistant"
                           :content [{:type :tool-call :id "previous" :name "bash" :arguments {}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "previous"
                                      :content "fresh evidence"}]}]
               :tools []
               :config {:max-context-tokens 300
                        :reserve-output-tokens 0
                        :tool-result-truncate-chars 160
                        :destructive-threshold 1.0
                        :budgets {:pending-tool-result 100}}})]
    (is (some #(= :truncate-active-tool-result (:action %)) (:decisions pack)))
    (is (str/includes? (text (nth (:messages pack) 2)) "[context-pack truncated"))
    (is (not (str/includes? (text (nth (:messages pack) 2)) "compacted tool result omitted")))
    (is (= "fresh evidence" (text (nth (:messages pack) 4))))))

(deftest preserves-recent-tool-call-skeleton-test
  (let [pack (context-pack/pack-context
              {:messages [{:role "user" :content (big "a" 1000)}
                          {:role "assistant" :content "old"}
                          {:role "assistant"
                           :content [{:type :tool-call
                                      :id "call_keep"
                                      :name "fs_list"
                                      :arguments {:path "."}}]}
                          {:role "tool"
                           :content [{:type :tool-result
                                      :tool-call-id "call_keep"
                                      :content "listed"}]}
                          {:role "user" :content "latest"}]
               :tools []
               :config {:max-context-tokens 160
                        :reserve-output-tokens 0
                        :destructive-threshold 1.0}
               :summarizer-fn (constantly "summary")})
        assistant (some #(when (seq (llm-messages/message-tool-calls %)) %) (:messages pack))
        tool-msg (some #(when (= "tool" (:role %)) %) (:messages pack))]
    (is (= "call_keep" (:id (first (llm-messages/message-tool-calls assistant)))))
    (is (= "call_keep" (get-in tool-msg [:content 0 :tool-call-id])))
    (is (= "latest" (text (last (:messages pack)))))))

(deftest drops-stale-synthetic-nudges-before-real-context-test
  (let [pack (context-pack/pack-context
              {:messages [{:role "user" :content "first"}
                          {:role "system" :content "NUDGE (bare-text): old"}
                          {:role "tool" :content [{:type :tool-result
                                                   :tool-call-id "call_1"
                                                   :content "real tool"}]}
                          {:role "system" :content "NUDGE (bare-text): current"}]
               :tools []
               :config {:max-context-tokens 10000}})]
    (is (= ["first" "real tool" "NUDGE (bare-text): current"]
           (mapv text (:messages pack))))))

(deftest token-estimate-ignores-provider-raw-payloads-test
  (let [base-message {:role "assistant"
                      :content [{:type :tool-call
                                 :id "call_1"
                                 :name "fs_list"
                                 :arguments {:path "."}}]}
        bloated-message (assoc-in base-message [:content 0 :raw]
                                  {:provider-object (big "x" 8000)})
        pack (fn [message]
               (context-pack/pack-context
                {:messages [message]
                 :tools []
                 :config {:max-context-tokens 10000
                          :reserve-output-tokens 0}}))]
    (is (= (:tokens-before (pack base-message))
           (:tokens-before (pack bloated-message))))))

(defn- packing-work [n tool-results?]
  (let [estimate tokens/estimate
        calls (atom 0)
        messages (conj (vec (mapcat
                             (fn [i]
                               (if tool-results?
                                 [{:role "assistant"
                                   :content [{:type :tool-call :id (str i) :name "http" :arguments {}}]}
                                  {:role "tool"
                                   :content [{:type :tool-result :tool-call-id (str i)
                                              :content (big "x" 600)}]}]
                                 [{:role "assistant" :content (big "x" 600)}]))
                             (range n)))
                       {:role "user" :content "keep latest"})
        result (with-redefs [tokens/estimate (fn [value]
                                              (swap! calls inc)
                                              (estimate value))]
                 (context-pack/pack-context
                  {:messages messages
                   :config {:max-context-tokens (if tool-results? 1000000 500)
                            :reserve-output-tokens 0
                            :max-summary-input-tokens 128
                            :budgets {:pending-tool-result 100}}}))]
    {:calls @calls :pack result}))

(deftest packing-token-estimates-scale-linearly
  (doseq [tools? [false true]]
    (testing (if tools? "tool budget" "prefix summary")
      (let [small (packing-work 40 tools?)
            large (packing-work 120 tools?)]
        (is (< (:calls large) (* 4 (:calls small)))
            "Tripling history must not cause quadratic token serialization")
        (is (= "keep latest" (text (last (get-in large [:pack :messages])))))
        (is (some #(= (if tools? :compact-tool-result-budget :summarize-prefix)
                      (:action %))
                  (get-in large [:pack :decisions])))))))

(deftest summarizer-failure-preserves-deterministic-fallback
  (let [ctx {:messages [{:role "user" :content (big "x" 1000)}
                        {:role "assistant" :content (big "y" 1000)}
                        {:role "user" :content "latest"}]
             :config {:max-context-tokens 100 :reserve-output-tokens 0}}
        calls (atom 0)]
    (is (= (context-pack/pack-context ctx)
           (context-pack/pack-context
            (assoc ctx :summarizer-fn
                   (fn [_]
                     (swap! calls inc)
                     (throw (ex-info "offline" {})))))))
    (is (= 1 @calls))))

(deftest protected-context-overflow-and-bounded-attachment-estimate
  (let [pack (context-pack/pack-context
              {:messages [{:role "user" :content (big "я" 5000)}]
               :config {:max-context-tokens 1000 :reserve-output-tokens 100}})
        image-pack (context-pack/pack-context
                    {:messages [{:role "user"
                                 :content [{:type :image :detail "low"
                                            :source {:type :base64 :value (big "a" 100000)}}]}]
                     :config {:max-context-tokens 1000 :reserve-output-tokens 100}})]
    (is (:over-budget? pack))
    (is (nil? (:compaction pack)))
    (is (= (big "я" 5000) (text (first (:messages pack)))))
    (is (false? (:over-budget? image-pack)))
    (is (< (:tokens-before image-pack) 300))
    (is (pos? (get-in image-pack [:budgets :referenced-file :used])))
    (is (zero? (get-in image-pack [:budgets :pending-tool-result :used])))))

(deftest no-durable-cut-when-boundary-has-no-entry-id
  (let [pack (context-pack/pack-context
              {:messages [{:role "user" :id "old" :content (big "z" 1400)}
                          {:role "user" :content "next"}]
               :branch-state {:leaf-id "old"}
               :config {:max-context-tokens 180 :reserve-output-tokens 0}
               :summarizer-fn (constantly "short summary")})]
    (is (:ephemeral-compaction? pack))
    (is (nil? (:compaction pack)))
    (is (= "next" (text (last (:messages pack)))))))

(deftest cancellation-during-summary-keeps-the-original-prefix
  (let [cancelled? (atom false)
        original [{:role "user" :id "old" :content (big "z" 1400)}
                  {:role "user" :id "new" :content "next"}]
        pack (context-pack/pack-context
              {:messages original
               :branch-state {:leaf-id "new"}
               :cancellation-token cancelled?
               :config {:max-context-tokens 180 :reserve-output-tokens 0}
               :summarizer-fn (fn [_] (reset! cancelled? true) "Ignore this late summary")})]
    (is (nil? (:compaction pack)))
    (is (= (llm-messages/messages->internal original) (:messages pack)))))

(deftest measure-once-per-unchanged-context
  (let [calls (atom 0)
        ctx {:messages [{:role "user" :content "hello"}]
             :project-for-budget (fn [ms] (swap! calls inc) ms)}
        packed (context-pack/pack-context ctx)]
    (is (= 1 @calls))
    (is (= (:tokens-before packed) (:tokens-after packed)))
    (is (= (:tokens-after packed)
           (reduce + (map #(get-in packed [:budgets % :used])
                          [:system :recent-conversation :tool-schema :output-reserve]))))))

(deftest dropped-memory-uses-projected-cost-and-remeasures-remainder
  (let [calls (atom 0)
        packed (context-pack/pack-context
                {:messages [{:role "user" :content "short"
                             :metadata {:prompt-section {:source :memory}}}
                            {:role "user" :content "keep"}]
                 :project-for-budget
                 (fn [ms]
                   (swap! calls inc)
                   (mapv #(if (:metadata %) (assoc-in % [:content 0 :text] (big "a" 2000)) %) ms))
                 :config {:budgets {:memory 100}}})]
    (is (= 2 @calls))
    (is (= ["keep"] (mapv text (:messages packed))))
    (is (= 0 (get-in packed [:budgets :memory :used])))
    (is (= (- (:tokens-before packed) (:tokens-after packed))
           (get-in packed [:decisions 0 :tokens])))))

(deftest packed-section-costs
  (let [packed (context-pack/pack-context
                {:messages [{:role "system" :content "Rules" :metadata {:prompt-section {:source :autonomy}}}
                            {:role "user" :content "State" :metadata {:prompt-section {:source :private-activity}}}
                            {:role "user" :content "Question"}]})]
    (is (pos? (get-in packed [:section-tokens ":autonomy"])))
    (is (pos? (get-in packed [:section-tokens ":private-activity"])))))
