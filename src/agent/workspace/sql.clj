(ns agent.workspace.sql
  (:require [agent.persistence.sqlite.common :as db]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.nio.file Files)
           (java.sql DriverManager ResultSet)
           (org.sqlite ProgressHandler SQLiteConnection SQLiteLimits)))

(def max-bytes 131072)

(defn connection ^SQLiteConnection [file readonly?]
  (when (or (not (.isFile file)) (Files/isSymbolicLink (.toPath file))
            (Files/isSymbolicLink (.toPath (.getParentFile file))))
    (throw (ex-info "Invalid workspace database" {})))
  (DriverManager/getConnection (str "jdbc:sqlite:" (.toASCIIString (.toURI file))
                                    "?busy_timeout=3000&mode=" (if readonly? "ro" "rw"))))

(defn- restrict! [^SQLiteConnection conn write?]
  (.setLimit conn SQLiteLimits/SQLITE_LIMIT_ATTACHED 0)
  (.setLimit conn SQLiteLimits/SQLITE_LIMIT_LENGTH max-bytes)
  (.setLimit conn SQLiteLimits/SQLITE_LIMIT_SQL_LENGTH 32768)
  (with-open [stmt (.createStatement conn)]
    (.execute stmt "PRAGMA trusted_schema=OFF")
    (.execute stmt "PRAGMA foreign_keys=ON")
    (if write?
      (.execute stmt "PRAGMA max_page_count=131072")
      (.execute stmt "PRAGMA query_only=ON")))
  (let [deadline (+ (System/nanoTime) 4000000000)]
    (ProgressHandler/setHandler conn 1000
      (proxy [ProgressHandler] []
        (progress [] (if (> (System/nanoTime) deadline) 1 0))))))

(defn- validate! [sql write?]
  ;; One statement. Leave quoted data alone, require parameters for complex literals.
  (when-not (and (string? sql) (<= (count sql) 32768) (not (str/includes? sql "\u0000")))
    (throw (ex-info "Invalid SQL" {})))
  (let [code (-> sql (str/replace #"'[^']*'" "?") str/trim (str/replace #";$" ""))]
    (when (or (not (or (re-find #"(?i)^(select|with|values)\b" code)
                       (and write? (re-find #"(?i)^(insert|update|create\s+(table|(?:unique\s+)?index))\b" code))))
              (re-find #"(?i);|--|/\*|\b(delete|drop|attach|detach|pragma|vacuum|trigger|virtual|alter|load_extension|readfile|writefile|fts3_tokenizer)\b" code))
      (throw (ex-info "Expected a single SELECT, INSERT, UPDATE, CREATE TABLE or CREATE INDEX" {})))))

(defn- result [^ResultSet rs]
  (let [metadata (.getMetaData rs)
        idx (range 1 (inc (.getColumnCount metadata)))]
    {:columns (mapv #(.getColumnLabel metadata %) idx)
     :rows (loop [rows [] size 0]
             (if (.next rs)
               (let [row (mapv #(.getObject rs (int %)) idx)
                     total (+ size (alength (.getBytes (json/generate-string row) "UTF-8")))]
                 (when (or (>= (count rows) 100) (> total max-bytes))
                   (throw (ex-info "Use LIMIT and narrower columns" {})))
                 (recur (conj rows row) total))
               rows))}))

(defn request [root {:keys [action sql params]}]
  (let [write? (= action "sql_execute")]
    (validate! sql write?)
    (with-open [conn (connection (io/file root "data/workspace.db") (not write?))]
      (restrict! conn write?)
      (.setAutoCommit conn false)
      (try
        (with-open [stmt (.prepareStatement conn sql)]
          (when-not (= (count params) (.getParameterCount (.getParameterMetaData stmt)))
            (throw (ex-info "Wrong SQL parameter count" {})))
          (db/bind-params! stmt params)
          (let [res (if (.execute stmt)
                      (with-open [rs (.getResultSet stmt)] (result rs))
                      {:columns [] :rows []})
                changed (db/select-value conn ["SELECT total_changes()"])]
            (.commit conn)
            (assoc res :changed changed)))
        (catch Exception e (.rollback conn) (throw e))
        (finally (ProgressHandler/clearHandler conn))))))
