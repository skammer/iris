(ns agent.persistence.sqlite.telegram-inbox
  (:require [agent.persistence.sqlite.common :as db]
            [clojure.string :as str])
  (:import (java.time Duration Instant)))

(defn enqueue!
  "Commit the whole Telegram response and its checkpoint together."
  [store source entries]
  (when (seq entries)
    (let [next-offset (inc (reduce max (map :update_id entries)))
          now (db/now-str)]
      (db/with-transaction
       store
       (fn [conn]
         (doseq [{:keys [update_id update partition album-id]} entries]
           (db/execute! conn
                        ["INSERT INTO channel_inbox
                          (source, update_id, status, raw_json, created_at, updated_at, partition_key, album_id)
                          VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                          ON CONFLICT (source, update_id) DO NOTHING"
                         source update_id (if partition "received" "processed")
                         (db/json-string update) now now partition album-id]))
         (db/execute! conn
                      ["INSERT INTO channel_offsets (source, next_offset, updated_at)
                        VALUES (?, ?, ?) ON CONFLICT (source) DO UPDATE SET
                        next_offset = excluded.next_offset, updated_at = excluded.updated_at"
                       source next-offset now])))
      next-offset)))

(defn heads
  [store source busy control? limit]
  (db/with-connection
   store
   (fn [conn]
     (db/select-many
      conn
      (into [(str "SELECT i.update_id, i.partition_key, i.album_id, i.batch_id, i.created_at
                   FROM channel_inbox i
                   WHERE i.source = ? AND i.status = 'received' AND i.partition_key IS NOT NULL"
                  (if control? " AND i.partition_key LIKE '!%'"
                      " AND i.partition_key NOT LIKE '!%'")
                  (when (seq busy)
                    (str " AND i.partition_key NOT IN (" (str/join "," (repeat (count busy) "?")) ")"))
                  " AND NOT EXISTS (SELECT 1 FROM channel_inbox j
                    WHERE j.source = i.source AND j.status = 'received'
                      AND j.partition_key = i.partition_key AND j.update_id < i.update_id)
                    ORDER BY i.update_id LIMIT ?")
             source]
            (concat busy [limit]))
      identity))))

(defn- age-ms [now row]
  (.toMillis (Duration/between (Instant/parse (:created_at row)) now)))

(defn batch!
  "Freeze album membership before execution so replay uses the same inputs."
  [store source {:keys [update_id partition_key album_id batch_id] :as head} now]
  (db/with-transaction
   store
   (fn [conn]
     (let [rows (if album_id
                  (db/select-many
                   conn
                   (if batch_id
                     ["SELECT update_id, raw_json, created_at FROM channel_inbox
                       WHERE source = ? AND partition_key = ? AND album_id = ?
                         AND status = 'received' AND batch_id = ? ORDER BY update_id"
                      source partition_key album_id batch_id]
                     ["SELECT update_id, raw_json, created_at FROM channel_inbox
                       WHERE source = ? AND partition_key = ? AND album_id = ?
                         AND status = 'received' AND batch_id IS NULL ORDER BY update_id"
                      source partition_key album_id])
                   identity)
                  (db/select-many conn
                                  ["SELECT update_id, raw_json FROM channel_inbox
                                    WHERE source = ? AND update_id = ? AND status = 'received'"
                                   source update_id]
                                  identity))]
       (when (and (seq rows)
                  (or (not album_id) batch_id (>= (count rows) 10) (>= (age-ms now head) 2000)
                      (>= (apply min (map #(age-ms now %) rows)) 500)))
         (when (and album_id (not batch_id))
           (db/execute! conn ["UPDATE channel_inbox SET batch_id = ?
                               WHERE source = ? AND partition_key = ? AND album_id = ?
                                 AND status = 'received' AND batch_id IS NULL"
                              update_id source partition_key album_id]))
         (mapv #(db/parse-json-string (:raw_json %)) rows))))))

(defn finish!
  [store source updates error-type]
  (db/with-transaction
   store
   (fn [conn]
     (let [now (db/now-str)]
       (doseq [{:keys [update_id]} updates]
         (db/execute! conn
                      ["UPDATE channel_inbox SET status = ?, last_error = ?, updated_at = ?,
                        attempts = attempts + ? WHERE source = ? AND update_id = ?"
                       (if error-type "failed" "processed") (some-> error-type name)
                       now (if error-type 1 0) source update_id]))))))

(defn clear-stale-offset!
  [store source before]
  (db/with-connection store
    #(db/execute! % ["DELETE FROM channel_offsets WHERE source = ? AND updated_at < ?" source before])))
