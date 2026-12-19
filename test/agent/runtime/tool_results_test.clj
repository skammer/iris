(ns agent.runtime.tool-results-test
  (:require [agent.chat.history :as history]
            [agent.mcp.result :as mcp-result]
            [agent.persistence.sqlite :as sqlite]
            [agent.runtime.messages :as messages]
            [agent.runtime.context-pack :as pack]
            [agent.runtime.schema :as schema]
            [agent.tools.common.tool-results :as results]
            [agent.tools.outcome :as outcome]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- with-dir [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                     "iris-results-test-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f (.getPath dir))
         (finally (doseq [file (reverse (file-seq dir))] (io/delete-file file true))))))

(defn- receipt [text]
  (assoc (outcome/result-fields
          :inventory_list (mcp-result/wrap {:content [{:type "text" :text text}]}))
         :tool-name :inventory_list))

(deftest unsupported-mcp-media-are-recoverable-in-the-raw-artifact
  (with-dir
    (fn [dir]
      (let [audio {:type "audio" :mimeType "audio/wav" :data "c291bmQ="}
            resource {:type "resource" :resource {:uri "private://report" :text "viewable"}}
            value {:content [(assoc audio :_meta {:secret "block"})
                             (assoc-in resource [:resource :_meta] {:secret "resource"})]
                   :structuredContent {:items [1 2] :_meta "application data"}
                   :_meta {:secret "result"}}
            receipt (assoc (outcome/result-fields :inventory_list (mcp-result/wrap value))
                           :tool-name :inventory_list)
            saved (results/preserve! dir "session-a" receipt)
            id (:output-ref saved)
            output (messages/tool-output-content saved)
            page (results/read-result dir "session-a" {:result_id id})]
        (is (str/includes? output "MCP audio omitted"))
        (is (str/includes? output id))
        (is (not (str/includes? output "c291bmQ=")))
        (is (= value (:result saved)))
        (is (= {:content [audio resource] :structuredContent (:structuredContent value)}
               (json/parse-string (:content page) true)))
        (is (:eof page))))))

(deftest ordinary-json-is-complete-and-recoverable-after-compaction
  (with-dir
    (fn [dir]
      (let [text (json/generate-string {:locations (vec (repeat 66 {:id (str (java.util.UUID/randomUUID))
                                                                  :name "Полка" :description (apply str (repeat 120 "x"))}))})
            saved (results/preserve! dir "session-a" (receipt text))
            message (second (messages/tool-protocol-messages "request" ""
                             [{:id "call" :name "inventory_list" :arguments {}}] [saved]))]
        (is (< 12000 (count text) 32000))
        (is (= text (messages/tool-output-content saved)))
        (is (= 66 (count (:locations (json/parse-string (messages/tool-output-content saved) true)))))
        (is (= (:output-ref saved) (:output-ref (first (schema/normalize-content (:content message))))))
        (let [pair (messages/tool-protocol-messages "request" ""
                     [{:id "call" :name "inventory_list" :arguments {}}] [saved])
              packed (pack/pack-context
                      {:messages (into (vec pair) [{:role "assistant"
                                                    :content [{:type :tool-call :id "next" :name "read" :arguments {}}]}
                                                   {:role "tool" :content [{:type :tool-result :tool-call-id "next"
                                                                            :content "done"}]}])
                       :config {:max-context-tokens 2000 :reserve-output-tokens 100}
                       :summarizer-fn (constantly "saved inventory")})
              summary (get-in packed [:messages 0 :content 0 :text])]
          (is (str/includes? summary (:output-ref saved)))
          (is (str/includes? summary "tool_result_read")))))))

(deftest oversized-results-round-trip-through-pages-with-session-isolation
  (with-dir
    (fn [dir]
      (let [text (apply str (repeat 12000 "Ж\"\\😀"))
            saved (results/preserve! dir "session-a" (receipt text))
            id (:output-ref saved)
            read-page #(results/read-result dir "session-a" {:result_id id :offset % :limit 1777})
            restored (loop [offset 0 chunks []]
                       (let [page (read-page offset) chunks (conj chunks (:content page))]
                         (if (:eof page) (apply str chunks) (recur (:next_offset page) chunks))))]
        (is (= text restored))
        (is (str/includes? (messages/tool-output-content saved) id))
        (is (< (count (messages/tool-output-content saved)) 3000))
        (is (thrown? Exception (results/read-result dir "session-b" {:result_id id})))
        (is (thrown? Exception (results/read-result dir "session-a" {:result_id "../secret"})))
        (is (thrown? Exception (results/read-result dir "session-a" {:result_id id :offset -1})))
        (is (thrown? Exception (results/read-result dir "session-a" {:result_id id :limit 24001})))
        (is (:eof (read-page (count text))))))))

