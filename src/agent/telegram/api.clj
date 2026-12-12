(ns agent.telegram.api
  "Telegram Bot API client and send helpers."
  (:require
   [agent.logging :as logging]
   [agent.telegram.access :as access]
   [agent.telegram.format :as fmt]
   [agent.telegram.rich :as rich]
   [agent.telegram.topics :as topics]
   [cheshire.core :as json]
   [clj-http.client :as http]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import (java.io ByteArrayOutputStream InputStream)))

(def ^:private telegram-api "https://api.telegram.org")
(def ^:private max-message-chars 4096)
(def ^:private max-source-chars 3400)
(def ^:private disabled-link-preview
  {:link_preview_options {:is_disabled true}})

(defn- parse-body [body]
  (cond
    (map? body) body
    (string? body) (try
                     (json/parse-string body true)
                     (catch com.fasterxml.jackson.core.JsonProcessingException _ nil))))

(defn- api-url [token method]
  (str telegram-api "/bot" token "/" method))

(def bot-id access/bot-id)

(def ^:dynamic *destination* nil)
(def ^:dynamic *request-timeouts* nil)

(def ^:private preview-methods
  #{"sendChatAction" "sendMessageDraft" "sendRichMessageDraft" "editEphemeralMessage"})

(defn- request-timeouts [method]
  (or *request-timeouts*
      (when (preview-methods method) {:socket-timeout 3000 :conn-timeout 2000})
      {:socket-timeout 70000 :conn-timeout 10000}))

(defn destination
  ([store chat-id thread-id] (destination store chat-id thread-id false))
  ([store chat-id thread-id forum?]
   {:store store :chat-id chat-id :thread-id thread-id :forum? forum?}))

(def ^:private topic-methods
  #{"sendMessage" "sendRichMessage" "sendMessageDraft" "sendRichMessageDraft"
    "sendChatAction" "sendPhoto" "sendDocument"})

(defn- target [method chat-id]
  (when (and (topic-methods method) (some? chat-id)
             (= (str chat-id) (str (:chat-id *destination*))))
    *destination*))

(defn- record-sent-message! [token route result]
  (when (and (:store route) (:message_id result))
    (try
      (topics/remember! (:store route) (bot-id token)
                        (or (get-in result [:chat :id]) (:chat-id route))
                        (:message_id result) (or (topics/thread-id result) (:thread-id route)))
      (catch Exception e
        (logging/log-error! :telegram/message-topic-write-failed e {}))))
  result)

(defn- perform-http!
  [method f]
  (try
    (f)
    (catch java.io.IOException e
      ;; The underlying exception can contain the Bot API URL and token.
      (throw (ex-info "Telegram HTTP transport failed"
                      {:type :telegram-transport-error
                       :method method :exception (-> e class .getSimpleName)})))))

(defn- checked-result [{:keys [status body]} method]
  (let [parsed (parse-body body)
        payload (when (map? parsed) parsed)]
    (if (and (<= 200 status 299) (true? (:ok payload)))
      (:result payload)
      (throw (ex-info "Telegram API request failed"
                      {:type :telegram-api-error
                       :method method
                       :status status
                       :body (select-keys payload [:error_code :description :parameters])})))))

(defn request!
  [token method body]
  (let [route (target method (:chat_id body))
        thread-id (or (:thread-id route) (when (and (:forum? route) (= "sendChatAction" method)) 1))
        payload (cond-> body thread-id (assoc :message_thread_id thread-id))]
    (record-sent-message!
     token route
     (checked-result (perform-http! method
                    #(http/post (api-url token method)
                                (merge {:body (json/generate-string payload)
                                        :content-type :json
                                        :accept :json
                                        :as :text
                                        :throw-exceptions false}
                                       (when (topic-methods method) {:retry-handler (constantly false)})
                                       (request-timeouts method))))
                     method))))

