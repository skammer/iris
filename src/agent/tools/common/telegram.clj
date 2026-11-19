(ns agent.tools.common.telegram
  "Telegram outbound tools.
   Tools read :telegram-chat-id from execution context (set by the
   Telegram adapter when invoking chat/run!). Bot token is closed over
   at registration time."
  (:require
   [agent.persistence.sqlite.telegram-reactions :as reactions]
   [agent.telegram.api :as telegram-api]
   [agent.telegram.topics :as topics]
   [agent.tools.core :as tools]
   [clojure.java.io :as io]
   [clojure.string :as str]))

(defn- require-chat-id! [context tool-name]
  (or (:telegram-chat-id context)
      (throw (tools/tool-error :missing-context
                               (str (name tool-name) " requires a Telegram session: no :telegram-chat-id in context")
                               {:tool-name tool-name}))))

(defn- require-non-blank! [tool-name field value]
  (when (or (not (string? value)) (str/blank? value))
    (throw (tools/validation-error (str (name tool-name) " requires non-blank " (name field))
                                   {:tool-name tool-name :field field}))))

(defn- destination [store context chat-id]
  (telegram-api/destination store chat-id (:telegram-thread-id context)))

(defn- reaction-message-id
  [tool-name {:keys [target message-id]} context]
  (when (and target message-id)
    (throw (tools/validation-error "Specify target or message-id"
                                   {:tool-name tool-name})))
  (if target
    (let [id (get context (if (= "reply" target)
                            :telegram-reply-message-id
                            :telegram-message-id))]
      (if (pos-int? id)
        id
        (throw (tools/tool-error :missing-context
                                 "This turn has no such Telegram message. Provide a known message-id."
                                 {:tool-name tool-name}))))
    message-id))

(defn create-list-reactions-tool
  [store {:keys [bot-token]}]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :telegram_list_reactions
     "Read recent reaction changes and anonymous count snapshots received from Telegram for this chat, newest first. Use when asked about reactions or when a reaction is relevant to the request. For one message use target=current, target=reply (the message the user replied to), or a known message-id. Empty history means no matching updates were received."
     :category :messaging
     :input-schema [:map {:closed true}
                    [:target {:optional true} [:enum "current" "reply"]]
                    [:message-id {:optional true} [:int {:min 1}]]
                    [:limit {:optional true} [:int {:min 1 :max 50}]]]
     :operation :read)
    :execute-fn
    (fn [{:keys [limit] :or {limit 20} :as input} context]
      (let [tool-name :telegram_list_reactions
            chat-id (require-chat-id! context tool-name)
            message-id (reaction-message-id tool-name input context)]
        (cond-> {:events (reactions/recent store (telegram-api/bot-id bot-token)
                                          chat-id message-id limit (:telegram-thread-id context)
                                          (:telegram-topic-scoped? context))}
          (:telegram-message-id context)
          (assoc :current-message-id (:telegram-message-id context))
          (:telegram-reply-message-id context)
          (assoc :replied-to-message-id (:telegram-reply-message-id context)))))}))

(defn create-react-tool
  [{:keys [bot-token store]}]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :telegram_react
     "Set one standard emoji reaction on a message in this Telegram chat when requested or appropriate. Pass null as emoji to remove the bot's reaction. Defaults to the current incoming message. Use target=reply for the message the user replied to, or pass a known message-id to select a specific message. Never guess an ID."
     :category :messaging
     :input-schema [:map {:closed true}
                    [:emoji [:maybe [:string {:min 1 :max 32}]]]
                    [:target {:optional true} [:enum "current" "reply"]]
                    [:message-id {:optional true} [:int {:min 1}]]]
     :operation :act)
    :execute-fn
    (fn [{:keys [emoji target message-id] :as input} context]
      (let [tool-name :telegram_react
            chat-id (require-chat-id! context tool-name)
            target-id (reaction-message-id tool-name
                                           (cond-> input
                                             (not (or target message-id)) (assoc :target "current"))
                                           context)
            topic (topics/thread-for store (telegram-api/bot-id bot-token) chat-id target-id)
            expected (or (:telegram-thread-id context) 0)]
        (when (or (and (:telegram-topic-scoped? context) (not= expected topic))
                  (and (some? topic) (not= expected topic)))
          (throw (tools/tool-error :telegram-message-outside-topic
                                   "Telegram message is outside the current topic or its topic is unknown"
                                   {:message-id target-id})))
        (when (some? emoji)
          (require-non-blank! tool-name :emoji emoji))
        (when-not (true? (telegram-api/set-message-reaction! bot-token chat-id target-id emoji))
          (throw (tools/tool-error :telegram-reaction-failed "Telegram did not confirm the reaction"
                                   {:message-id target-id})))
        {:message-id target-id :emoji emoji :applied true}))}))

