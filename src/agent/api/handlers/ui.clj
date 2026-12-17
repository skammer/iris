(ns agent.api.handlers.ui
  (:require
   [agent.api.errors :as errors]
   [agent.api.helpers :as h]
   [agent.api.responses :as responses]
   [agent.api.streaming :as streaming]
   [agent.board.store :as board]
   [agent.broker.core :as broker]
   [agent.chat :as chat]
   [agent.defaults :as defaults]
   [agent.persistence.sqlite :as sqlite]
   [agent.runtime.trace :as runtime-trace]
   [agent.runtime.user-answer :as user-answer]
   [agent.sessions.service :as session-service]
   [agent.ui :as ui]
   [agent.ui.images :as images]
   [cheshire.core :as json]
   [clojure.core.async :as async]
   [clojure.string :as str]
   [agent.ui.render]
   [agent.api.handlers.ui.approvals :as approvals]
   [agent.api.handlers.ui.cron :as cron]
   [agent.api.handlers.ui.memory :as memory]
   [agent.api.handlers.ui.params :as params])
  (:import
   (java.nio.file Files)
   (java.util Base64)))

(def cron cron/cron)
(def cron-status cron/cron-status)
(def cron-job-detail cron/cron-job-detail)
(def cron-run-detail cron/cron-run-detail)
(def cron-create cron/cron-create)
(def cron-preview cron/cron-preview)
(def cron-action cron/cron-action)
(def memory-workspace memory/memory-workspace)
(def memory-vault-detail memory/memory-vault-detail)
(def memory-update-detail memory/memory-update-detail)
(def memory-search memory/memory-search)
(def memory-tool-run memory/memory-tool-run)
(def memory-vault-reindex memory/memory-vault-reindex)
(def memory-vault-status memory/memory-vault-status)
(def memory-vault-magi memory/memory-vault-magi)
(def memory-vault-magi-update memory/memory-vault-magi-update)
(def memory-proposal-decision memory/memory-proposal-decision)
(def list-tool-approvals approvals/list-tool-approvals)
(def tool-approvals-status approvals/tool-approvals-status)
(def tool-approval-detail approvals/tool-approval-detail)
(def tool-approval-decision approvals/tool-approval-decision)
(def tool-approval-run approvals/tool-approval-run)

(def ^:private max-chat-image-bytes (* 10 1024 1024))

(defn- owns-chat-stream? [system client-id session-id]
  (pos? (get @(get-in system [:ui-state :chat-posts]) [client-id session-id] 0)))

(defn- own-chat-stream! [system ctx client-id session-id]
  (when-not (str/blank? client-id)
    (let [key [client-id session-id]]
      (swap! (get-in system [:ui-state :chat-posts]) update key (fnil inc 0))
      (streaming/register-cleanup!
       ctx
       #(swap! (get-in system [:ui-state :chat-posts])
               (fn [owners]
                 (if (> (get owners key 0) 1)
                   (update owners key dec)
                   (dissoc owners key))))))))

(defn- close-ui-session-stream! [system client-id]
  (when-let [ctx (and (not (str/blank? client-id))
                      (get @(get-in system [:ui-state :session-streams]) client-id))]
    (swap! (get-in system [:ui-state :session-streams]) dissoc client-id)
    (streaming/close! ctx)))

(defn- history-session [system client-id]
  (some-> (get @(get-in system [:ui-state :session-streams]) client-id) :history-session deref))

(defn- set-history-session! [system client-id session-id]
  (when-let [state (:history-session (get @(get-in system [:ui-state :session-streams]) client-id))]
    (reset! state session-id)))

(defn- register-ui-session-stream! [system client-id ctx]
  (when-not (str/blank? client-id)
    (let [ctx (assoc ctx :history-session
                     (or (:history-session (get @(get-in system [:ui-state :session-streams]) client-id)) (atom nil)))]
      (close-ui-session-stream! system client-id)
      (swap! (get-in system [:ui-state :session-streams]) assoc client-id ctx)
      (streaming/register-cleanup!
       ctx
       #(swap! (get-in system [:ui-state :session-streams])
               (fn [streams]
                 (if (identical? ctx (get streams client-id))
                   (dissoc streams client-id)
                   streams)))))))

(defn- uploaded-files [value]
  (cond
    (nil? value) []
    (vector? value) value
    (sequential? value) (vec value)
    :else [value]))

