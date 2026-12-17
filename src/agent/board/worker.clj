(ns agent.board.worker
  (:require [agent.board.store :as board]
            [agent.board.jobs :as jobs]
            [agent.chat.queue :as queue]
            [agent.chat.service :as service]
            [agent.logging :as logging]
            [agent.llm.service :as llm]
            [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.requests :as requests]
            [agent.telegram.access :as access]
            [agent.telegram.outbound :as outbound]
            [agent.telegram.sessions :as sessions]
            [clojure.string :as str])
  (:import (java.util.concurrent ScheduledExecutorService TimeUnit)))

(defn- options [{:keys [sid root request prompt]}]
  {:session-id sid :request-id request
   :messages [{:role "user" :content prompt}]
   :persist-user? (not= sid root)
   :user-message-metadata {:board-request request}
   :context {:board-run? true :board-root root :delegated? (not= sid root)}
   :chat-profile {:tool-routing? false :subagents? false}
   :allowed-tools #{:web_search :web_extract :tool_result_read}
   :skip-loop-command? true :require-idle? true :skip-title? true :skip-memory? true
   :on-resume-unstarted! (constantly nil) :max-steps (:max-steps board/*limits*)})

(defn- notify! [{:keys [store config]} {:keys [route sid request]} text]
  (when-let [{:keys [chat user-id] :as target} (db/parse-json-string route)]
    (let [token (get-in config [:channel-adapters :telegram :bot-token])]
      (when (and token (access/authorized-route? (get-in config [:channel-adapters :telegram]) target) (sessions/current? store target sid)
                 (not (str/blank? text)))
        (outbound/enqueue! store token {:session-id sid :chat-id (:id chat) :user-id user-id
                                        :thread-id (:thread-id chat) :forum? (:is_forum chat)}
                           request :reply {:text text :rich? false} nil)))))

(defn- process! [{:keys [store] :as system} {:keys [sid root request until_ms stopped state] :as job} now]
  (let [{:keys [phase result attempt-id]} (requests/get-request store request)]
    (cond
      (or (pos? stopped) (zero? until_ms) (= "cancelled" state))
      (do (queue/cancel-request! system sid request)
          (jobs/finish! store job {:stop-reason :cancelled}))

      (#{:completed :failed :cancelled :unknown} phase)
      (do (when (and (= sid root) (not= :agent-wait (:stop-reason result)))
            (notify! system job (if (= :completed (:stop-reason result)) (:content result)
                                    "Не удалось завершить работу агентов. Проверьте /agents.")))
          (jobs/finish! store job (or result {:stop-reason phase})))

      (or (>= now until_ms) (and (= :interrupted phase) attempt-id))
      (do (queue/cancel-request! system sid request)
          (when (= sid root) (notify! system job "Время ожидания истекло. Статус — /agents."))
          (jobs/finish! store job {:stop-reason :interrupted}))

      (or (nil? phase) (= :interrupted phase))
      (let [config (:config system)
            overrides (select-keys (get-in config [:chat :agents]) [:provider :model])
            llm-cfg (:llm config)]
        (queue/submit-turn!
         system (cond-> (options job)
                  (and (not= root sid) (seq overrides))
                  (merge (let [{:keys [provider model]} (llm/resolve-provider-selection llm-cfg overrides)]
                           {:provider-key provider :model model
                            :provider-config (llm/create-llm-provider-with-override llm-cfg overrides)}))))))
    (when-not (#{:active :admitted} phase)
      (service/emit-session-state! system root :board))))

(defn- run-tick! [system]
  (let [now (System/currentTimeMillis)]
    (doseq [job (jobs/pending! (:store system) now)]
      (try (process! system job now)
           (catch Exception e
             (when-not (#{:session-busy :chat-draining :chat-overloaded} (:type (ex-data e)))
               (logging/log-error! :board/job-failed e (select-keys job [:request]))))))))

(defn tick! [system]
  (binding [board/*limits* (board/limits (:config system))]
    (run-tick! system)))

(defn start! [{:keys [chat-service system-ref] :as system}]
  (when-let [scheduler (:board-scheduler chat-service)]
    (.scheduleWithFixedDelay
     ^ScheduledExecutorService scheduler
     ^Runnable (fn []
                 (try
                   (let [current (if system-ref @system-ref system)]
                     (when (and (identical? chat-service (:chat-service current))
                                @(:accepting? chat-service) (requests/durable-store? (:store current))
                                (not= false (get-in current [:config :chat :board?])))
                       (tick! current)))
                   (catch Exception e (logging/log-error! :board/tick-failed e {}))))
     1 1 TimeUnit/SECONDS)))