(defn multipart-request!
  [token method parts]
  (let [route (target method (some #(when (= "chat_id" (:name %)) (:content %)) parts))
        payload (cond-> parts (:thread-id route)
                  (conj {:name "message_thread_id" :content (str (:thread-id route))}))]
    (record-sent-message!
     token route
     (checked-result (perform-http! method
                    #(http/post (api-url token method)
                                {:multipart payload
                                 :accept :json
                                 :as :text
                                 :throw-exceptions false
                                 :retry-handler (constantly false)
                                 :socket-timeout 70000
                                 :conn-timeout 10000}))
                     method))))

(defn get-file!
  [token file-id]
  (request! token "getFile" {:file_id file-id}))

(defn- file-download-url [token file-path]
  (str telegram-api "/file/bot" token "/" file-path))

(defn download-file!
  ([token file-path] (download-file! token file-path (* 20 1024 1024)))
  ([token file-path limit]
   (when-not (and (integer? limit) (<= 0 limit))
     (throw (ex-info "Invalid Telegram attachment byte limit" {:type :validation-failed})))
   (perform-http!
    "downloadFile"
    (fn []
      (let [{:keys [status body]}
            (http/get (file-download-url token file-path)
                      {:as :stream :throw-exceptions false
                       :socket-timeout 70000 :conn-timeout 10000})]
        (with-open [^InputStream stream (or body (InputStream/nullInputStream))]
          (when-not (<= 200 status 299)
            (throw (ex-info "Telegram file download failed"
                            {:type :telegram-file-download-error :status status})))
          (let [buffer (byte-array 16384)
                output (ByteArrayOutputStream.)]
            (loop [total 0]
              (let [n (.read stream buffer 0 (int (min (alength buffer) (inc (- limit total)))))]
                (cond
                  (= -1 n) (.toByteArray output)
                  (> (+ total n) limit)
                  (throw (ex-info "Telegram attachment byte limit exceeded"
                                  {:type :telegram-media-too-large :max-download-bytes limit}))
                  :else (do (.write output buffer 0 n)
                            (recur (+ total n)))))))))))))

(defn get-updates!
  [token {:keys [offset timeout limit]
          :or {timeout 30 limit 100}}]
  (request! token "getUpdates"
            (cond-> {:timeout timeout
                     :limit limit
                     :allowed_updates ["message" "callback_query" "stopped_message_generation"
                                       "message_reaction" "message_reaction_count"]}
              offset (assoc :offset offset))))

(defn set-message-reaction!
  [token chat-id message-id emoji]
  (request! token "setMessageReaction"
            {:chat_id chat-id
             :message_id message-id
             :reaction (if emoji [{:type "emoji" :emoji emoji}] [])}))

(defn- text-payload
  [text]
  (let [s (str text)
        md (fmt/safe-md->markdown-v2 s)]
    (if (and md (<= (count md) max-message-chars))
      {:text md :parse_mode "MarkdownV2"}
      {:text (if (> (count s) max-message-chars)
               (subs s 0 max-message-chars)
               s)})))

(defn- without-link-preview [payload]
  (merge payload disabled-link-preview))

(declare send-message!)

(defn- rich-fallback? [error]
  (let [{:keys [type status]} (ex-data error)]
    (not (or (instance? InterruptedException error)
             (= :telegram-transport-error type)
             (= 429 status)
             (and status (<= 500 status))))))

(defn deliver-rich-chunks!
  "Fall back from the first failed chunk. The fallback receives the failure,
   the number already sent, and the remaining chunks."
  [chunks send-chunk! fallback!]
  (loop [idx 0 sent []]
    (if-let [chunk (get chunks idx)]
      (let [outcome (try
                      {:result (send-chunk! idx chunk)}
                      (catch InterruptedException e (throw e))
                      (catch Exception e {:error e}))]
        (if-let [error (:error outcome)]
          (if (rich-fallback? error)
            (into sent (fallback! error idx (subvec chunks idx)))
            (throw error))
          (recur (inc idx) (conj sent (:result outcome)))))
      sent)))

(defn- input-rich-message
  [markdown {:keys [media is-rtl? skip-entity-detection?]}]
  (cond-> {:markdown markdown}
    (seq media) (assoc :media media)
    (some? is-rtl?) (assoc :is_rtl (boolean is-rtl?))
    (some? skip-entity-detection?)
    (assoc :skip_entity_detection (boolean skip-entity-detection?))))

;; During a queued send retain only the outcomes of completed parts. On a
;; definite rate limit the worker can replay formatting without resending them.
(def ^:dynamic *send-progress* nil)

(defn- send-part! [token method body]
  (if-let [{:keys [previous completed]} *send-progress*]
    (let [part (get previous (count @completed))
          outcome (or part
                      (try
                        (select-keys (request! token method body) [:message_id])
                        (catch Exception e
                          ;; Replaying the same fallback keeps prior part IDs
                          ;; aligned with the actual calls to sendMessage.
                          (if (and (= method "sendRichMessage") (rich-fallback? e))
                            {:unsupported true :status (:status (ex-data e))}
                            (throw e)))))]
      (vswap! completed conj outcome)
      (if (:unsupported outcome)
        (throw (ex-info "Telegram rejected rich formatting"
                        {:type :telegram-api-error :status (or (:status outcome) 400)}))
        outcome))
    (request! token method body)))

(defn- send-rich-chunk!
  [token chat-id chunk opts]
  (send-part! token "sendRichMessage"
            (without-link-preview
             (cond-> {:chat_id chat-id
                      :rich_message (input-rich-message chunk opts)}
               (:reply-markup opts)
               (assoc :reply_markup (:reply-markup opts))
               (:ephemeral-message-parameters opts)
               (assoc :ephemeral_message_parameters (:ephemeral-message-parameters opts))))))

(defn- send-rich-chunks!
  [token chat-id markdown opts]
  (let [chunks (rich/final-chunks nil markdown)
        ephemeral-message-parameters (:ephemeral-message-parameters opts)]
    (when (and (< 1 (count chunks))
               (or ephemeral-message-parameters (seq (:media opts))))
      (throw (ex-info "Rich messages with media or ephemeral parameters must fit in one chunk"
                      {:type :telegram-rich-message-not-single-chunk
                       :chunk-count (count chunks)})))
    (mapv (fn [idx chunk]
            (send-rich-chunk! token chat-id chunk (when (zero? idx) opts)))
          (range)
          chunks)))

(defn- send-legacy-chunks!
  [token chat-id text reply-markup]
  (mapv (fn [idx chunk]
          (send-part! token "sendMessage"
                    (without-link-preview
                     (cond-> (assoc (text-payload chunk) :chat_id chat-id)
                       (and (zero? idx) reply-markup) (assoc :reply_markup reply-markup)))))
        (range)
        (fmt/chunk-markdown (str text) max-source-chars)))

(defn- send-rich-or-legacy!
  [token chat-id text opts]
  (deliver-rich-chunks!
   (rich/final-chunks nil text)
   (fn [idx chunk] (send-rich-chunk! token chat-id chunk (when (zero? idx) opts)))
   (fn [_ idx remaining]
     (if (zero? idx)
       (send-legacy-chunks! token chat-id text (:reply-markup opts))
       (into [] (mapcat #(send-message! token chat-id %)) remaining)))))

(defn send-message!
  [token chat-id text]
  (send-legacy-chunks! token chat-id text nil))

(defn send-plain-text! [token chat-id text]
  (mapv (fn [chunk]
          (send-part! token "sendMessage" (without-link-preview {:chat_id chat-id :text chunk})))
        (fmt/chunk-markdown text max-source-chars)))

(defn send-reply! [token chat-id {:keys [text thinking legacy-text legacy-thinking-html legacy-plain? rich? reply-markup]}]
  (let [plain (or legacy-text text)
        legacy! (fn [] (into (if (seq legacy-thinking-html)
                              [(send-part! token "sendMessage"
                                         {:chat_id chat-id :text legacy-thinking-html :parse_mode "HTML"})]
                              [])
                            (when-not (str/blank? plain)
                              (if legacy-plain?
                                (send-plain-text! token chat-id plain)
                                (send-legacy-chunks! token chat-id plain reply-markup)))))]
    (if rich?
      (deliver-rich-chunks!
       (rich/final-chunks thinking text)
       (fn [idx chunk]
         (send-rich-chunk! token chat-id chunk (when (zero? idx) {:reply-markup reply-markup})))
       (fn [_ idx remaining]
         (if (zero? idx)
           (legacy!)
           (into [] (mapcat #(send-legacy-chunks! token chat-id % nil)) remaining))))
      (legacy!))))

(defn send-message-with-reply-markup!
  [token chat-id text reply-markup]
  (send-rich-or-legacy! token chat-id text {:reply-markup reply-markup}))

(defn send-html-message-with-reply-markup!
  [token chat-id text reply-markup]
  (send-rich-or-legacy! token chat-id text {:reply-markup reply-markup}))

(defn send-html-message!
  [token chat-id text]
  (send-rich-or-legacy! token chat-id text nil))

(defn send-chat-action!
  [token chat-id action]
  (request! token "sendChatAction"
            {:chat_id chat-id
             :action action}))

(defn answer-callback-query!
  ([token callback-query-id] (answer-callback-query! token callback-query-id nil))
  ([token callback-query-id opts]
   (request! token "answerCallbackQuery"
             (merge {:callback_query_id callback-query-id} (or opts {})))))

(defn edit-message-reply-markup!
  [token chat-id message-id reply-markup]
  (request! token "editMessageReplyMarkup"
            (cond-> {:chat_id chat-id
                     :message_id message-id}
              (some? reply-markup) (assoc :reply_markup reply-markup))))

(defn edit-rich-message!
  [token chat-id message-id markdown]
  (request! token "editMessageText"
            (without-link-preview
             {:chat_id chat-id
              :message_id message-id
              :rich_message {:markdown markdown}})))

(defn send-rich-message!
  "Sends a rich message. Supports Bot API 10.3 embedded media references and
   ephemeral-message parameters through opts."
  ([token chat-id markdown] (send-rich-message! token chat-id markdown nil))
  ([token chat-id markdown opts]
   (send-rich-chunks! token chat-id markdown (or opts {}))))

(defn send-rich-message-draft!
  "Streams a partial rich message as an ephemeral draft (private chats only).
   Re-sending with the same draft-id animates the update; the draft must be
   finalized with send-rich-message!."
  ([token chat-id draft-id markdown]
   (send-rich-message-draft! token chat-id draft-id markdown nil))
  ([token chat-id draft-id markdown {:keys [can-stop? keep-on-stop?]}]
   (request! token "sendRichMessageDraft"
             (without-link-preview
              (cond-> {:chat_id chat-id
                       :draft_id draft-id
                       :rich_message {:markdown markdown}}
                (some? can-stop?) (assoc :can_stop (boolean can-stop?))
                (some? keep-on-stop?) (assoc :keep_on_stop (boolean keep-on-stop?)))))))

(defn send-message-draft!
  ([token chat-id draft-id text]
   (send-message-draft! token chat-id draft-id text nil))
  ([token chat-id draft-id text {:keys [can-stop? keep-on-stop?]}]
   (let [s (str text)
         clamped (if (> (count s) max-source-chars)
                   (subs s 0 max-source-chars)
                   s)
         payload (text-payload clamped)]
     (request! token "sendMessageDraft"
               (without-link-preview
                (cond-> (merge {:chat_id chat-id :draft_id draft-id} payload)
                  (some? can-stop?) (assoc :can_stop (boolean can-stop?))
                  (some? keep-on-stop?) (assoc :keep_on_stop (boolean keep-on-stop?))))))))

(defn edit-ephemeral-rich-message!
  [token chat-id receiver-user-id ephemeral-message-id markdown]
  (request! token "editEphemeralMessageText"
            (without-link-preview
             {:chat_id chat-id
              :receiver_user_id receiver-user-id
              :ephemeral_message_id ephemeral-message-id
              :rich_message {:markdown markdown}})))

(defn edit-ephemeral-message-media!
  [token chat-id receiver-user-id ephemeral-message-id media]
  (request! token "editEphemeralMessageMedia"
            {:chat_id chat-id
             :receiver_user_id receiver-user-id
             :ephemeral_message_id ephemeral-message-id
             :media media}))

(defn edit-ephemeral-message-media-file!
  [token chat-id receiver-user-id ephemeral-message-id media file]
  (let [attachment-name "ephemeral_media"
        media* (assoc media :media (str "attach://" attachment-name))]
    (multipart-request!
     token
     "editEphemeralMessageMedia"
     [{:name "chat_id" :content (str chat-id)}
      {:name "receiver_user_id" :content (str receiver-user-id)}
      {:name "ephemeral_message_id" :content (str ephemeral-message-id)}
      {:name "media" :content (json/generate-string media*)}
      {:name attachment-name :content (io/file file)}])))

(defn delete-ephemeral-message!
  [token chat-id receiver-user-id ephemeral-message-id]
  (request! token "deleteEphemeralMessage"
            {:chat_id chat-id
             :receiver_user_id receiver-user-id
             :ephemeral_message_id ephemeral-message-id}))

(defn- attachment-payload
  [chat-id media-key media caption]
  (let [base {:chat_id chat-id media-key media}]
    (if (str/blank? caption)
      base
      (let [{:keys [text parse_mode]} (text-payload caption)]
        (cond-> (assoc base :caption text)
          parse_mode (assoc :parse_mode parse_mode))))))

(defn send-photo!
  ([token chat-id photo] (send-photo! token chat-id photo nil))
  ([token chat-id photo caption]
   (request! token "sendPhoto" (attachment-payload chat-id :photo photo caption))))

(defn send-document!
  ([token chat-id document] (send-document! token chat-id document nil))
  ([token chat-id document caption]
   (request! token "sendDocument" (attachment-payload chat-id :document document caption))))

(defn- send-document-part! [token chat-id part caption]
  (let [caption-payload (when-not (str/blank? caption) (text-payload caption))
        parts (cond-> [{:name "chat_id" :content (str chat-id)} part]
                (:text caption-payload)
                (conj {:name "caption" :content (:text caption-payload)})
                (:parse_mode caption-payload)
                (conj {:name "parse_mode" :content (:parse_mode caption-payload)}))]
    (multipart-request! token "sendDocument" parts)))

(defn send-document-file!
  ([token chat-id file] (send-document-file! token chat-id file nil))
  ([token chat-id file caption]
   (send-document-part! token chat-id {:name "document" :content (io/file file)} caption)))

(defn send-document-bytes! [token chat-id bytes filename caption]
  (send-document-part! token chat-id {:content bytes :name filename :part-name "document"
                                      :mime-type "application/octet-stream"}
                       caption))