(defn- image-upload->block [{:keys [filename content-type tempfile size] :as upload}]
  (when (and (map? upload)
             (not (str/blank? (or filename "")))
             tempfile)
    (let [media-type (or content-type "application/octet-stream")
          size* (long (or size (.length tempfile)))]
      (when-not (str/starts-with? (str/lower-case media-type) "image/")
        (throw (errors/api-error 400 "bad_request" "Only image uploads are supported.")))
      (when (> size* max-chat-image-bytes)
        (throw (errors/api-error 400 "bad_request" "Image upload exceeds 10MB.")))
      {:type :image
       :source {:type :base64
                :media-type media-type
                :value (.encodeToString (Base64/getEncoder)
                                        (Files/readAllBytes (.toPath tempfile)))}
       :filename filename
       :alt filename})))

(defn- chat-content [prompt image]
  (let [prompt* (str/trim (or prompt ""))
        image-blocks (keep image-upload->block (uploaded-files image))
        blocks (cond-> []
                 (not (str/blank? prompt*)) (conj {:type :text :text prompt*})
                 (seq image-blocks) (into image-blocks))]
    (when (empty? blocks)
      (throw (errors/api-error 400 "bad_request" "Expected prompt or image.")))
    (if (seq image-blocks)
      blocks
      prompt*)))

(defn shell [system request]
  (responses/html-response 200
                           (let [query (-> request :parameters :query)]
                             (ui/shell-fragment system
                                                {:tab (some-> (:tab query) keyword)
                                                 :session-id (:session_id query)}))))

(defn route [system request]
  (let [query (-> request :parameters :query)]
    (when-not (= "chat" (some-> (:tab query) str/lower-case))
      (close-ui-session-stream! system (:client_id query)))
    (responses/html-response 200
                             (ui/route-fragment system
                                                {:tab (some-> (:tab query) keyword)
                                                 :session-id (:session_id query)}))))

(defn dashboard [system _request]
  (responses/html-response 200 (ui/dashboard-fragment system)))

(defn operator-board [system _request]
  (responses/html-response 200 (ui/operator-board-fragment system)))

(defn magi [system request]
  (let [limit (params/request-ui-limit request 25 200)]
    (responses/html-response 200 (ui/magi-fragment system {:limit limit}))))

(defn magi-detail [system _request event-id]
  (responses/html-response
   200
   (ui/magi-detail-fragment
    (when-let [id (parse-long event-id)]
      (sqlite/get-event (:store system) id)))))

(defn sessions [system request]
  (responses/html-response 200
                           (ui/sessions-fragment system
                                                 (-> request :parameters :query :session_id)
                                                 {:offset (-> request :parameters :query :offset)})))

(defn session-projects [system request]
  (responses/html-response 200 (ui/session-projects-fragment system (-> request :parameters :query :prefix))))

(defn create-session [system request]
  (let [{:keys [project_id]} (h/read-form-body request)
        session (session-service/create-session! system nil {:project-id project_id})]
	    (streaming/once-response
	     request
         {:metrics (:sse-metrics system)}
	     (fn [ctx]
       (streaming/send-datastar-patch!
        ctx
        (str (ui/sessions-fragment system (:id session))
             (ui/session-detail-fragment system (:id session))
             (ui/dashboard-fragment system)
             (ui/router-state-fragment (ui/session-route-path system (:id session)))))))))

(defn session-project [system request]
  (let [{:keys [session_id project_id]} (h/read-form-body request)]
    (h/ensure-session-exists! system session_id)
    (session-service/set-project! system session_id project_id)
    (streaming/once-response
     request
     {:metrics (:sse-metrics system)}
     (fn [ctx]
       (streaming/send-datastar-patch!
        ctx
        (str (ui/sessions-fragment system session_id)
             (ui/session-detail-fragment system session_id)))))))

(defn session-detail [system request]
  (let [{:keys [session_id offset sidebar client_id]} (-> request :parameters :query)]
    (when (and (not (str/blank? client_id))
               (= session_id (history-session system client_id)))
      (set-history-session! system client_id nil))
    (responses/html-response 200
                             (str (when-not (= "keep" sidebar)
                                    (ui/sessions-fragment system session_id {:offset offset}))
                                  (ui/session-detail-fragment system session_id)
                                  (ui/router-state-fragment
                                   (ui/session-route-path system session_id))))))

