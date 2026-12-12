(ns agent.telegram.tool-summary
  "Readable tool-call batches for Telegram."
  (:require
   [agent.config :as config]
   [agent.llm.core :as llm]
   [agent.llm.messages :as llm-messages]
   [agent.runtime.calls :as calls]
   [agent.tools.display :as display]
   [clojure.string :as str]))

(def ^:private max-request-chars 1200)
(def ^:private max-purpose-chars 240)
(def ^:private max-title-chars 80)
(def ^:private max-receipts 12)
(def ^:private max-preview-fields 5)
(def ^:private max-preview-value-chars 220)

(def ^:private tool-labels
  {:bash ["Run command" "Запуск команды"]
   :read ["Read file" "Чтение файла"]
   :write ["Write file" "Запись файла"]
   :edit ["Edit file" "Правка файла"]
   :ls ["List directory" "Просмотр папки"]
   :list_dir ["List directory" "Просмотр папки"]
   :grep ["Search file contents" "Поиск по содержимому файлов"]
   :find ["Find files" "Поиск файлов"]
   :http ["HTTP request" "HTTP-запрос"]
   :homeassistant ["Home Assistant" "Home Assistant"]
   :web_search ["Web search" "Поиск в интернете"]
   :web_extract ["Read web page" "Чтение страницы"]
   :message_search ["Search messages" "Поиск по сообщениям"]
   :message_get ["Read message" "Чтение сообщения"]
   :telegram_send_document ["Send file" "Отправка файла"]
   :telegram_send_photo ["Send photo" "Отправка фото"]
   :telegram_delivery_status ["Check delivery" "Проверка доставки"]})

(def ^:private status-labels
  {:done ["Done" "Готово"]
   :error ["Error" "Ошибка"]
   :failed ["Failed" "Не удалось"]
   :denied ["Denied" "Отклонено"]
   :approval-required ["Awaiting approval" "Ждёт подтверждения"]
   :queued ["Queued" "В очереди"]
   :sending ["Sending" "Отправляется"]
   :sent ["Sent" "Отправлено"]
   :unknown ["Delivery unconfirmed" "Доставка не подтверждена"]
   :cancelled ["Cancelled" "Отменено"]
   :skipped ["Skipped" "Пропущено"]})

(def ^:private field-labels
  {:path ["Path" "Путь"]
   :document ["File" "Файл"]
   :photo ["Photo" "Фото"]
   :caption ["Caption" "Подпись"]
   :command ["Command" "Команда"]
   :argv ["Command" "Команда"]
   :query ["Query" "Запрос"]
   :q ["Query" "Запрос"]
   :pattern ["Pattern" "Шаблон"]
   :url ["URL" "URL"]
   :method ["Method" "Метод"]
   :action ["Action" "Действие"]
   :entity-id ["Entity" "Устройство"]
   :name ["Name" "Название"]
   :limit ["Limit" "Лимит"]
   :offset ["Offset" "Смещение"]
   :content ["Content" "Содержимое"]
   :edits ["Replacements" "Замены"]
   :delivery-id ["Delivery ID" "ID доставки"]})

(def ^:private field-priority
  (zipmap [:document :photo :path :command :argv :query :q :pattern :url :entity-id
           :name :caption :action :method :edits :content] (range)))

