(ns agent.persistence.sqlite.common
  (:require
   [agent.util :as util]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   (com.zaxxer.hikari HikariConfig HikariDataSource)
   (java.sql Connection PreparedStatement ResultSet)
   (java.util UUID)
   (org.sqlite SQLiteException)))

(def default-busy-timeout-ms 5000)
(def default-retry-attempts 8)
(def default-retry-delay-ms 75)

(defn ensure-parent-dir! [path]
  (let [file (io/file path)
        parent (.getParentFile file)]
    (when parent
      (.mkdirs parent))))

(defn jdbc-url [path]
  (str "jdbc:sqlite:" path))

(defn normalize-name [value]
  (cond
    (nil? value) nil
    (keyword? value) (name value)
    :else (str value)))

(defn now-str []
  (util/now-str))

(defn valid-enum! [value allowed {:keys [message] :as opts}]
  (when-not (contains? allowed value)
    (throw (ex-info message (dissoc opts :message))))
  value)

(defn uuid-str []
  (str (UUID/randomUUID)))

(defn json-string [value]
  (when (some? value)
    (json/generate-string value)))

(defn parse-json-string [value]
  (when value
    (json/parse-string value true)))

(defn fts5-query
  ([value] (fts5-query value {}))
  ([value {:keys [all? prefix-min]}]
   (let [tokens (distinct (re-seq #"[\p{L}\p{N}_]+" (str/lower-case (or value ""))))]
     (when (seq tokens)
       (str/join (if all? " AND " " OR ")
                 (for [token tokens]
                   (str "\"" token "\"" (when (and prefix-min (>= (count token) prefix-min)) "*"))))))))

(defn message-fts-query
  "Compile alternatives for message_search. Only | is syntax, never raw MATCH input."
  [value]
  (let [groups (->> (str/split (or value "") #"\|")
                    (keep #(fts5-query % {:all? true :prefix-min 4}))
                    distinct)]
    (when (seq groups)
      (str/join " OR " (map #(str "(" % ")") groups)))))

(defn execute-ddl! [^Connection conn sql]
  (with-open [stmt (.createStatement conn)]
    (.execute stmt sql)))

(defn table-exists? [^Connection conn table-name]
  (with-open [stmt (.prepareStatement conn
                                      "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?")]
    (.setString stmt 1 table-name)
    (with-open [rs (.executeQuery stmt)]
      (and (.next rs)
           (pos? (.getInt rs 1))))))

(defn column-exists? [^Connection conn table-name column-name]
  (with-open [stmt (.prepareStatement conn (str "PRAGMA table_info(" table-name ")"))
              rs (.executeQuery stmt)]
    (loop []
      (if (.next rs)
        (if (= column-name (.getString rs "name"))
          true
          (recur))
        false))))

(defn set-user-version! [^Connection conn version]
  (execute-ddl! conn (str "PRAGMA user_version = " (int version))))

(def default-limit 100)
(def max-limit 1000)

(defn bounded-limit
  ([limit] (bounded-limit limit default-limit max-limit))
  ([limit default maximum]
   (let [limit* (if (and (integer? limit) (pos? limit))
                  limit
                  default)]
     (long (min maximum (max 1 limit*))))))

(defn create-datasource
  [{:keys [path maximum-pool-size minimum-idle connection-timeout-ms pool-name]
    :or {maximum-pool-size 2
         minimum-idle 0
         connection-timeout-ms 30000}}]
  (ensure-parent-dir! path)
  (let [config (doto (HikariConfig.)
                 (.setJdbcUrl (jdbc-url path))
                 (.setPoolName (or pool-name (str "iris-sqlite-" (Math/abs (hash path)))))
                 (.setMaximumPoolSize (int maximum-pool-size))
                 (.setMinimumIdle (int minimum-idle))
                 (.setConnectionTimeout (long connection-timeout-ms))
                 (.setAutoCommit true)
                 (.setInitializationFailTimeout -1))]
    ;; A private in-memory database exists on exactly one physical connection.
    (when (= ":memory:" path)
      (doto config
        (.setMaximumPoolSize 1)
        (.setMinimumIdle 1)
        (.setMaxLifetime 0)))
    (HikariDataSource. config)))

(declare close-connection! with-connection)

(defn configure-connection! [store ^Connection conn]
  (execute-ddl! conn (str "PRAGMA busy_timeout=" (or (:busy-timeout-ms store)
                                                     default-busy-timeout-ms)
                          ";"))
  (execute-ddl! conn "PRAGMA foreign_keys=ON;")
  conn)

(defn- transient-sqlite-error? [^Throwable ex]
  (let [message (or (.getMessage ex) "")]
    (and (instance? SQLiteException ex)
         (boolean (re-find #"\[SQLITE_(BUSY|LOCKED|IOERR|CANTOPEN)" message)))))

(defn- retry-delay-ms [attempt]
  (min 750 (* default-retry-delay-ms (inc attempt))))

(defn- with-sqlite-retry [store f]
  (let [attempts (long (or (:retry-attempts store) default-retry-attempts))]
    (loop [attempt 0]
      (let [result (try
                     [:ok (f)]
                     (catch Exception ex
                       (if (and (< attempt attempts)
                                (transient-sqlite-error? ex))
                         [:retry ex]
                         (throw ex))))]
        (case (first result)
          :ok (second result)
          :retry (do
                   (Thread/sleep (retry-delay-ms attempt))
                   (recur (inc attempt))))))))

(defn- open-configured-connection! [store ^HikariDataSource datasource]
  ;; No retry here: with-connection / with-transaction wrap the whole
  ;; unit-of-work (acquire + execute) in with-sqlite-retry, so connection
  ;; acquisition and statement execution share a single retry layer.
  (let [conn (.getConnection datasource)]
    (try
      (configure-connection! store conn)
      conn
      (catch Exception ex
        (.close conn)
        (throw ex)))))

(defn apply-journal-mode! [store]
  (with-connection
    store
    (fn [conn]
      (execute-ddl! conn (str "PRAGMA journal_mode="
                              (or (:journal-mode store) "WAL")
                              ";")))))

(defn- close-connection! [store ^HikariDataSource datasource ^Connection conn]
  (try
    (when (:evict-on-close? store)
      (.evictConnection datasource conn))
    (finally
      (.close conn))))

(defn with-connection [store f]
  (let [datasource ^HikariDataSource (:datasource store)]
    (with-sqlite-retry
      store
      (fn []
        (let [conn (open-configured-connection! store datasource)]
          (try
            (f conn)
            (finally
              (close-connection! store datasource conn))))))))

(defn with-transaction [store f]
  (locking (:tx-lock store)
    (let [datasource ^HikariDataSource (:datasource store)]
      ;; Retry the whole transaction (fresh connection per attempt) on a
      ;; transient SQLITE_BUSY/LOCKED — whether it surfaces at acquisition,
      ;; statement execution, or commit. Each attempt is rolled back before
      ;; the error propagates, so the unit-of-work replays cleanly.
      (with-sqlite-retry
        store
        (fn []
          (let [conn (open-configured-connection! store datasource)]
            (try
              (.setAutoCommit conn false)
              (try
                (let [result (f conn)]
                  (.commit conn)
                  result)
                (catch Exception e
                  (.rollback conn)
                  (throw e))
                (finally
                  (.setAutoCommit conn true)))
              (finally
                (close-connection! store datasource conn)))))))))

(defn bind-params! [^PreparedStatement stmt params]
  (doseq [[idx value] (map-indexed vector params)]
    (.setObject stmt (inc idx) value))
  stmt)

(defn- column-keys [^ResultSet rs]
  (let [metadata (.getMetaData rs)]
    (mapv #(keyword (.getColumnLabel metadata %)) (range 1 (inc (.getColumnCount metadata))))))

(defn- read-row [^ResultSet rs columns]
  (reduce-kv (fn [row i column] (assoc row column (.getObject rs (int (inc i)))))
             {} columns))

(defn execute! [^Connection conn [sql & params]]
  (with-open [stmt (.prepareStatement conn sql)]
    (bind-params! stmt params)
    (.executeUpdate stmt)))

(defn select-one
  [^Connection conn [sql & params] row-fn]
  (with-open [stmt (.prepareStatement conn sql)]
    (bind-params! stmt params)
    (with-open [rs (.executeQuery stmt)]
      (when (.next rs)
        (row-fn (read-row rs (column-keys rs)))))))

(defn select-many
  [^Connection conn [sql & params] row-fn]
  (with-open [stmt (.prepareStatement conn sql)]
    (bind-params! stmt params)
    (with-open [rs (.executeQuery stmt)]
      (let [columns (column-keys rs)]
        (loop [acc []]
          (if (.next rs)
            (recur (conj acc (row-fn (read-row rs columns))))
            acc))))))

(defn select-value [^Connection conn [sql & params]]
  (with-open [stmt (.prepareStatement conn sql)]
    (bind-params! stmt params)
    (with-open [rs (.executeQuery stmt)]
      (when (.next rs)
        (.getObject rs 1)))))

(defn count-rows [store sqlvec]
  (with-connection
    store
    (fn [conn]
      (some-> (select-one conn sqlvec identity) :n int))))

(defn close-store! [store]
  (when-let [datasource (:datasource store)]
    (.close ^HikariDataSource datasource)))