(defn session-messages [system request]
  (let [query (-> request :parameters :query)
        session-id (:session_id query)]
    (h/ensure-session-exists! system session-id)
    (let [html (ui/session-messages-fragment system session-id (select-keys query [:before :after]))]
      (set-history-session! system (:client_id query) (when (or (:before query) (:after query)) session-id))
      (responses/html-response 200 html))))

(defn chat-image [system request]
  (let [{:keys [session_id message_id block v]} (-> request :parameters :query)
        message (session-service/active-message system session_id message_id)
        {:keys [mime data version]} (images/embedded-image (get (:content-blocks message) block))
        image (when (and version (= version v))
                (try (.decode (Base64/getDecoder) ^String data)
                     (catch IllegalArgumentException _ nil)))]
    (if image
      (responses/bytes-response 200 mime image
                                {"Cache-Control" "private, max-age=3600, immutable"
                                 "Vary" "Authorization, X-API-Key"
                                 "X-Content-Type-Options" "nosniff"
                                 "Content-Security-Policy" "default-src 'none'; sandbox"})
      (responses/not-found-response))))

(defn chat-tool-detail [system request]
  (let [{:keys [session_id message_id tool_call_id]} (-> request :parameters :query)]
    (h/ensure-session-exists! system session_id)
    (responses/html-response
     200
     (agent.ui.render/tool-detail-fragment
      (session-service/active-tool-detail-messages system session_id message_id tool_call_id)
      message_id
      tool_call_id))))

(defn- transcript-changed-event? [event session-id]
  (and (= "session" (:entity-type event)) (= session-id (:entity-id event))
       (contains? #{"agent-start" "message-end" "message.updated" "session.entry.appended"
                    "turn-queued" "user-answer-wait-settled"}
                  (:event-type event))))

(defn- branch-changed-event? [event session-id]
  (and (= "session" (:entity-type event)) (= session-id (:entity-id event))
       (= "session.branch.changed" (:event-type event))))

(defn- status-changed-event? [event session-id]
  (and (= "session" (:entity-type event)) (= session-id (:entity-id event))
       (contains? #{"session-state-changed" "agent-end"} (:event-type event))))

(defn- terminal-session-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= "agent-end" (:event-type event))))

(defn- message-stream-update-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= "message-update" (:event-type event))
       (or (string? (get-in event [:payload :delta]))
           (string? (get-in event [:payload :thinking-delta])))))

(defn- stream-ending-message-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= "message-end" (:event-type event))
       (let [payload (:payload event)]
         (or (:final? payload)
             (:tool-turn? payload)))))

(defn- title-updated-event? [event session-id]
  (and (= "session" (:entity-type event))
       (= session-id (:entity-id event))
       (= "session.title.updated" (:event-type event))))

(defn- session-changed-since? [store session-id snapshot-id]
  (let [current-id (sqlite/latest-event-id store)]
    (or (< current-id snapshot-id)
        (and (< snapshot-id current-id)
             (seq (sqlite/list-events store {:entity-type :session :entity-id session-id
                                             :after-id snapshot-id :limit 1}))))))

(defn- send-ui-event! [ctx event payload]
  ;; JSON preserves whitespace and embedded newlines across SSE framing.
  (streaming/send-sse-text! ctx (str "event: datastar-iris-" event "\n"
                                     "data: payload " (json/generate-string payload) "\n\n")))

