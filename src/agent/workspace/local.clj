(ns agent.workspace.local
  (:require [agent.workspace.notes :as notes]
            [agent.workspace.sql :as sql]
            [cheshire.core :as json]))

(defn request [root req]
  (if (#{"sql_query" "sql_execute"} (:action req))
    (sql/request root req)
    (notes/request root req)))

(defn -main [root]
  (try
    (println (json/generate-string (request root (json/parse-string (slurp *in*) true))))
    (finally (shutdown-agents))))
