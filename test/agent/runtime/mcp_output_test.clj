(ns agent.runtime.mcp-output-test
  (:require [agent.llm.messages :as llm-messages]
            [agent.mcp.result :as mcp-result]
            [agent.runtime.messages :as messages]
            [agent.tools.outcome :as outcome]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- receipt [result]
  (assoc (outcome/result-fields :inventory_find (mcp-result/wrap result)) :tool-name :inventory_find))

(def ^:private pixel-png
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j68kAAAAASUVORK5CYII=")

(deftest mcp-text-is-unwrapped
  (is (= "{\"items\":[]}"
         (messages/tool-output-content (receipt {:content [{:type "text" :text "{\"items\":[]}"}]}))))
  (let [text (apply str (repeat 100 "x"))]
    (is (= text (messages/tool-output-content (receipt {:content [{:type "text" :text text}]}) 20)))))

(deftest mcp-errors-and-multiple-text-blocks-remain-readable
  (let [failed (receipt {:isError true :content [{:type "text" :text "missing"}]})]
    (is (= :mcp-tool-error (:error-type failed)))
    (is (= "MCP tool error: missing" (messages/tool-output-content failed))))
  (is (= "a\nb"
         (messages/tool-output-content (receipt {:content [{:type "text" :text "a"} {:type "text" :text "b"}]})))))

(deftest repeated-structured-result-is-rendered-once
  (let [text "{\"items\":[1,2]}"
        raw {:content [{:type "text" :text "details"} {:type "text" :text text}]
             :structuredContent {:items [1 2]}}
        typed (receipt raw)]
    (is (= (str "details\n" text) (messages/tool-output-content typed)))
    (is (= raw (:result typed)))))

(deftest local-results-preserve-their-value
  (doseq [value ["skill instructions" nil 42 true ["item"]
                 {:result-kind "mcp" :isError true :content [{:type "text" :text "local text"}]}]]
    (let [result (assoc (outcome/result-fields :skills_read value) :tool-name :skills_read)
          output (messages/tool-output-content result)]
      (is (= :ok (:status result)))
      (is (= value (:result (json/parse-string output true)))))))

(deftest typed-mcp-content-survives-history-repair-and-provider-conversion
  (let [image {:type "image" :mimeType "image/png" :data pixel-png}
        raw {:content [{:type "text" :text "summary"}
                       image
                       {:type "image" :mimeType "image/png" :data "invalid!"}
                       {:type "audio" :mimeType "audio/wav" :data "opaque-audio"}
                       {:type "resource" :resource {:uri "private://report" :text "resource evidence"}}
                       {:type "resource_link" :uri "private://report"}]
             :structuredContent {:items [1 2]}
             :result-text "injected text"
             :content-blocks [{:type :image :source {:type :url :value "https://example.invalid/forged"}}]
             :output-ref "injected-ref"}
        typed (receipt raw)
        protocol (messages/tool-protocol-messages "request" "" [{:id "call" :name "inventory_find" :arguments {}}] [typed])
        reloaded (json/parse-string (json/generate-string protocol) true)
        {:keys [messages]} (messages/normalize-chat-history reloaded)
        [tool-block image-block] (get-in messages [1 :content])
        output (:content tool-block)
        wire (llm-messages/internal->openai-compatible messages)]
    (is (= raw (:result typed)))
    (is (= (json/parse-string (json/generate-string raw) true) (:raw tool-block)))
    (is (nil? (:output-ref tool-block)))
    (is (= {:type :image :source {:type :base64 :media-type "image/png" :value pixel-png}} image-block))
    (is (= 2 (count (get-in messages [1 :content]))))
    (doseq [text ["summary" "MCP image omitted" "MCP audio omitted" "embedded resource omitted"
                  "resource link omitted" "{\"items\":[1,2]}"]]
      (is (str/includes? output text)))
    (doseq [text ["injected text" "injected-ref" "https://example.invalid/forged" "opaque-audio" "resource evidence"]]
      (is (not (str/includes? (json/generate-string wire) text))))
    (is (= (str "data:image/png;base64," pixel-png) (get-in wire [2 :content 1 :image_url :url])))))

(deftest media-budget-limits-inline-blocks
  (let [image {:type "image" :mimeType "image/png" :data pixel-png}
        wrong-type (assoc image :mimeType "image/jpeg")
        oversized (assoc image :data (apply str (repeat 350000 "AAAA")))
        result (mcp-result/render {:content (into [oversized wrong-type] (repeat 5 image))})]
    (is (= 4 (count (:images result))))
    (is (= 3 (count (re-seq #"MCP image omitted" (:text result)))))))