(defn- live-update! [ctx system session-id cursor]
  ;; Observers can join mid-turn. Send a fresh prefix on the first update,
  ;; on turn changes and after a gap, then only the new suffix.
  (if-not cursor
    (streaming/send-datastar-patch! ctx (ui/session-streaming-fragment system session-id))
    (let [state (chat/streaming-state system session-id)
          previous @cursor
          fields [:content :thinking]
          reset? (or (nil? previous)
                     (some #(not (str/starts-with? (str (% state)) (str (% previous)))) fields))
          suffix (fn [key] (subs (str (key state)) (if reset? 0 (count (key previous)))))]
      (vreset! cursor state)
      (send-ui-event! ctx "delta" {:reset (boolean reset?) :content (suffix :content)
                                   :thinking (suffix :thinking)}))))

(defn session-live-response
  [system request]
  (let [query (-> request :parameters :query)
        session-id (:session_id query)
        client-id (:client_id query)
        snapshot-id (:snapshot_id query)
        broker-instance (or (:event-bus system) (:broker system))]
    (h/ensure-session-exists! system session-id)
	    (streaming/managed-response
	     request
	     {:name :ui-session-live
          :metrics (:sse-metrics system)
	      :on-error (fn [_ _] nil)}
     (fn [ctx]
       (register-ui-session-stream! system client-id ctx)
       (let [subscription (streaming/subscribe! ctx
                                                broker-instance
                                                (broker/session-events-subject session-id)
                                                {:buffer-size defaults/event-stream-buffer-size
                                                 :buffer-strategy :sliding
                                                 :slow-client :drop-new})
             ch (:channel subscription)
             heartbeat-ms 5000
             cursor (when (= "delta" (:stream_format query)) (volatile! nil))
             seen-drops (atom 0)
             refresh! (fn [transcript?]
                        (when cursor (vreset! cursor nil))
                        (streaming/send-datastar-patch!
                         ctx (str (ui/session-title-fragments system session-id)
                                  (when (and transcript?
                                             (not= session-id (history-session system client-id))
                                             (not (owns-chat-stream? system client-id session-id)))
                                    (ui/session-messages-fragment system session-id))
                                  (ui/session-status-fragment system session-id))))
             resync! (fn [dropped]
                       (when (> dropped @seen-drops)
                         (reset! seen-drops dropped)
                         (refresh! true)))]
         ;; Subscribe before checking the SSR cursor. Older events are covered by
         ;; the snapshot check and later events are already queued in ch.
         (when (or (= "true" (:resync query)) (some? snapshot-id))
           (refresh! (or (= "true" (:resync query))
                         (session-changed-since? (:store system) session-id snapshot-id))))
         ;; Coalesce token bursts into at most 20 paints/s. A fixed deadline
         ;; prevents continuous input from postponing delivery indefinitely.
         (loop [pending nil]
           (when (streaming/open? ctx)
             (let [deadline (or pending (async/timeout heartbeat-ms))
                   [value source] (async/alts!! [deadline ch] :priority true)]
               (cond
                 (= source deadline)
                 (when (if (and pending (not= session-id (history-session system client-id)) (not (owns-chat-stream? system client-id session-id)))
                         (live-update! ctx system session-id cursor)
                         (streaming/send-sse-text! ctx ":\n\n"))
                   (recur nil))

                 value
                 (let [event (:payload (streaming/check-message! value resync!))]
                   (when (and cursor (or (transcript-changed-event? event session-id)
                                         (branch-changed-event? event session-id)))
                     (vreset! cursor nil))
                   (cond
                     (branch-changed-event? event session-id)
                     (do
                       (set-history-session! system client-id nil)
                       (when (streaming/send-datastar-patch!
                              ctx (ui/session-messages-fragment system session-id))
                         (recur nil)))

                     (message-stream-update-event? event session-id)
                     (recur (if (or (= session-id (history-session system client-id))
                                    (owns-chat-stream? system client-id session-id))
                              pending (or pending (async/timeout 50))))

                     ;; A background title can arrive while the POST stream is closing.
                     (or (title-updated-event? event session-id)
                         (and (not (owns-chat-stream? system client-id session-id))
                              (or (and (not= session-id (history-session system client-id))
                                       (transcript-changed-event? event session-id))
                                  (status-changed-event? event session-id))))
                     (when (streaming/send-datastar-patch!
                            ctx
                            (cond
                              (title-updated-event? event session-id) (ui/session-title-fragments system session-id)
                              (transcript-changed-event? event session-id) (ui/session-messages-fragment system session-id)
                              (status-changed-event? event session-id) (ui/session-status-fragment system session-id)
                              :else ""))
                       (recur nil))

                     :else (recur pending))))))))))))

(defn chat-action [system request]
  (let [body (h/read-form-body request)
        {:keys [session_id client_id prompt image wait_id wait_choice wait_answer]} body
        incremental? (and (= "delta" (:stream_format body)) (not wait_id))
        content (when-not wait_id
                  (try
                  (chat-content prompt image)
                  (catch Exception e
                    ;; Forensics for empty-prompt 400s: record what the form
                    ;; actually delivered (keys + sizes, never content).
                    (when-let [event-sink (:event-sink system)]
                      (event-sink {:event-type :ui.chat.bad-request
                                   :entity-type :session
                                   :entity-id (str session_id)
                                   :payload {:form-keys (mapv name (keys body))
                                             :prompt-chars (count (str prompt))
                                             :content-type (get-in request [:headers "content-type"])}}))
                    (throw e))))]
    (h/ensure-session-exists! system session_id)
	    (streaming/managed-response
	     request
	     {:name :ui-chat
          :metrics (:sse-metrics system)
              :on-error (fn [ctx error]
                  (streaming/send-datastar-patch!
                   ctx
                   (if (= session_id (history-session system client_id))
                     (ui/session-status-fragment system session_id)
                     (ui/session-messages-fragment system session_id
                                                   (when wait_id {:user-answer-error (.getMessage ^Throwable error)})))))}
     (fn [ctx]
       (own-chat-stream! system ctx client_id session_id)
       (set-history-session! system client_id nil)
       (let [broker-instance (or (:event-bus system) (:broker system))
             final-fallback-ms 1000
             subscription (streaming/subscribe! ctx
                                                broker-instance
                                                (broker/session-events-subject session_id)
                                                {:buffer-size defaults/event-stream-buffer-size
                                                 :buffer-strategy :sliding
                                                 :slow-client :drop-new})
             ch (:channel subscription)
             streaming-state (atom {})
             first-delta? (volatile! true)
             lost-deltas? (atom false)
             push! (fn
                     ([]
                      (when-not (= session_id (history-session system client_id))
                        (streaming/send-datastar-patch! ctx (ui/session-messages-fragment system session_id))))
                     ([streaming]
                      (when-not (= session_id (history-session system client_id))
                        (streaming/send-datastar-patch! ctx (ui/session-streaming-fragment system session_id {:streaming streaming})))))
             final-pushed? (atom false)
             push-final! (fn []
                           (when-not @final-pushed?
                             (reset! final-pushed? true)
                             (push!)))
             result-ch (streaming/run-task!
                        ctx
                        #(let [turn (if wait_id
                                      (user-answer/answer-options system session_id user-answer/web-scope wait_id
                                                                  {:answer wait_answer :choice (some-> wait_choice parse-long)})
                                      {:messages [{:role "user" :content content}]
                                       :session-id session_id :submission-scope :web})]
                           (chat/run! system
                                      (cond-> (assoc turn :stream? true)
                                        incremental? (assoc :on-admitted!
                                                            (fn [] (send-ui-event! ctx "accepted" {})))))))]
         (streaming/send-datastar-patch! ctx (ui/session-status-fragment system session_id))
         (loop [done? false
                result-ch* result-ch
                terminal? false
                fallback-ch nil]
           (when-not (and done? terminal?)
             (let [ports (cond-> [ch]
                           result-ch* (conj result-ch*)
                           fallback-ch (conj fallback-ch))
                   [value port] (async/alts!! ports)]
               (cond
                 (= port result-ch*)
                 (if-let [error (:error value)]
                   (throw error)
                   (if terminal?
                     (push-final!)
                     (recur true nil terminal? (async/timeout final-fallback-ms))))

                 (= port fallback-ch)
                 (push-final!)

                 (= port ch)
                 (if-let [event (:payload (streaming/check-message! value (fn [_] (reset! lost-deltas? true))))]
                   (let [terminal?* (or terminal?
                                        (terminal-session-event? event session_id))]
                     (cond
                       (message-stream-update-event? event session_id)
                       (let [{:keys [delta thinking-delta]} (:payload event)]
                         (reset! final-pushed? false)
                         (cond
                           (= session_id (history-session system client_id))
                           (reset! lost-deltas? true)

                           @lost-deltas?
                           (streaming/send-datastar-patch! ctx (ui/session-streaming-fragment system session_id))

                           incremental?
                           (do
                             (send-ui-event! ctx "delta" {:reset @first-delta?
                                                          :content delta :thinking thinking-delta})
                             (vreset! first-delta? false))

                           :else
                           (push! (swap! streaming-state
                                       (fn [state]
                                         (cond-> state
                                           (string? delta) (update :content (fnil str "") delta)
                                           (string? thinking-delta) (update :thinking (fnil str "") thinking-delta)))))))

                       (stream-ending-message-event? event session_id)
                       (do
                         (reset! streaming-state {})
                         (vreset! first-delta? true)
                         (if (get-in event [:payload :final?])
                           (push-final!)
                           (when (= "assistant" (get-in event [:payload :role])) (push!))))

                       (title-updated-event? event session_id)
                       (streaming/send-datastar-patch!
                        ctx
                        (ui/session-title-fragments system session_id))

                       ;; The sender already has its own prompt. Reconcile the
                       ;; full page once at completion, or on structural changes.
                       (and incremental? (= "agent-start" (:event-type event))) nil

                       (transcript-changed-event? event session_id)
                       (push!)

                       (status-changed-event? event session_id)
                       (streaming/send-datastar-patch! ctx (ui/session-status-fragment system session_id)))
                     (if (and done? terminal?*)
                       (push-final!)
                       (recur done? result-ch* terminal?* fallback-ch)))
                   (when done?
                     (push-final!))))))))))))

