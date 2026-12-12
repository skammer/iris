(ns agent.telegram.sessions
  "Telegram chat to Iris session mapping."
  (:require
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.sessions.messages :as messages]
   [agent.runtime.tokens :as tokens]
   [agent.telegram.topics :as topics]
   [clojure.string :as str])
  (:import
   (java.time Instant LocalTime ZoneId)))

(def ^:private reset-modes #{:none :idle :daily :both})
(def ^:private continuity-message-limit 12)
(def ^:private continuity-token-limit 950)

(defn- chat-title [chat]
  (or (:title chat)
      (:username chat)
      (not-empty (str/trim (str (or (:first_name chat) "")
                            " "
                            (or (:last_name chat) ""))))
      (str (:id chat))))

(defn- session-title [chat]
  (str "Telegram: " (chat-title chat)
       (when-let [thread-id (:thread-id chat)] (str " · " (or (:topic-title chat) (str "Topic " thread-id))))))

(defn- normalize-mode [mode]
  (let [mode* (cond
                (keyword? mode) mode
                (string? mode) (keyword (str/lower-case mode))
                :else :none)]
    (if (contains? reset-modes mode*) mode* :none)))

(defn- reset-reason
  [policy mapping ^Instant now]
  (when (true? (get-in mapping [:metadata :session-reset-tracked?]))
    (try
      (let [mode (normalize-mode (:mode policy))
            updated-at (Instant/parse (:updated-at mapping))
            idle-minutes (long (or (:idle-minutes policy) 1440))
            at-hour (long (or (:at-hour policy) 4))
            idle? (and (#{:idle :both} mode)
                       (.isAfter now (.plusSeconds updated-at (* 60 idle-minutes))))
            zone (ZoneId/systemDefault)
            now-local (.atZone now zone)
            today-boundary (.atZone (.atTime (.toLocalDate now-local)
                                              (LocalTime/of (int at-hour) 0))
                                    zone)
            daily-boundary (if (.isAfter today-boundary now-local)
                             (.minusDays today-boundary 1)
                             today-boundary)
            daily? (and (#{:daily :both} mode)
                        (.isBefore updated-at (.toInstant daily-boundary)))]
        (cond
          idle? :idle
          daily? :daily
          :else nil))
      (catch Exception _
        nil))))

(defn- rotation [policy mapping now]
  (when-let [reason (reset-reason policy mapping now)]
    (let [previous-session-id (:session-id mapping)]
      {:reason reason
       :session-metadata {:telegram-previous-session-id previous-session-id}
       :entry {:type :message
               :payload {:role "system"
                         :content (case reason
                                    :idle "Session reset after inactivity."
                                    :daily "Session reset at the daily boundary.")
                         :excluded-from-context? true
                         :metadata {:previous-session-id previous-session-id
                                    :reason reason}}}})))

(defn- dialogue-line [{:keys [role content content-blocks]}]
  (let [text (if (seq content-blocks)
               (str/join "" (keep #(when (= :text (keyword (:type %))) (:text %)) content-blocks))
               content)
        text (if (= "assistant" role)
               (str/replace (or text "") #"(?is)<think>.*?(?:</think>|$)" "")
               text)]
    (when-not (str/blank? text)
      (str role ": " (str/trim text)))))

(defn previous-dialogue-context [store session]
  (when-let [previous-id (get-in session [:metadata :telegram-previous-session-id])]
    (let [transcript (->> (messages/recent-dialogue store previous-id continuity-message-limit)
                          (keep dialogue-line)
                          (str/join "\n\n"))
          trimmed? (> (tokens/estimate transcript) continuity-token-limit)
          recent-text (if trimmed?
                        (-> transcript str/reverse (tokens/fit-text continuity-token-limit) str/reverse)
                        transcript)]
      {:reference (str "The previous Telegram session in this chat or topic has session-id " previous-id
                       ". Use message_search and message_get with that session-id for details when needed.")
       :excerpt (when-not (str/blank? transcript)
                  (str "Earlier Telegram conversation for reference:\n"
                       (when trimmed? "[Earlier text omitted]\n")
                       recent-text))})))

(defn adopt-legacy! [store bot-id]
  (when (re-matches #"\d+" bot-id)
    (db/with-connection
     store
     #(db/execute! % ["UPDATE OR IGNORE channel_session_mappings
                       SET external_chat_id='bot:' || ? || ':' || external_chat_id
                       WHERE source='telegram' AND external_chat_id NOT LIKE 'bot:%'" bot-id]))))

(defn current? [store {:keys [bot-id chat]} session-id]
  (let [key (topics/session-key bot-id (:id chat) (:thread-id chat))]
    (= session-id (:session-id (sqlite/get-channel-session-mapping store :telegram key)))))

(defn ensure-session!
  ([store chat]
   (ensure-session! store chat nil (Instant/now)))
  ([store chat policy]
   (ensure-session! store chat policy (Instant/now)))
  ([store chat policy ^Instant now]
   (let [metadata {:chat chat
                   :session-reset-tracked? true}]
     (sqlite/ensure-channel-session!
      store
      {:source :telegram
       :external-chat-id (topics/session-key (:bot-id chat) (:id chat) (:thread-id chat))
       :title (session-title chat)
       :metadata metadata
       :now (str now)
       :touch? true
       :rotation-fn #(rotation policy % now)}))))

(defn reset-session!
  [store chat]
  (sqlite/reset-channel-session!
   store
    {:source :telegram
     :external-chat-id (topics/session-key (:bot-id chat) (:id chat) (:thread-id chat))
     :title (session-title chat)
     :metadata {:chat chat
                :session-reset-tracked? true}}))