(deftest storage-failure-does-not-discard-output
  (with-dir
    (fn [dir]
      (let [file (io/file dir "not-a-directory")
            text (apply str (repeat 40000 "x"))]
        (spit file "blocked")
        (let [saved (results/preserve! (.getPath file) "session" (receipt text))]
          (is (nil? (:output-ref saved)))
          (is (= text (messages/tool-output-content saved))))))))

(deftest unicode-page-boundaries-remain-encodable
  (with-dir
    (fn [dir]
      (let [text (apply str (repeat 1001 "😀"))
            saved (results/preserve! dir "session" (receipt text))
            page (results/read-result dir "session" {:result_id (:output-ref saved) :limit 1})]
        (is (= "😀" (:content page)))
        (is (= 2 (:next_offset page)))
        (is (= (:content page) (String. (.getBytes ^String (:content page) "UTF-8") "UTF-8")))))))

(deftest reloaded-legacy-history-is-not-cut-at-8000
  (let [text (apply str (repeat 12377 "x"))]
    (with-redefs [sqlite/current-llm-context
                  (fn [& _] [{:role "tool" :content text :tool-call-id "call"}])]
      (is (= text (get-in (history/session-messages {} "session") [0 :content 0 :content]))))))

(deftest reads-artifacts-written-in-the-legacy-format
  (with-dir
    (fn [dir]
      (let [id "07fbb1a1-4e98-4cda-a936-1dc05a600725"
            file (io/file dir "tool-results" (str id ".edn"))]
        (io/make-parents file)
        (spit file (pr-str {:session-id "session" :text "a😀b"}))
        (is (= {:result_id id :offset 1 :next_offset 3 :total_chars 4 :eof false :content "😀"}
               (results/read-result dir "session" {:result_id id :offset 1 :limit 1})))))))

(deftest session-quota-and-atomic-artifact-metadata
  (with-dir
    (fn [dir]
      (let [policy (merge results/default-policy {:max-session-bytes 75 :max-total-bytes 150})
            write! #(.write ^java.io.Writer % (apply str (repeat 30 "x")))
            save #(results/save! dir % policy {:request-id "request" :tool-call-id "call"} write!)
            id (save "owner")
            page (results/read-result dir "owner" {:result_id id})]
        (is (= "call" (get-in page [:artifact :tool-call-id])))
        (is (re-matches #"[0-9a-f]{64}" (get-in page [:artifact :sha256])))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"quota" (save "owner")))
        (is (string? (save "another")))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"quota" (save "third")))
        (is (empty? (filter #(str/starts-with? (.getName %) ".pending-")
                            (file-seq (io/file dir)))))))))

(deftest prunes-only-orphans-and-keeps-fork-reference
  (with-dir
    (fn [dir]
      (let [store (sqlite/create-store {:path (str dir "/iris.db")})
            owner (:id (sqlite/create-session! store "source"))
            fork (:id (sqlite/create-session! store "fork"))
            save #(results/save! dir owner (fn [writer] (.write ^java.io.Writer writer ^String %)))
            pinned (save "artifact in fork")
            orphan (save "unpublished artifact")
            storage {:orphan-retention-days 1}]
        (try
          (sqlite/append-message! store fork "assistant"
                                  (str "Original result " pinned))
          (doseq [id [pinned orphan]]
            (is (.setLastModified (io/file dir "tool-results" (str id ".result")) 1)))
          (is (= [orphan] (mapv :id (:candidates (results/prune-orphans! store dir storage false)))))
          (is (= "unpublished artifact" (:content (results/read-result dir owner {:result_id orphan}))))
          (is (pos? (:reclaimed-bytes (results/prune-orphans! store dir storage true))))
          (is (= "artifact in fork" (:content (results/read-result dir owner {:result_id pinned}))))
          (is (thrown? clojure.lang.ExceptionInfo (results/read-result dir owner {:result_id orphan})))
          (finally (sqlite/close-store! store)))))))
