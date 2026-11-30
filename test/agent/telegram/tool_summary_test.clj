(ns agent.telegram.tool-summary-test
  (:require
   [agent.llm.core :as llm]
   [agent.telegram.tool-summary :as tool-summary]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]))

(deftest generates-title-with-original-request-and-bounded-tool-context-test
  (let [request (atom nil)
        provider (reify llm/ILLMProviderInvoke
                   (invoke [_ value]
                     (reset! request value)
                     {:content "«Искал информацию по Ясной Поляне»"})
                   (generate [_ _ _] {:content "unused"}))
        system {:llm-provider provider
                :config {:llm {:active-provider :test
                               :providers {:test {:type :openai-compatible
                                                  :model "test-model"}}}}}
        title (tool-summary/generate-title
               system
               "session-1"
               "Хочу съездить в Ясную Поляну"
               [{:tool-name :http
                 :status :error
                 :reason "HTTP 404"
                 :input {:purpose "Найти маршрут"}}])]
    (is (= "Искал информацию по Ясной Поляне" title))
    (is (= "test-model" (:model @request)))
    (is (str/includes? (get-in @request [:messages 1 :content])
                       "Хочу съездить в Ясную Поляну"))
    (is (= 40 (:max-tokens @request)))))

(deftest generates-localized-fallback-without-provider-test
  (is (= "Вспомогательные действия"
         (tool-summary/generate-title {} "session-1" "Найди музей" [])))
  (is (= "Supporting actions"
         (tool-summary/generate-title {} "session-1" "Find a museum" []))))

(deftest renders-file-deliveries-as-readable-cards
  (let [{:keys [rich plain]}
        (tool-summary/render-batch
         {} "Отправь рендеры" nil
         [{:tool-name "telegram_send_document" :status :ok
           :input {:document "/workspace/render_b.png" :caption "B — рифлёная юбка"}
           :call {:function {:arguments "{\"purpose\":\"Рендер B\"}"}}
           :result {:delivery-status :queued :delivery-id "not-shown"}}
          {:tool-name :telegram_send_document :status :error
           :input {:document "/workspace/knob_a.stl" :purpose "STL варианта A"}
           :reason "Connection closed"}])]
    (is (str/starts-with? rich "<details><summary>Отправка файла · 2</summary>"))
    (is (str/includes? rich "<b>Рендер B</b> · В очереди"))
    (is (str/includes? rich "<b>Файл</b> · <code>/workspace/render&#95;b.png</code>"))
    (is (str/includes? rich "<b>Подпись</b> · B — рифлёная юбка"))
    (is (str/includes? rich "<b>STL варианта A</b> · Ошибка"))
    (is (str/includes? rich "<b>Причина</b> · Connection closed"))
    (is (str/includes? rich "<hr>"))
    (is (str/ends-with? rich "</details>"))
    (is (not (re-find #"<pre>|not-shown|\"input\"" rich)))
    (is (= (str "Отправка файла · 2\n\n"
                "Рендер B · В очереди\nФайл · /workspace/render_b.png\nПодпись · B — рифлёная юбка\n\n"
                "STL варианта A · Ошибка\nФайл · /workspace/knob_a.stl\nПричина · Connection closed")
           plain))))

(deftest formats-nested-fields-and-escapes-literal-rich-text
  (let [{:keys [rich plain]}
        (tool-summary/render-batch
         {} "List items" nil
         [{:tool-name "mcp_list_items" :status "completed"
           :input {"query" "**tea** [link](https://bad.test) <tag>&"
                   :filters {:available true :tags ["tea" "coffee"] :token "hidden-credential"}
                   :pageSize 20}}])]
    (is (str/includes? rich "&#42;&#42;tea&#42;&#42; &#91;link&#93;(https://bad.test) &lt;tag&gt;&amp;"))
    (is (str/includes? plain "Mcp list items · Done"))
    (is (str/includes? plain "Available · yes"))
    (is (str/includes? plain "Tags · tea, coffee"))
    (is (str/includes? plain "Page size · 20"))
    (is (not (str/includes? plain "hidden-credential")))))

(deftest summarizes-code-payloads-and-respects-telegram-preview-limits
  (let [receipts [{:tool-name :write :status :ok
                   :input {:path "src/handler.clj" :content "(defn secret-code [] 7)"}}
                  {:tool-name :edit :status :ok
                   :input {:path "src/handler.clj" :edits [{:oldText "secret code" :newText "new code"}]}}]
        {:keys [plain]} (tool-summary/render-batch {} "Update the handler" nil receipts)
        small (tool-summary/render-batch
               {:config {:tools {:display {:telegram {:per-tool {:write {:args-preview-chars 15}}}}}}}
               "Update the handler" nil [(first receipts)])]
    (is (str/includes? plain "Content · 23 characters"))
    (is (str/includes? plain "Replacements · 1"))
    (is (not (re-find #"secret.code|new code" plain)))
    (is (str/includes? (:plain small) "Path · src/han…"))
    (is (not (str/includes? (:plain small) "Content")))))
