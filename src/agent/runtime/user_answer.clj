(ns agent.runtime.user-answer
  "Tools and adapter input for durable questions in managed conversations."
  (:require
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.user-answer-waits :as waits]
   [agent.security :as security]
   [agent.tools.core :as tools]
   [clojure.set :as set]
   [clojure.string :as str])
  (:import (java.time Instant)))

(def tool-names #{:ask_user :telegram_ask})
(def web-scope {:type "web"})

(defn telegram-scope
  ([bot-id chat-id user-id] (telegram-scope bot-id chat-id user-id nil))
  ([bot-id chat-id user-id thread-id]
   (when (and bot-id chat-id user-id)
     (cond-> {:type "telegram" :bot-id (str bot-id) :chat-id (str chat-id) :user-id (str user-id)}
       thread-id (assoc :thread-id thread-id)))))

(defn public-state [wait]
  (select-keys wait [:id :session-id :request-id :step :tool-call-id :question :choices
                     :phase :created-at :expires-at :decided-at :continuation-request-id]))

(defn cancel! [system session-id scope id]
  (let [wait (waits/cancel! (:store system) session-id scope id)]
    (when-let [emit! (:event-sink system)]
      (emit! {:event-type :user-answer-wait-settled :entity-type :session :entity-id session-id
              :request-id (:request-id wait) :payload {:wait-id id :phase (:phase wait)}}))
    wait))

(defn park! [store scope execution {:keys [question choices]} timeout-seconds]
  (when-not (and (string? question) (not (str/blank? question)) (<= (count question) 2048)
                 (every? #(and (string? %) (not (str/blank? %)) (<= (count %) 80)) choices)
                 (= (count choices) (count (distinct choices))))
    (throw (tools/validation-error "Use a non-blank question and distinct, non-blank choices" {})))
  (let [{:keys [session-id request-id request-attempt-id tool-step tool-call-id]} execution
        wait (waits/park! store {:id (db/uuid-str) :session-id session-id :request-id request-id
                                 :attempt-id request-attempt-id :step (or tool-step 0) :tool-call-id tool-call-id
                                 :scope scope :question question :choices (vec choices)
                                 :expires-at (str (.plusSeconds (Instant/now) (long timeout-seconds)))})]
    {:awaiting-reply true :user-answer-wait (public-state wait)}))

(defn create-tool []
  (tools/create-tool
   {:description (tools/create-tool-description
                  :ask_user
                  "Ask one question and pause this request until the user explicitly answers. Use only when their answer is needed to proceed. Call this tool by itself. If choices are provided, the user chooses one."
                  :category :messaging
                  :input-schema [:map {:closed true}
                                 [:question [:string {:min 1 :max 2048}]]
                                 [:choices {:optional true} [:vector {:min 1 :max 12} [:string {:min 1 :max 80}]]]]
                  :operation :act)
    :execute-fn (fn [input context]
                  ((:park-user-answer! context) input context))}))

(defn- answer-text [{:keys [choices id]} {:keys [answer choice]}]
  (let [value (if (some? choice)
                (when (and (integer? choice) (<= 0 choice) (< choice (count choices)))
                  (get choices choice))
                answer)]
    (when-not (and (not (and (some? choice) (some? answer))) (string? value)
                   (not (str/blank? value)) (<= (count value) 8192)
                   (or (empty? choices) (some #{value} choices)))
      (throw (tools/validation-error "Provide an answer from the offered choices or text for a free-form question"
                                     {:wait-id id})))
    value))

(defn- deserialize-actions [actions]
  (update-vals actions #(set (map keyword %))))

(defn answer-options
  "Construct a normal durable chat continuation. Its admission and the answer
   share one transaction. The same answer can re-admit an unstarted request."
  [system session-id channel id answer]
  (let [store (:store system)
        wait (waits/require-scoped! (waits/get-wait store id) session-id channel id)
        text (answer-text wait answer)
        answer-hash (security/sha256-hex text)
        continuation-id (str "user-answer:" id)
        {:keys [phase scope]} wait
        profile (keyword (:permission-profile scope))
        permissions (set/intersection (set (map keyword (:permissions scope)))
                                      (set (get-in system [:config :tools :permissions profile])))
        admit! #(waits/admit-answer! % session-id channel id answer-hash continuation-id)]
    (when (= :cancelled phase)
      (throw (tools/tool-error :user-answer-conflict "Question was cancelled" {:wait-id id})))
    (when (= :expired phase)
      (throw (tools/tool-error :user-answer-expired "Question expired" {:wait-id id})))
    (when (and (= :answered phase) (not= answer-hash (:answer-hash wait)))
      (throw (tools/tool-error :user-answer-conflict "Question already has an answer" {:wait-id id})))
    {:session-id session-id :request-id continuation-id
     :messages [{:role "user" :content text}]
     :user-message-metadata {:user-answer-wait-id id :parent-request-id (:request-id wait)}
     :context (cond-> (assoc (select-keys scope [:workspace-root :working-dir]) :permissions permissions)
                (= "telegram" (:type channel)) (assoc :telegram-chat-id (parse-long (:chat-id channel)))
                (:thread-id channel) (assoc :telegram-thread-id (:thread-id channel) :telegram-topic-scoped? true))
     :user-answer-channel channel
     :permission-profile profile
     :tool-bundle (some-> (:tool-bundle scope) keyword)
     :allowed-tools (some->> (:allowed-tools scope) (map keyword) set)
     :allowed-actions (some-> (:allowed-actions scope) deserialize-actions)
     :submission-scope (keyword (:type channel))
     :require-idle? true :skip-loop-command? true
     :on-admit! admit! :on-resume-unstarted! admit!}))
