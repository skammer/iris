(ns agent.workspace-test
  (:require [agent.workspace.archive :as archive]
            [agent.workspace.local :as local]
            [agent.workspace.sql :as sql]
            [clojure.java.io :as io]
            [clojure.java.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.sql DriverManager)))

(def ^:dynamic *root* nil)

(defn- workspace [f]
  (binding [*root* (.toFile (Files/createTempDirectory "iris space" (make-array FileAttribute 0)))]
    (try
      (let [memory (io/file *root* "memory")
            db (io/file *root* "data/workspace.db")]
        (io/make-parents db)
        (.mkdirs memory)
        (doseq [args [["init" "-q"] ["-c" "user.name=Iris" "-c" "user.email=iris@localhost"
                                      "commit" "--allow-empty" "-qm" "init"]]]
          (is (zero? (:exit (apply shell/sh "git" "-C" (str memory) args)))))
        (with-open [c (DriverManager/getConnection (str "jdbc:sqlite:" db))
                    s (.createStatement c)]
          (.executeUpdate s (slurp "ops/iris2/workspace.sql")))
        (f))
      (finally (doseq [file (reverse (file-seq *root*))] (io/delete-file file true))))))

(use-fixtures :each workspace)

(defn- call [action & kv] (local/request *root* (assoc (apply hash-map kv) :action action)))
(defn- execute [s & params] (call "sql_execute" :sql s :params params))
(defn- query [s] (:rows (call "sql_query" :sql s)))

(deftest memory-history
  (let [path "projects/театр.md"
        rev (call "write" :path path :content "классика")]
    (is (= rev (call "write" :path path :content "классика")))
    (spit (io/file *root* "memory" path) "ручная правка")
    (is (str/includes? (call "diff" :path path) "ручная правка"))
    (call "write" :path path :content "новое")
    (is (str/includes? (call "history" :path path) "Preserve manual"))
    (call "restore" :path path :revision rev)
    (is (= "классика" (call "read" :path path)))
    (is (= [[path "классика"]] (call "search" :query "КЛАСС")))
    (call "archive" :path path)
    (is (empty? (call "list")))
    (is (= [(str "archive/" path)] (call "list" :include-drafts true)))
    (Files/createSymbolicLink (.toPath (io/file *root* "memory/link"))
                              (.toPath (io/file *root* "data")) (make-array FileAttribute 0))
    (doseq [p ["../x.md" "link/test.md" ".git/x.md" "bad.txt" "/tmp/x.md"]]
      (is (thrown? Exception (call "write" :path p :content "x"))))))

(deftest data-and-archive
  (execute "create table if not exists t(k text primary key)")
  (dotimes [_ 2] (execute "insert into t values(?) on conflict do nothing" "театр"))
  (is (thrown? Exception (execute "with recursive c(n) as (values(1) union all select n+1 from c where n<102) insert into t select n from c returning k")))
  (doseq [s ["attach ':memory:' as x" "drop table t" "delete from t" "pragma journal_mode=off"
             "with c as (select 1) delete from t" "select 1; select 2" "select load_extension('foo')"
             "with \"a'b\" as (select 1) delete from t where k='x'"]]
    (is (thrown? Exception (execute s))))
  (is (= [[";delete"]] (:rows (call "sql_query" :sql "select ?" :params [";delete"]))))
  (is (thrown? Exception (query "update t set k='x'")))
  (is (thrown? Exception (query "with c as (select 1) update t set k='x'")))
  (is (= [["театр"]] (query "select * from t")))
  (let [target (io/file *root* "copy.db")]
    (dotimes [_ 2] (archive/online! (io/file *root* "data/workspace.db") target))
    (with-open [conn (sql/connection target true)
                s (.createStatement conn)
                rs (.executeQuery s "select * from t")]
      (is (.next rs))
      (is (= "театр" (.getString rs 1))))))

(deftest external-workflow
  (let [args ["https://example.org/1" "Москва" "Театр" "Сцена" "2027-01-03T19:00:00+03:00"
              nil nil nil "https://example.org/1" 0]
        s "insert into culture_intake values(?,?,?,?,?,?,?,?,?,?)"]
    (dotimes [_ 2] (apply execute s args))
    (is (= [["2027-01-03 16:00:00Z"]] (query "select start_iso from culture_intake")))
    (doseq [end ["2026-01-01T10:00:00+03:00" "2028-01-01T19:00:00" "1800000000"]]
      (is (thrown? Exception (apply execute s (assoc args 5 end))))))
  (execute "update culture_events set cancelled=1")
  (doseq [i (range 14)]
    (execute "INSERT INTO culture_events (url,city,title,starts,checked_at,signature,source,cancelled)
              VALUES(?,?,?,unixepoch()+?,unixepoch(),'new','venue',?)"
             (str i) (if (< i 13) "Москва" "Ереван") (str (max 1 i)) (+ 3600 i) (if (#{2 3} i) 1 0)))
  (execute "INSERT INTO culture_sent VALUES ('2','old',1),('4','new',1)")
  (let [s (second (str/split (slurp "ops/iris2/AFISHA.md") #"```(?:sql)?"))
        rows (query s)]
    (is (= 9 (count rows)))
    (is (= "2" (nth (first rows) 5)))
    (is (= #{"0" "2" "5" "6" "7" "8" "9" "10" "13"} (set (map #(nth % 5) rows))))))