(defn cancel-question [system request]
  (let [{:keys [session_id wait_id]} (h/read-form-body request)]
    (h/ensure-session-exists! system session_id)
    (user-answer/cancel! system session_id user-answer/web-scope wait_id)
    (responses/html-response 200 (ui/session-messages-fragment system session_id))))

(defn chat-stop [system request]
  (let [{:keys [session_id client_id]} (h/read-form-body request)]
    (h/ensure-session-exists! system session_id)
    (set-history-session! system client_id nil)
    (board/cancel-team! (:store system) session_id)
    (chat/cancel-session! system session_id)
    (responses/html-response 200
                             (str (ui/session-messages-fragment system session_id)
                                  "<div id=\"chat-status\" class=\"meta chat-status\">stopping...</div>"))))

(defn system-reload [system request]
  (let [body (h/read-form-body request)
        mode (keyword (or (:mode body) "soft"))
        control (:system-control system)]
    ((:reload! control) system {:mode mode :source "ui"})
    (responses/html-response 200 (ui/dashboard-fragment ((:current-system control) system)))))

(defn events [system _request]
  (responses/html-response 200 (ui/events-fragment system)))

(defn logs [system request]
  (let [limit (params/request-ui-limit request 20 200)]
    (responses/html-response 200 (ui/logs-fragment system {:limit limit}))))

