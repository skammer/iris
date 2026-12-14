(ns agent.workspace.archive
  (:require [agent.persistence.sqlite.common :as db]
            [agent.workspace.sql :as sql]
            [clojure.java.io :as io])
  (:import (java.io RandomAccessFile)
           (java.nio.file Files StandardCopyOption)
           (java.time LocalDate)))

(defn online! [source target]
  (io/make-parents target)
  (let [temp (.toFile (Files/createTempFile (.toPath (.getParentFile target)) ".copy" ".db"
                                            (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try
      (with-open [src (sql/connection source true)]
        (when-not (zero? (.backup (.getDatabase src) "main" (.getAbsolutePath temp) nil))
          (throw (ex-info "SQLite backup failed" {}))))
      (with-open [copy (sql/connection temp false)]
        (when-not (and (= "delete" (db/select-value copy ["PRAGMA journal_mode=delete"]))
                       (= "ok" (db/select-value copy ["PRAGMA integrity_check"])))
          (throw (ex-info "Invalid SQLite snapshot" {}))))
      (Files/move (.toPath temp) (.toPath target)
                  (into-array [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
      (finally (Files/deleteIfExists (.toPath temp))))))

(defn -main [root dest]
  (.mkdirs (io/file dest))
  (with-open [file (RandomAccessFile. (io/file dest ".lock") "rw")
              _lock (.lock (.getChannel file))]
    (let [slot (dec (.getValue (.getDayOfWeek (LocalDate/now))))]
      (doseq [[name path] [["workspace" "data/workspace.db"] ["vetka" "vetka.db"]]]
        (online! (io/file root path) (io/file dest (str name "-" slot ".db")))))))
