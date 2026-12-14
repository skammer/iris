(ns iris2-accept
  "Synthetic dialogue and private worker acceptance. No adapter, scheduler or outbound delivery."
  (:require [agent.chat :as chat]
            [agent.config :as config]
            [agent.cron.runner :as runner]
            [agent.cron.service :as cron]
            [agent.cron.store :as jobs]
            [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.common :as db]
            [agent.runtime.compaction :as compaction]
            [agent.system :as system]
            [agent.telegram.sessions :as sessions]
            [agent.tools.core :as tools]
            [agent.tools.service :as service]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(let [[dir mode] *command-line-args*
      _ (assert (re-matches #".*/backups/iris2-accept\.[^/]+" dir))
      cfg (-> (config/load-config)
              (assoc-in [:storage :sqlite :path] (str dir "/agent.db"))
              (assoc-in [:tools :workspace] {:root (str dir "/workspace") :owner 42 :route "bot:19:42"})
              (assoc-in [:tools :mcp :enabled] false)
              (assoc-in [:channel-adapters :telegram :enabled] false)
              (assoc-in [:cron :run-timeout-seconds] 180))
      start #(with-redefs [config/load-config (constantly cfg) service/start-mcp! (constantly nil)]
               (system/create-system))
      channel {:id 42 :type "private" :bot-id "19"}
      s (start)
      store (:store s)]
  (try
    (case mode
      "seed"
      (let [sid (:session-id (sessions/ensure-session! store channel))]
        (sqlite/append-message! store sid "user" "Любимый театр — Тестовая сцена. Код заказа ЛОТОС-73.")
        (sqlite/append-message! store sid "user" "Исправление: код заказа в театр теперь МАЯК-91.")
        (dotimes [n 12] (sqlite/append-message! store sid "assistant" (str "Ответ " n (apply str (repeat 150 "а")))))
        (assert (:compacted? (compaction/compact-session! store sid {:max-context-tokens 500
                                                                     :reserve-output-tokens 40
                                                                     :keep-recent-tokens 100})))
        (let [mid (:session-id (sessions/reset-session! store channel))]
          (dotimes [n 16] (sqlite/append-message! store mid "user" (str "Обычная реплика " n))))
        (sessions/reset-session! store channel)
        (let [other (:session-id (sessions/ensure-session! store (assoc channel :id 43)))]
          (sqlite/append-message! store other "user" "театр код НЕВЕРНО-23"))
        (db/with-connection store
          #(db/execute! % ["INSERT INTO conversation_reports(run_id,route,content,delivered_at)
                             VALUES ('synthetic','bot:19:42','Дайджест: премьера ОРБИТА-52','2026-01-02T03:04:05Z')"]))
        (println "seeded"))
      "recall"
      (let [sid (:session-id (sessions/ensure-session! store channel))
            start (System/nanoTime)
            result (chat/run! s {:session-id sid :request-id (str (random-uuid))
                                 :submission-scope :telegram
                                 :allowed-tools #{:message_search :message_get}
                                 :context {:telegram-chat-id 42 :telegram-quote "Дайджест: премьера"}
                                 :max-steps 7 :skip-memory? true
                                 :messages [{:role "user" :content "Вспомни мой последний исправленный код заказа в театр и название премьеры из старого дайджеста. Ответь только кодом заказа и названием премьеры."}]})
            answer (str (:content result))]
        (println "recall" :elapsed-ms (quot (- (System/nanoTime) start) 1000000)
                 :tools (db/with-connection store #(db/select-value % ["SELECT count(*) FROM messages WHERE session_id=? AND role='tool'" sid]))
                 (select-keys (:usage result) [:tokens :prompt-tokens :completion-tokens :cost-usd])
                 (mapv #(str/includes? answer %) ["МАЯК-91" "ОРБИТА-52" "НЕВЕРНО-23" "ЛОТОС-73"]))
        (assert (and (str/includes? answer "МАЯК-91") (str/includes? answer "ОРБИТА-52")
                     (not (re-find #"НЕВЕРНО-23|ЛОТОС-73" answer)))))
      "repair"
      (let [job (tools/execute-tool
                 (:tool-registry s) :cronjob
                 {:action "create" :name (str "accept-" (random-uuid))
                  :prompt (str "Fix the single broken dependency in this one-task Vetka graph. No extra tasks, no privileges. "
                               "Use workspace checkpoint with content describing the diagnosis. "
                               "Then return_result with just the corrected TOML assignment line for depends_on, no formatting.\n"
                               (slurp (io/file dir "graph.log")) (slurp (io/file dir "broken.toml")))
                  :done-when "Valid dependency line returned" :step-limit 5
                  :schedule {:kind "at" :at "in 30s"} :tool-profile "iris-research"
                  :notification {:policy "never"}}
                 {:permissions (set (get-in cfg [:tools :permissions :chat]))
                  :request-id "acceptance" :telegram-chat-id 42 :permission-profile :chat})
            run (cron/run-now! (:cron-service s) (:id job))]
        (runner/execute-safely! s run)
        (let [r (jobs/get-run store (:id run))
              line (str/trim (or (:output r) ""))]
          (println "repair" (:status r) (:notification-status r)
                   :checkpoint (boolean (get-in r [:snapshot :checkpoint])) :tokens (get-in r [:usage :tokens]))
          (assert (= :succeeded (:status r)))
          (assert (= :not-configured (:notification-status r)))
          (assert (seq (get-in r [:snapshot :checkpoint])))
          (assert (re-matches #"depends_on[ ]*=[ ]*\[\s*\]" line))
          (spit (io/file dir "fixed.toml")
                (str/replace (slurp (io/file dir "broken.toml")) #"(?m)^depends_on = .*$" line)))))
    (finally (system/close-system! s) (shutdown-agents))))
