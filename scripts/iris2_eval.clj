(ns iris2-eval
  "Read-only Iris 2 deployment report. Two inclusive/exclusive ISO instant arguments."
  (:require [agent.persistence.sqlite.common :as db]
            [clojure.java.io :as io])
  (:import (java.sql DriverManager)
           (java.time Instant)))

(defn report! [path queries start end]
  (let [file (io/file (System/getProperty "user.home") ".config/iris/data" path)]
    (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" (.toURI file) "?mode=ro"))]
      (db/execute! c ["PRAGMA query_only=ON"])
      (.setAutoCommit c false)
      (doseq [[label sql] queries]
        (prn label (db/select-many c [sql start end] identity)))
      (.rollback c))))

(def ledger
  [[:runs "SELECT job_id,status,notification_status,count(*) n,
                  count(json_extract(usage_json,'$.tokens')) metered,
                  sum(json_extract(usage_json,'$.tokens')) tokens,
                  max(json_extract(usage_json,'$.tokens')) peak,
                  round(avg((julianday(finished_at)-julianday(started_at))*86400),1) mean_seconds
           FROM cron_runs WHERE unixepoch(created_at)>=? AND unixepoch(created_at)<?
           GROUP BY 1,2,3 ORDER BY 1,2,3"]
   [:outbox "SELECT kind,state,count(*) n FROM telegram_outbox
             WHERE unixepoch(created_at)>=? AND unixepoch(created_at)<? GROUP BY 1,2"]
   [:authority "SELECT a.tool_name,a.status,w.phase,count(*) n FROM tool_approvals a
                LEFT JOIN approval_waits w ON a.id=w.approval_id
                WHERE unixepoch(a.created_at)>=? AND unixepoch(a.created_at)<? GROUP BY 1,2,3"]
   [:reports "SELECT count(*) delivered,count(distinct run_id) runs FROM conversation_reports
              WHERE unixepoch(delivered_at)>=? AND unixepoch(delivered_at)<?"]])

(def pilot
  [[:sources "SELECT city,count(*) checked,sum(error IS NOT NULL AND error!='') errors
              FROM culture_sources WHERE checked_at>=? AND checked_at<? GROUP BY city"]
   [:events "SELECT city,count(*) checked,sum(cancelled) cancelled FROM culture_events
             WHERE checked_at>=? AND checked_at<? GROUP BY city"]
   [:sent "SELECT count(*) versions,count(distinct url) urls FROM culture_sent WHERE sent_at>=? AND sent_at<?"]
   [:feedback "SELECT count(*) urls FROM culture_feedback WHERE recorded_at>=? AND recorded_at<?"]])

(let [[start end :as bounds] (mapv #(-> % Instant/parse .getEpochSecond) *command-line-args*)]
  (when-not (and (= 2 (count bounds)) (< start end))
    (throw (ex-info "Expected start and exclusive end" {})))
  (prn :epoch-seconds bounds)
  (report! "agent.db" ledger start end)
  (report! "workspace/data/workspace.db" pilot start end))
