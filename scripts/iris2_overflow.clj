(ns iris2-overflow
  "Local-only packing check. Never print real message text or invoke a provider."
  (:require [agent.config :as config]
            [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.conversation :as conversation]
            [agent.runtime.context-pack :as pack]
            [clojure.string :as str]))

(let [cfg (config/load-config)
      route (get-in cfg [:tools :workspace :route])
      store {:busy-timeout-ms 4000 :datasource (db/create-datasource (get-in cfg [:storage :sqlite]))}]
  (try
    (let [sid (db/with-connection store #(db/select-value % ["SELECT session_id FROM conversation_sessions
                                                            WHERE route=? ORDER BY rowid DESC LIMIT 1" route]))
          _ (assert sid)
          rows (conversation/dialogue store sid {:limit 100})
          history (mapv #(select-keys % [:role :content]) (reverse rows))
          messages (into [{:role "user" :content "Commitment: KEEP-GOAL-177"
                           :metadata {:context/advisory? true :prompt-section {:source :private-activity}}}]
                         (concat history
                                 [{:role "user" :content "Resume the outstanding task"}
                                  {:role "assistant" :content [{:type :tool-call :id "call-72" :name "workspace"
                                                                :arguments {:action "list"}}]}
                                  {:role "tool" :content [{:type :tool-result :tool-call-id "call-72"
                                                           :content "KEEP-EVIDENCE-233"}]}
                                  {:role "assistant" :content [{:type :tool-call :id "call-73" :name "workspace"
                                                                :arguments {:action "meter"}}]}]))
          result (pack/pack-context {:messages messages :compaction-reason :provider-overflow
                                     :config {:max-context-tokens 4096 :reserve-output-tokens 256
                                              :destructive-threshold 0.65}})
          kept (pr-str (:messages result))]
      (println "rows" (count rows) (select-keys result [:tokens-before :tokens-after :over-budget?]))
      (assert (> (:tokens-before result) 4096))
      (assert (<= (:tokens-after result) 4096))
      (assert (every? #(str/includes? kept %) ["KEEP-GOAL-177" "call-72" "KEEP-EVIDENCE-233" "call-73"])))
    (finally (db/close-store! store) (shutdown-agents))))
