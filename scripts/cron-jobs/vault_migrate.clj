(ns vault-migrate
  "One-time operator transition from the reviewed daily and vault job pair."
  (:require [agent.config :as config]
            [agent.security :as security]
            [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn request [cfg method path body]
  (let [{:keys [port key]} (:api cfg)
        response (http/request
                  (cond-> {:method method :url (str "http://127.0.0.1:" port "/v1/cron/jobs/" path)
                           :headers (if key {"X-API-Key" key} {})
                           :as :json :throw-exceptions false :socket-timeout 8000 :connection-timeout 3000}
                    body (assoc :content-type :json :body (json/generate-string body))))]
    (when-not (= 200 (:status response))
      (throw (ex-info "Cron request rejected" {:path path :status (:status response)})))
    (get-in response [:body :data])))

(let [[host mode] *command-line-args*
      home (System/getProperty "user.home")
      cfg (config/load-config)
      dir (get-in cfg [:tools :workspace :root])
      vault (str home "/Documents/Obsidian Vault/" host)
      scripts (str home "/.local/share/iris-tools/cron/")
      daily (str scripts "daily.py")
      path (str scripts "vault-path")
      grants (edn/read-string (slurp (io/file dir "cron-grants.edn")))
      [old job] (mapv #(request cfg :get % nil) ["vault-autocommit" "obsidian-daily-note"])
      id (:id job)
      prompt (str/trim (slurp "daily.md"))
      sha (security/sha256-hex prompt)
      commands (filterv #(= ["/usr/bin/python3" daily] (take 2 %)) (get-in grants [id :commands]))
      grant {:revision 7 :prompt sha :commands commands
             :files {path (security/sha256-hex (str vault "\n"))
                     daily (security/sha256-hex (slurp daily))}}]
  (assert (and (#{"agent" "miniagent"} host) (.isDirectory (io/file vault "daily"))))
  (assert (and (contains? grants (:id old))
               (or (= [4 "active"] [(:revision old) (:status old)])
                   (= [5 "paused"] [(:revision old) (:status old)]))))
  (assert (or (and (= 6 (:revision job))
                   (= "02a8321e5fdf04491bdb70d8a2c10e9ba7f16e12206ac7697a612e92c429a827"
                      (security/sha256-hex (:prompt job))))
              (and (= 7 (:revision job)) (= prompt (:prompt job)))))
  (assert (= ["context" "save"] (mapv #(nth % 2) commands)))
  (assert (= (get-in grants [id :files daily]) (get-in grant [:files daily])))
  (spit "vault-path" (str vault "\n"))
  (spit "cron-grants.edn" (pr-str (assoc (dissoc grants (:id old)) id grant)))
  (when (= "apply" mode)
    (when (= 4 (:revision old))
      (request cfg :post (str (:id old) "/pause") {:revision 4}))
    (when (= 6 (:revision job))
      (request cfg :patch id {:revision 6 :prompt prompt}))
    (assert (= "paused" (:status (request cfg :get (:id old) nil))))
    (let [updated (request cfg :get id nil)]
      (assert (= [7 prompt "active"] ((juxt :revision :prompt :status) updated)))))
  (println host mode vault sha "validated"))
(shutdown-agents)