(defn log-detail [system _request source entry-id]
  (let [source* (keyword source)
        record (case source*
                 :event (when-let [id (parse-long entry-id)]
                          (sqlite/get-event (:store system) id))
                 :trace (->> (runtime-trace/load-events
                              (:trace system)
                              {:limit (or (get-in system [:trace :rolling-max-entries]) 1000)})
                             (some #(when (= entry-id (:id %)) %)))
                 nil)]
    (responses/html-response 200 (ui/log-detail-fragment source* record))))

(defn events-live-response
  [system request]
  (let [broker-instance (or (:event-bus system) (:broker system))]
	    (streaming/managed-response
	     request
	     {:name :ui-events-live
          :metrics (:sse-metrics system)
	      :on-error (fn [_ _] nil)}
     (fn [ctx]
       (let [subscription (streaming/subscribe! ctx
                                                broker-instance
                                                (broker/all-events-subject)
                                                {:buffer-size defaults/event-stream-buffer-size
                                                 :buffer-strategy :sliding
                                                 :slow-client :drop-new})
             ch (:channel subscription)]
         (streaming/send-datastar-patch! ctx (ui/events-fragment system))
         (loop []
           (when (streaming/take! ctx ch)
             (streaming/send-datastar-patch! ctx (ui/events-fragment system))
            (recur))))))))

(defn board-live [system request]
  (let [sid (get-in request [:parameters :query :session_id])]
    (h/ensure-session-exists! system sid)
    (streaming/managed-response
     request {:name :board-live :metrics (:sse-metrics system)}
     (fn [ctx]
       (let [sub (streaming/subscribe! ctx (or (:event-bus system) (:broker system))
                                       (broker/session-events-subject sid)
                                       {:buffer-size 8 :buffer-strategy :sliding :slow-client :drop-new})
             ch (:channel sub)]
         (streaming/send-sse-text! ctx "data: ready\n\n")
         (loop []
           (when (streaming/open? ctx)
             (let [[v port] (async/alts!! [ch (async/timeout 15000)])]
               (when (or v (not= port ch))
                 (streaming/send-sse-text! ctx "data: refresh\n\n")
                 (Thread/sleep 600)
                 (recur))))))))))
