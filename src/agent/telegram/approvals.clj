(ns agent.telegram.approvals
  "Telegram inline-keyboard tool approvals."
  (:require
   [agent.persistence.sqlite.approval-waits :as waits]
   [agent.telegram.access :as access]
   [agent.telegram.api :as tg-api]
   [agent.telegram.sessions :as sessions]
   [agent.telegram.topics :as topics]
   [agent.runtime.approval-wait :as approval-wait]
   [agent.tools.approvals :as tool-approvals]
   [agent.tools.core :as tools]
   [agent.tools.display :as tool-display]
   [agent.util :as util]
   [cheshire.core :as json]
   [clojure.string :as str]))

(def ^:private callback-prefix "ta")
(def ^:private legacy-details-limit 2950)
(def ^:private rich-card-limit 32000)

(defn- callback-data [action approval-id]
  (str callback-prefix ":" (name action) ":" approval-id))

(defn parse-callback [data]
  (let [[prefix action approval-id extra] (str/split (or data "") #":" 4)]
    (when (and (= callback-prefix prefix)
               (contains? #{"run" "deny"} action)
               (not (str/blank? approval-id))
               (nil? extra))
      {:action (keyword action)
       :approval-id approval-id})))

(defn- truncate [s max-chars]
  (util/truncate s max-chars (constantly "\n[truncated]")))

(defn- approval-reason [approval]
  (or (some-> (:reason approval) str str/trim not-empty)
      "Agent requested tool execution"))

(defn- approval-details [approval]
  (str "approval_id: " (:id approval) "\n"
       "input:\n"
       (json/generate-string (:input approval) {:pretty true})))

(defn- complete-legacy? [approval]
  (<= (count (tool-display/escape-html (approval-details approval))) legacy-details-limit))

(defn- card-heading [approval complete?]
  (str "Tool approval required\n"
       "Tool: " (tool-display/escape-html (:tool-name approval)) "\n"
       "Reason: " (tool-display/escape-html-truncated (approval-reason approval) 300) "\n"
       (when-not complete?
         "Полный запрос слишком длинный для Telegram. Подтвердить можно только в Web UI → Tools → Tool Approvals.\n")
       (when-let [{:keys [decision reason]} (:magi-review approval)]
         (str "MAGI · " (tool-display/escape-html (name decision))
              " — " (tool-display/escape-html-truncated reason 600) "\n"))))

(defn card-html [approval]
  (str (card-heading approval (complete-legacy? approval))
       "<blockquote expandable>details\n\n<code>"
       (tool-display/escape-html-truncated (approval-details approval) legacy-details-limit)
       "</code></blockquote>"))

(defn- rich-buttons-html
  [approval-id status complete?]
  (if status
    (let [[label style] (case status
                          :running ["Running" "primary"]
                          :completed ["Completed" "success"]
                          :denied ["Denied" "danger"]
                          :failed ["Failed" "danger"])]
      (str "<tg-button-row align=\"left\">"
           "<tg-button type=\"disabled\" style=\"" style "\">"
           label
           "</tg-button></tg-button-row>"))
    (str "<tg-button-row align=\"left\">"
         (when complete?
           (str "<tg-button type=\"callback_data\" style=\"success\" data=\""
         (callback-data :run approval-id)
         "\">Approve &amp; run</tg-button>"))
         "<tg-button type=\"callback_data\" style=\"danger\" data=\""
         (callback-data :deny approval-id)
         "\">Deny</tg-button>"
         "</tg-button-row>")))

(defn- rich-card [approval status complete?]
   (let [details (if complete? (approval-details approval) (truncate (approval-details approval) 2000))
         ;; A command can itself contain a fenced Markdown document.
         fence (apply str (repeat (inc (reduce max 2 (map count (re-seq #"`+" details)))) "`"))]
     (str (card-heading approval complete?)
          "\n<details><summary>Аргументы</summary>\n\n"
          fence "\n" details "\n" fence "\n\n</details>\n\n"
          (rich-buttons-html (:id approval) status complete?))))

(defn- full-rich-card [approval]
  (let [card (rich-card approval nil true)]
    (when (<= (count card) rich-card-limit) card)))

(defn rich-card-html
  ([approval] (rich-card-html approval nil))
  ([approval status]
   (if-let [full (full-rich-card approval)]
     (if status (rich-card approval status true) full)
     (rich-card approval status false))))

(defn keyboard [approval-id]
  {:inline_keyboard [[{:text "Approve & run"
                       :callback_data (callback-data :run approval-id)}
                      {:text "Deny"
                       :callback_data (callback-data :deny approval-id)}]]})

(defn- card-keyboard [approval]
  (cond-> (keyboard (:id approval))
    (not (complete-legacy? approval)) (update-in [:inline_keyboard 0] subvec 1)))

(defn send-card!
  [system config opts chat-id approval]
  (let [token (:bot-token config)
        rich? (true? (:rich-messages? config))
        send-rich! (or (:send-rich-message-fn opts)
                       (fn [cid markdown]
                         (tg-api/send-rich-message! token cid markdown)))
        send-legacy! (or (:send-html-message-with-reply-markup-fn opts)
                         (fn [cid text reply-markup]
                           (tg-api/send-html-message-with-reply-markup!
                            token cid text reply-markup)))]
    (if-let [enqueue! (:enqueue-interaction! opts)]
      (enqueue! :approval (:id approval)
                (cond-> {:text (card-html approval) :markup (card-keyboard approval) :approval-id (:id approval)}
                  rich? (assoc :rich (rich-card-html approval))))
      (let [legacy! #(send-legacy! chat-id (card-html approval) (card-keyboard approval))
            sent (if rich?
                   (tg-api/deliver-rich-chunks! [(rich-card-html approval)]
                                                (fn [_ chunk] (send-rich! chat-id chunk))
                                                (fn [_ _ _] [(legacy!)]))
                   (legacy!))]
        (waits/remember-card! (:store system) (:id approval) (:message_id (first (flatten [sent]))))
        sent))))

(defn- actor [callback-query]
  (str "telegram:" (get-in callback-query [:from :id])))

(defn callback-wait [store config callback id]
  (let [wait (waits/get-wait store id)
        route (get-in wait [:scope :telegram-handoff-route])
        message (:message callback)
        chat-id (get-in message [:chat :id])
        user (get-in callback [:from :id])]
    (when-not (and route (:user-id route) (access/authorized-route? config route)
                   (access/approver? config route user)
                   (pos-int? (:card-message-id wait))
                   (= (:card-message-id wait) (:message_id message))
                   (sessions/current? store route (:session-id wait)))
      (throw (tools/tool-error :approval-forbidden "Approval is not available in this conversation")))
    (approval-wait/assert-telegram-scope! store id chat-id
                                         (or (topics/thread-id message) (:thread-id tg-api/*destination*)))
    wait))

(defn- ensure-approved-for-run!
  [store approval-id actor]
  (try
    (tool-approvals/approve! store approval-id actor "approved in telegram")
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (if (= :approval-decision-conflict (:type data))
          (let [approval (tool-approvals/get-request store approval-id)]
            (when-not (= "approved" (:status approval))
              (throw e))
            approval)
          (throw e))))))

(defn- ensure-denied!
  [store approval-id actor]
  (try
    (tool-approvals/deny! store approval-id actor "denied in telegram")
    {:already? false}
    (catch clojure.lang.ExceptionInfo e
      (let [data (ex-data e)]
        (if (= :approval-decision-conflict (:type data))
          (let [approval (tool-approvals/get-request store approval-id)]
            (when-not (= "denied" (:status approval))
              (throw e))
            {:already? true})
          (throw e))))))

(defn- status-text [tool-name execution result]
  (str (name tool-name) " status: "
       (case (:phase execution) :succeeded "ok" :failed "failed" "unknown")
       (when-let [reason (:error-type execution)] (str " (" (name reason) ")"))
       (when (and (some? (:exit result)) (not= 0 (:exit result))) (str " · exit " (:exit result)))))

(defn- remove-callback-keyboard!
  [safe-telegram! system config opts chat-id message-id]
  (let [token (:bot-token config)
        edit! (or (:edit-message-reply-markup-fn opts)
                  (fn [cid mid reply-markup]
                    (tg-api/edit-message-reply-markup! token cid mid reply-markup)))]
    (safe-telegram! system chat-id :approval-keyboard-clear
                    #(edit! chat-id message-id nil))))

(defn- settle-approval-card!
  [safe-telegram! system config opts callback-query approval status]
  (let [chat-id (get-in callback-query [:message :chat :id])
        message-id (get-in callback-query [:message :message_id])]
    (if (some? (get-in callback-query [:message :rich_message]))
      (let [token (:bot-token config)
            edit! (or (:edit-rich-message-fn opts)
                      (fn [cid mid markdown]
                        (tg-api/edit-rich-message! token cid mid markdown)))]
        (safe-telegram! system chat-id :approval-rich-update
                        #(edit! chat-id message-id
                                (rich-card-html approval status))))
      (when (contains? #{:running :denied :failed} status)
        (remove-callback-keyboard! safe-telegram! system config opts chat-id message-id)))))

(defn close-reset-cards! [safe-telegram! system config opts chat-id session-id]
  (doseq [{:keys [approval_id card_message_id]} (waits/reset-cards (:store system) session-id)]
    (let [message (cond-> {:chat {:id chat-id} :message_id card_message_id}
                    (:rich-messages? config) (assoc :rich_message {}))]
      (settle-approval-card! safe-telegram! system config opts {:message message}
                             (tool-approvals/get-request (:store system) approval_id) :denied))))

(defn answer-callback!
  [safe-telegram! system config opts callback-query text & [{:keys [alert?]}]]
  (let [token (:bot-token config)
        answer! (or (:answer-callback-query-fn opts)
                    (fn [callback-query-id body]
                      (tg-api/answer-callback-query! token callback-query-id body)))]
    (safe-telegram! system
                    (get-in callback-query [:message :chat :id])
                    :callback-answer
                    #(answer! (:id callback-query)
                              (cond-> {}
                                (not (str/blank? text)) (assoc :text text)
                                alert? (assoc :show_alert true))))))

(defn process-callback!
  [safe-telegram! continue! system config opts callback-query {:keys [action approval-id]} wait]
  (let [store (:store system)
        chat-id (get-in callback-query [:message :chat :id])
        actor* (actor callback-query)
        stopped? (:stopped? opts)
        ack! #(answer-callback! safe-telegram! system config opts callback-query %)
        send! (or (:send-message-fn opts) #(tg-api/send-message! (:bot-token config) %1 %2))
        notify! (fn [text]
                  (safe-telegram! system chat-id :approval-status #(send! chat-id text)))
        settle! #(settle-approval-card! safe-telegram! system config opts callback-query
                                        (tool-approvals/get-request store approval-id) %)
        next! #(when (and (not @stopped?) (waits/step-ready? store wait))
                 (continue! wait))]
    (cond
      (not= :waiting (:phase wait))
      (ack! (if (= :approval-denied (:error-type wait)) "Already denied." "Already handled."))

      (and (= action :run)
           (let [approval (tool-approvals/get-request store approval-id)]
             (not (if (get-in callback-query [:message :rich_message])
                    (full-rich-card approval)
                    (complete-legacy? approval)))))
      (ack! "Проверьте полные аргументы в Web UI.")

      (= action :deny)
      (let [{:keys [already?]} (ensure-denied! store approval-id actor*)]
        (settle! :denied)
        (ack! (if already? "Already denied." "Denied."))
        (when-not already?
          (when-not (get-in callback-query [:message :rich_message]) (notify! "Tool denied."))
          (next!)))

      :else
      (let [outcome
            (try
              (ensure-approved-for-run! store approval-id actor*)
              (approval-wait/resume! system approval-id
                                     {:cancellation-token stopped? :telegram-config config
                                      :on-claimed! #(do (settle! :running) (ack! "Running."))})
              (catch Exception e
                (let [type (:type (ex-data e))
                      state (waits/get-wait store approval-id)]
                  (cond
                    (= :claim-conflict type) (ack! "Already handled.")
                    (contains? #{:permission-denied :tool-blocked :approval-expired :approval-invalid
                                 :tool-not-found :chat-cancelled} type)
                    (do (waits/close! store approval-id type)
                        (settle! :failed)
                        (ack! (.getMessage e))
                        (next!))
                    (contains? #{:failed :unknown} (:phase state))
                    (do (settle! :failed)
                        (when-not @stopped?
                          (notify! (str "Tool status: " (name (:phase state))))
                          (next!)))
                    :else (throw e)))
                nil))]
        (when outcome
          (let [{:keys [tool-name result execution]} outcome
                success? (= :succeeded (:phase execution))]
            (settle! (if success? :completed :failed))
            (when-not @stopped?
              (cond
                (and success? (= :cronjob tool-name) (= :telegram (:completion result)))
                (notify! (:content result))

                (or (not success?) (and (some? (:exit result)) (not= 0 (:exit result))))
                (notify! (status-text tool-name execution result)))
              (next!))))))
    :processed))