(def ^:private code-fields
  #{:document :photo :path :command :argv :entity-id :delivery-id})

(def ^:private omitted-fields
  #{:purpose :expected-revision :headers :authorization :api-key :token :password})

(def ^:private rich-literals
  {\& "&amp;" \< "&lt;" \> "&gt;" \* "&#42;" \_ "&#95;" \~ "&#126;"
   \` "&#96;" \[ "&#91;" \] "&#93;" \\ "&#92;" \| "&#124;" \$ "&#36;" \= "&#61;"})

(defn- russian? [request]
  (boolean (re-find #"[А-Яа-яЁё]" (or request ""))))

(defn- phrase [ru? [en ru]]
  (if ru? ru en))

(defn- truncate [value n]
  (let [s (str (or value ""))]
    (if (> (count s) n) (subs s 0 n) s)))

(defn- clip [s n]
  (if (> (count s) n)
    (let [end (dec n)
          end (if (and (pos? end) (Character/isHighSurrogate (.charAt ^String s (dec end))))
                (dec end) end)]
      (str (subs s 0 end) "…"))
    s))

(defn- single-line [value]
  (-> (str value) (str/replace #"[\s\p{Cntrl}]+" " ") str/trim))

(defn- humanize [value]
  (-> (name value)
      (str/replace #"(?<=[a-z0-9])(?=[A-Z])" " ")
      (str/replace #"[_-]+" " ")
      str/trim))

(defn- title-case [text]
  (if (seq text)
    (str (str/upper-case (subs text 0 1)) (subs text 1))
    text))

(defn- field-key [value]
  (keyword (-> (humanize value) str/lower-case (str/replace #"\s+" "-"))))

(defn- field-label [ru? key]
  (or (phrase ru? (field-labels key)) (title-case (humanize key))))

(defn- visible-fields [input]
  (keep (fn [[key value]]
          (let [k (field-key (if (or (string? key) (keyword? key)) key (str key)))]
            (when (and (some? value) (not (omitted-fields k)))
              [k value])))
        input))

(defn- small-list [xs render separator]
  (let [items (take 5 xs)]
    (str (str/join separator (map render (take 4 items)))
         (when (= 5 (count items)) (str separator "…")))))

(defn- value-preview [ru? value depth]
  (cond
    (and (zero? depth) (coll? value)) "…"
    (map? value) (small-list (visible-fields value)
                             (fn [[k v]] (str (field-label ru? k) " · " (value-preview ru? v (dec depth)))) ", ")
    (sequential? value) (small-list value #(value-preview ru? % (dec depth)) ", ")
    (boolean? value) (phrase ru? (if value ["yes" "да"] ["no" "нет"]))
    (keyword? value) (humanize value)
    :else (clip (single-line value) max-preview-value-chars)))

(defn- input-value [ru? tool k v]
  (cond
    (and (= tool :write) (= k :content) (string? v))
    (str (count v) (phrase ru? [" characters" " симв."]))

    (= k :edits) (if (sequential? v) (str (count v)) (phrase ru? ["Specified" "Указаны"]))
    :else (value-preview ru? v 2)))

(defn- field-rows [ru? tool input budget]
  (let [fields (->> (visible-fields (if (map? input) input {}))
                    (sort-by (juxt #(get field-priority (first %) Long/MAX_VALUE) first))
                    (keep (fn [[k v]]
                            (let [value (input-value ru? tool k v)]
                              (when-not (str/blank? value)
                                [(clip (field-label ru? k) 32) value (code-fields k)]))))
                    (take max-preview-fields))]
    (loop [rows [] remaining budget fields (seq fields)]
      (if-let [[label value code?] (first fields)]
        (let [available (- remaining (count label) 3)]
          (if (pos? available)
            (let [value* (clip value (min max-preview-value-chars available))]
              (recur (conj rows [label value* code?]) (- available (count value*)) (next fields)))
            rows))
        rows))))

(defn- purpose [{:keys [input raw-input call]}]
  (some (fn [params]
          (when-let [value (or (:purpose params) (get params "purpose"))]
            (not-empty (single-line value))))
        [input raw-input (when call (calls/call-input call))]))

(defn- status-text [ru? status]
  (when-let [status (some-> status keyword)]
    (or (phrase ru? (status-labels (if (#{:ok :succeeded :completed} status) :done status)))
        (title-case (humanize status)))))

(defn- clean-title [value]
  (let [title (-> (or value "")
                  str
                  str/split-lines
                  first
                  (or "")
                  (str/replace #"^[\"'«]+|[\"'»]+$" "")
                  (str/replace #"\s+" " ")
                  str/trim)]
    (when-not (str/blank? title)
      (clip title max-title-chars))))

(defn fallback-title [user-request]
  (phrase (russian? user-request) ["Supporting actions" "Вспомогательные действия"]))

(defn- preview-card [system ru? {:keys [tool-name input status reason error error-type] :as receipt}]
  (let [tool (some-> tool-name keyword)
        action (or (phrase ru? (tool-labels tool))
                   (some-> tool humanize title-case not-empty)
                   (phrase ru? ["Tool" "Инструмент"]))
        args-budget (or (:args-preview-chars (display/channel-config system :telegram tool)) 1200)
        details (field-rows ru? tool input args-budget)
        reason (when-let [value (or reason error error-type)]
                 (not-empty (value-preview ru? value 2)))]
    {:action action
     :title (clip (or (purpose receipt) action) max-title-chars)
     :status (status-text ru? (if (= :approval-required (some-> error-type keyword))
                                :approval-required
                                (or (get-in receipt [:result :delivery-status]) status)))
     :fields (cond-> details reason (conj [(phrase ru? ["Reason" "Причина"]) (clip reason 240) false]))}))

(defn- rich-text [text] (str/escape text rich-literals))

(defn- card-text [rich? {:keys [title status fields]}]
  (let [header (str (if rich? (str "<b>" (rich-text title) "</b>") title)
                    (when status (str " · " (if rich? (rich-text status) status))))
        lines (map (fn [[label value code?]]
                     (if rich?
                       (str "<b>" (rich-text label) "</b> · "
                            (if code? (str "<code>" (rich-text value) "</code>") (rich-text value)))
                       (str label " · " value))) fields)]
    (str/join (if rich? "<br>\n" "\n") (cons header lines))))

(defn render-batch [system user-request title receipts]
  (when (seq receipts)
    (let [ru? (russian? user-request)
          cards (mapv #(preview-card system ru? %) receipts)
          actions (set (map :action cards))
          title (or (clean-title title)
                    (str (if (= 1 (count actions)) (:action (first cards)) (fallback-title user-request))
                         " · " (count cards)))]
      {:rich (str "<details><summary>" (rich-text title) "</summary>\n<blockquote>\n"
                  (str/join "\n<hr>\n" (map #(card-text true %) cards))
                  "\n</blockquote>\n</details>")
       :plain (str title "\n\n" (str/join "\n\n" (map #(card-text false %) cards)))})))

(defn- receipt-line [{:keys [tool-name status reason] :as receipt}]
  (str "- tool=" (or (some-> tool-name name) "unknown")
       " status=" (or (some-> status name) "unknown")
       (when-let [purpose (purpose receipt)]
         (str " purpose=" (pr-str (truncate purpose max-purpose-chars))))
       (when-let [reason* (some-> reason str str/trim not-empty)]
         (str " error=" (pr-str (truncate reason* max-purpose-chars))))))

(defn generate-title
  "Return a short activity title in the original request's language. Failures
   are non-fatal; caller keeps its deterministic fallback."
  [system session-id user-request receipts]
  (or
   (when-let [provider (or (:note-llm-provider system) (:llm-provider system))]
     (try
       (let [request* (truncate user-request max-request-chars)
             activity (str/join "\n" (map receipt-line (take max-receipts receipts)))
             response (llm/invoke
                       provider
                       {:model (config/active-model (config/llm-config (:config system)))
                        :session-id session-id
                        :messages
                        [{:role "system"
                          :content (str "Write a natural title for a collapsed tool-activity block. "
                                        "Use the same language as the user request. Describe completed activity, "
                                        "not implementation. Use 2-8 words, past tense, no tool names, counts, "
                                        "quotes, labels, or final punctuation. Output only the title.")}
                         {:role "user"
                          :content (str "User request:\n" request*
                                        "\n\nTool activity:\n" activity)}]
                        :max-tokens 40
                        :temperature 0.2
                        :metadata {:telegram-tool-summary-title true}})]
         (clean-title (if (map? response)
                        (or (:content response)
                            (llm-messages/content-text response)
                            "")
                        response)))
       (catch Exception _ nil)))
   (fallback-title user-request)))
