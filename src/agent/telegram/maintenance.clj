(ns agent.telegram.maintenance
  (:require [agent.persistence.sqlite.common :as db]
            [cheshire.core :as json]
            [clojure.java.io :as io])
  (:import (java.nio.file Files LinkOption Path)
           (java.time Instant)))

(def ^:private no-follow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private day (* 24 60 60))

(defn- prune-events! [store ^Instant now]
  (let [cutoff (.minusSeconds now (* 30 day))
        topics-cutoff (.minusSeconds now (* 180 day))]
    (db/with-transaction
     store
     (fn [conn]
       (doseq [query [["DELETE FROM channel_inbox WHERE (source = 'telegram' OR source LIKE 'telegram:%')
                        AND status IN ('processed', 'failed') AND updated_at < ?" (str cutoff)]
                      ["DELETE FROM telegram_reactions WHERE happened_at < ?" (.getEpochSecond cutoff)]
                      ["DELETE FROM telegram_message_topics AS t WHERE seen_at < ?
                        AND NOT EXISTS (SELECT 1 FROM telegram_reactions r
                           WHERE (r.bot_id, r.chat_id, r.message_id) = (t.bot_id, t.chat_id, t.message_id))"
                       (.getEpochSecond topics-cutoff)]]]
         (db/execute! conn query))))))

(defn- referenced? [store path chat-id message-id]
  (let [quoted (json/generate-string path)
        escaped (subs quoted 1 (dec (count quoted)))]
    (db/with-connection
     store
     (fn [conn]
       (or (db/select-value conn
                            ["SELECT 1 FROM messages
                              WHERE instr(content, ?) > 0 OR instr(content, ?) > 0 LIMIT 1"
                             path escaped])
           (db/select-value conn
                            ["SELECT 1 FROM session_entries WHERE instr(payload_json, ?) > 0 LIMIT 1"
                             escaped])
           (db/select-value conn
                            ["SELECT 1 FROM channel_inbox WHERE status = 'received'
                              AND (source = 'telegram' OR source LIKE 'telegram:%')
                              AND json_extract(raw_json, '$.message.chat.id') = ?
                              AND json_extract(raw_json, '$.message.message_id') = ? LIMIT 1"
                             chat-id message-id]))))))

(defn- old-media-file? [^Path path ^Instant cutoff]
  (and (Files/isRegularFile path no-follow)
       (.isBefore (.toInstant (Files/getLastModifiedTime path no-follow)) cutoff)))

(defn- prune-media! [store media-dir ^Instant cutoff]
  (when media-dir
    (let [root (-> (io/file media-dir) .toPath .toAbsolutePath .normalize)]
      (when (Files/isDirectory root no-follow)
        (with-open [paths (Files/walk root 2 (make-array java.nio.file.FileVisitOption 0))]
          (doseq [^Path path (iterator-seq (.iterator paths))
                  :let [relative (.relativize root path)]
                  :when (= 2 (.getNameCount relative))
                  :let [chat-id (parse-long (str (.getName relative 0)))
                        message-id (some-> (re-matches #"([0-9]+)-[0-9]+-.+" (str (.getFileName relative)))
                                           second parse-long)]
                  :when (and chat-id message-id (old-media-file? path cutoff)
                             (not (referenced? store (str path) chat-id message-id)))]
            (Files/deleteIfExists path)))))))

(defn sweep! [store media-dir ^Instant now]
  (prune-events! store now)
  (prune-media! store media-dir (.minusSeconds now (* 30 day))))
