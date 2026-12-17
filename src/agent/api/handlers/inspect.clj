(ns agent.api.handlers.inspect
  (:require [agent.api.helpers :as h]
            [agent.api.responses :as responses]
            [agent.board.store :as board :refer [rows one]]
            [agent.board.tools :as tools]
            [agent.chat.service :as service]
            [agent.persistence.sqlite.common :as db]))

(defn- snapshot [c {:keys [session history before sender kind thread since activity focus]} limits]
  (let [teams (rows c "SELECT m.root,s.title,max(p.id) latest FROM board_members m
                       JOIN sessions s ON s.id=m.root LEFT JOIN board_posts p ON p.root=m.root
                       WHERE m.sid=m.root GROUP BY m.root ORDER BY latest DESC")
        sid (or session (:root (first teams)))
        root (or (:root (board/member c sid)) sid)]
    (cond-> {:teams teams :root root :limits limits}
      root
      (assoc
       :members (mapv (fn [m]
                        (merge m (one c "SELECT m.deadline,m.cursor,j.task,j.until_ms,
                           (SELECT max(step) FROM chat_invocation_contracts WHERE request_id=j.request) step
                           FROM board_members m LEFT JOIN board_jobs j ON j.sid=m.sid WHERE m.sid=?" (:sid m))))
                      (board/roster c root))
       :tasks (rows c "SELECT t.*,(SELECT group_concat(needs) FROM board_needs WHERE task=t.id) needs
                       FROM board_tasks t WHERE root=? ORDER BY id DESC" root)
       :edges (rows c "SELECT sender,recipient,count(*) n FROM board_posts WHERE root=? GROUP BY sender,recipient" root)
       :posts (rows c "SELECT * FROM board_posts WHERE root=? AND id<?
                        AND (? IS NULL OR sender=?) AND (? IS NULL OR kind=?)
                        AND (? IS NULL OR thread=?) AND (? IS NULL OR created>=?)
                        ORDER BY id DESC LIMIT 100" root (or before Long/MAX_VALUE)
                    sender sender kind kind thread thread since since))
      (and root (or history activity))
      (assoc :messages
             (mapv (fn [{:keys [metadata_json tool_calls] :as row}]
                     (assoc (dissoc row :metadata_json :tool_calls)
                            :tools (mapv #(or (:name %) (get-in % [:function :name])) (db/parse-json-string tool_calls))
                            :usage (:usage (db/parse-json-string metadata_json))))
                   (rows c "SELECT x.id,x.session_id,m.handle,x.role,substr(x.content,1,4000) content,
                            x.metadata_json,x.tool_calls,x.created_at,x.excluded_from_context
                            FROM messages x LEFT JOIN board_members m ON m.sid=x.session_id
                            WHERE x.session_id IN (SELECT ? UNION SELECT sid FROM board_members WHERE root=?)
                            ORDER BY x.id DESC LIMIT 100" root root)))
      (and root activity)
      (assoc :calls
             (mapv (fn [row] (-> row (dissoc :contract_json :outcome_json)
                                  (assoc :outcome (db/parse-json-string (:outcome_json row)))
                                  (assoc :contract (db/parse-json-string (:contract_json row)))))
                   (rows c "SELECT i.*,(SELECT payload FROM agent_events e WHERE e.entity_type='invocation'
                            AND e.entity_id=cast(i.id AS TEXT) AND e.event_type='model-outcome' LIMIT 1) outcome_json,r.session_id,r.phase status,m.handle,json_extract(r.result_json,'$.\"stop-reason\"') stop,
                            CASE WHEN r.error IS NOT NULL THEN 'Request failed' END error FROM chat_invocation_contracts i
                            JOIN chat_requests r ON r.request_id=i.request_id LEFT JOIN board_members m ON m.sid=r.session_id
                            WHERE r.session_id IN (SELECT ? UNION SELECT sid FROM board_members WHERE root=?)
                            AND (? IS NULL OR r.session_id=?) ORDER BY i.id DESC LIMIT 80" root root focus focus))))))

(defn- command! [{:keys [store config] :as system} {:keys [session action input]}]
  (board/check! (not= false (get-in config [:chat :board?])) "Agents disabled.")
  (board/check! (db/with-connection store
                  #(one % "SELECT id FROM sessions WHERE id=? AND kind='chat'
                           AND NOT EXISTS (SELECT 1 FROM board_members WHERE sid=? AND sid<>root)" session session))
                "Select a parent chat.")
  (binding [board/*limits* (board/limits config)]
    (if (= action "cancel-team")
      (board/cancel-team! store session)
      (let [op (keyword action)]
        (board/invoke! store nil op (tools/operator-input op input)
                       {:session-id session :request-id (str "ui/" (random-uuid)) :tool-step 1 :tool-call-id "ui"}))))
  (service/emit-session-state! system session :board))

(defn handle [{:keys [store config] :as system} request]
  (try
    (board/check! (and (= "1" (get-in request [:headers "x-iris-ui"]))
                       (not= "cross-site" (get-in request [:headers "sec-fetch-site"]))) "Invalid origin.")
    (let [body (h/read-json-body request)]
      (when (:action body) (command! system body))
      (responses/json-response 200 (db/with-connection store #(snapshot % body (board/limits config)))
                               {"Cache-Control" "no-store"}))
    (catch clojure.lang.ExceptionInfo e
      (if (= :validation-failed (:type (ex-data e)))
        (responses/json-response 400 {:error (.getMessage e)})
        (throw e)))))
