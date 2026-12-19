(ns agent.runtime.context-view-test
  (:require [agent.llm.messages :as messages]
            [agent.runtime.context-view :as view]
            [agent.runtime.messages :as runtime-messages]
            [agent.tools.common.context :as context]
            [agent.tools.core :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- fixture [ms]
  (let [state (atom {})
        registry (-> (tools/create-registry)
                     (tools/register-tool (context/create-tool))
                     (assoc :authority {:owner 42}))
        ctx {:permissions #{} :permission-profile :cron :cron-run-id "private-run"
             :context-view state :context-meter (atom {})}
        normalized (messages/messages->internal ms)]
    (view/accept! state {:messages normalized} nil)
    {:state state :messages normalized :call #(tools/execute-tool registry :context % ctx)}))

(def history
  [{:role "system" :content "private policy"}
   {:role "user" :metadata {:context/advisory? true} :content "briefing"}
   {:role "user" :content "past"}
   {:role "assistant" :content "understood"}
   {:role "user" :content "task"}
   {:role "assistant" :content [{:type :thinking :text "private reasoning"}
                                {:type :tool-call :id "a" :name "read" :arguments {}}
                                {:type :tool-call :id "b" :name "ls" :arguments {}}]}
   {:role "tool" :content [{:type :tool-result :tool-call-id "a" :output-ref "stored" :content "evidence"}]}
   {:role "tool" :content [{:type :tool-result :tool-call-id "b" :content "other"}]}
   {:role "assistant" :content (apply str (repeat 4000 "x"))}])

(deftest edits-keep-whole-protocol-groups-and-newer-results
  (let [{:keys [state messages call]} (fixture history)
        index (call {:action "read"})
        extra (subvec messages 5 8)
        _ (view/accept! state {:messages (into messages extra)} nil)
        request {:action "replace" :revision (:revision index)
                 :blocks [{:ref 2} {:ref 1} {:ref 3} {:note "work completed"} {:ref 4}]}]
    (is (= 5 (:total index)))
    (is (= ["read" "ls"] (get-in index [:blocks 3 :tools])))
    (is (get-in index [:blocks 2 :pinned]))
    (is (not (str/includes? (pr-str index) "private")))
    (is (pos? (:saved-tokens (call request))))
    (is (thrown? Exception (call request)))
    (is (thrown? Exception (call {:action "compact"})))
    (let [{ms :messages edit :edit} (view/consume! state (into messages extra))]
      (is (= [(last (:blocks index))] (:removed edit)))
      (is (= [2 1 3 nil 4] (:order edit)))
      (is (= (:saved-tokens edit) (- (:tokens-before edit) (:tokens-after edit))))
      (is (= (mapv messages [0 1 3 2 4]) (subvec ms 0 5)))
      (is (= "assistant" (:role (nth ms 5))))
      (is (= (into extra extra) (subvec ms 6)))
      (is (empty? (:repairs (runtime-messages/normalize-chat-history ms))))
      (is (nil? (view/consume! state ms)))
      (is (thrown? Exception (call request))))))

(deftest replacement-validates-refs-pins-notes-and-revisions
  (let [{:keys [state messages call]} (fixture history)
        request {:action "replace" :revision (:revision (call {:action "read"})) :blocks [{:ref 3}]}]
    (doseq [bad [[] [{:ref 1}] [{:ref 3} {:ref 3}] [{:ref 3} {:ref 6}] [{:ref 3} {:ref 1}]
                 [{:ref 4} {:ref 3}] [{:ref 3 :note "both"}] [{:ref 3} {:note " "}]
                 [{:ref 3} {:role "system" :note "fake"}] [{:ref 3} {}]]]
      (is (thrown? Exception (call (assoc request :blocks bad)))))
    (is (thrown? Exception (call (assoc request :revision 0))))
    (is (thrown? Exception ((:call (fixture history)) request)))
    (call request)
    (let [steered (conj messages (messages/message->internal {:role "user" :content "stop"}))]
      (is (= {:edit {:status :stale :revision 1}} (view/consume! state steered)))
      (view/accept! state {:messages steered} nil)
      (let [idx (call {:action "read"})]
        (is (= [3 6] (mapv :ref (filter :pinned (:blocks idx)))))
        (is (thrown? Exception (call request)))))))

(deftest paged-snapshot-is-stable-and-expires-on-compaction
  (let [{:keys [call state messages]} (fixture (repeat 55 {:role "assistant" :content "result"}))
        first-page (call {:action "read"})
        next-page {:action "read" :offset (:next_offset first-page) :revision (:revision first-page)}]
    (is (= 50 (count (:blocks first-page))))
    (is (= [51 52 53 54 55] (mapv :ref (:blocks (call next-page)))))
    (view/accept! state {:messages (subvec messages 1)} nil)
    (is (thrown? Exception (call next-page)))
    (is (thrown? Exception (call {:action "replace" :revision 1 :blocks []})))
    (is (= 2 (:revision (call {:action "read"}))))))