(def ^:private sample-document-url
  "https://www.w3.org/WAI/ER/tests/xhtml/testfiles/resources/pdf/dummy.pdf")

(defn- expand-home [path]
  (let [home (System/getProperty "user.home")]
    (cond
      (= path "~") home
      (str/starts-with? path "~/") (str home (subs path 1))
      :else path)))

(defn- canonical-path [path]
  (.getCanonicalPath (io/file (expand-home path))))

(defn- within-root? [roots path]
  (let [target (canonical-path path)]
    (some #(or (= target %)
               (str/starts-with? target (str % java.io.File/separator)))
          roots)))

(defn- local-file [roots document]
  (when (and (string? document)
             (or (str/starts-with? document "/")
                 (str/starts-with? document ".")
                 (str/starts-with? document "~")))
    (let [path (canonical-path document)
          file (io/file path)]
      (when-not (within-root? roots path)
        (throw (tools/tool-error :path-not-allowed
                                 "Document path is outside allowed roots"
                                 {:path path :roots roots})))
      (when-not (.isFile file)
        (throw (tools/tool-error :not-found "Document file not found" {:path path})))
      file)))

(defn create-send-photo-tool
  [{:keys [bot-token store]}]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :telegram_send_photo
     "Send a photo to the current Telegram chat. Use when the user asked for an image, when an image is the most direct answer, or when an image was generated/fetched and should be delivered to the user."
     :category :messaging
     :input-schema [:map {:closed true}
                    [:photo :string]
                    [:caption {:optional true} :string]]
     :operation :act)
    :execute-fn
    (fn [input context]
      (let [chat-id (require-chat-id! context :telegram_send_photo)
            photo (:photo input)
            caption (:caption input)]
        (require-non-blank! :telegram_send_photo :photo photo)
        (binding [telegram-api/*destination* (destination store context chat-id)]
          (telegram-api/send-photo! bot-token chat-id photo caption))
        {:sent true :chat-id chat-id :photo photo :caption caption}))}))

(defn create-send-document-tool
  [{:keys [bot-token store document-roots max-document-bytes]
    :or {document-roots ["."]
         max-document-bytes (* 20 1024 1024)}}]
  (let [roots (mapv canonical-path document-roots)]
    (tools/create-tool
     {:description
      (tools/create-tool-description
       :telegram_send_document
       "Send a document/file to the current Telegram chat. Accepts public URL, Telegram file_id, or local path under allowed document roots. If the user asks for any/example document and gives no source, omit document to send a small sample PDF."
       :category :messaging
       :input-schema [:map {:closed true}
                      [:document {:optional true} [:maybe :string]]
                      [:caption {:optional true} :string]]
       :operation :act)
      :execute-fn
      (fn [input context]
        (let [chat-id (require-chat-id! context :telegram_send_document)
              document (if (str/blank? (or (:document input) ""))
                         sample-document-url
                         (:document input))
              caption (:caption input)]
          (if-let [file (local-file roots document)]
            (do
              (when (> (.length file) max-document-bytes)
                (throw (tools/tool-error :file-too-large
                                         "Document exceeds max-document-bytes"
                                         {:path (.getCanonicalPath file)
                                          :size (.length file)
                                          :max-document-bytes max-document-bytes})))
              (binding [telegram-api/*destination* (destination store context chat-id)]
                (telegram-api/send-document-file! bot-token chat-id file caption))
              {:sent true :chat-id chat-id :document (.getCanonicalPath file) :caption caption :uploaded? true})
            (do
              (binding [telegram-api/*destination* (destination store context chat-id)]
                (telegram-api/send-document! bot-token chat-id document caption))
              {:sent true :chat-id chat-id :document document :caption caption}))))})))

(defn- keyboard-rows [choices]
  (mapv (fn [row]
          (mapv (fn [choice] {:text choice}) row))
        (partition-all 2 choices)))

(defn- reply-keyboard
  [{:keys [choices one-time-keyboard resize-keyboard input-placeholder]}]
  (cond-> {:keyboard (keyboard-rows choices)
           :resize_keyboard (not (false? resize-keyboard))
           :one_time_keyboard (not (false? one-time-keyboard))}
    (not (str/blank? input-placeholder))
    (assoc :input_field_placeholder input-placeholder)))

(defn create-ask-tool
  [{:keys [bot-token store reply-keyboards ask-timeout-seconds]}]
  (let [reply-keyboards (or reply-keyboards (atom {}))
        timeout-ms (* 1000 (long (or ask-timeout-seconds 3600)))]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :telegram_ask
     "Ask the current Telegram user to choose an answer. This pauses the request until the user taps a choice. Call this tool by itself."
     :category :messaging
     :input-schema [:map {:closed true}
                    [:question :string]
                    [:choices [:vector {:min 1 :max 12} :string]]
                    [:one-time-keyboard {:optional true} :boolean]
                    [:resize-keyboard {:optional true} :boolean]
                    [:input-placeholder {:optional true} :string]]
     :operation :act)
    :execute-fn
    (fn [input context]
      (if-let [park! (:park-user-answer! context)]
        (do
          (require-chat-id! context :telegram_ask)
          (park! input context))
        (let [chat-id (require-chat-id! context :telegram_ask)
            key (topics/conversation-key chat-id (:telegram-thread-id context))
            question (:question input)
            choices (mapv str (:choices input))
            ask-id (str (java.util.UUID/randomUUID))
            previous (get @reply-keyboards key)]
        (require-non-blank! :telegram_ask :question question)
        (doseq [choice choices]
          (require-non-blank! :telegram_ask :choices choice))
        (swap! reply-keyboards assoc key {:id ask-id})
        (some-> (:future previous) future-cancel)
        (binding [telegram-api/*destination* (destination store context chat-id)]
          (try
            (telegram-api/send-message-with-reply-markup!
           bot-token
           chat-id
           question
           (reply-keyboard (assoc input :choices choices)))
          (let [expiry (future
                         (Thread/sleep timeout-ms)
                         (when (= ask-id (:id (get @reply-keyboards key)))
                           (try
                             (telegram-api/send-message-with-reply-markup!
                              bot-token chat-id "Question expired."
                              {:remove_keyboard true})
                             (finally
                               (swap! reply-keyboards
                                      (fn [pending]
                                        (if (= ask-id (:id (get pending key)))
                                          (dissoc pending key)
                                          pending)))))))]
            (swap! reply-keyboards
                   (fn [pending]
                     (if (= ask-id (:id (get pending key)))
                       (assoc-in pending [key :future] expiry)
                       (do (future-cancel expiry) pending)))))
          (catch Exception e
            (swap! reply-keyboards
                   (fn [pending]
                     (if (= ask-id (:id (get pending key)))
                       (dissoc pending key)
                       pending)))
            (throw e))))
        {:sent true
         :chat-id chat-id
         :awaiting-reply true
         :choices choices})))})))

(defn enabled?
  [{:keys [bot-token]}]
  (not (str/blank? bot-token)))
