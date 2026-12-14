(ns vault-alert
  (:require [agent.config :as config]
            [cheshire.core :as json]
            [clj-http.client :as http])
  (:import (java.time Instant)))

(let [host (first *command-line-args*)
      cfg (config/load-config)
      {:keys [port key]} (:api cfg)
      owner (get-in cfg [:tools :workspace :owner])
      job {:name (str "Vault sync · " host)
           :schedule {:kind "at" :at (str (.plusSeconds (Instant/now) 30))}
           :timezone "Europe/Moscow"
           :tool_profile "iris-research"
           :notification {:policy "always" :target {:kind "channel" :adapter "telegram" :recipient (str owner)}}
           :prompt (str "@steps 2\nБез инструментов и без попыток исправления верни через return_result только фразу «"
                        host " три раза подряд не смог подтвердить синхронизацию заметок с GitFlic. Нужна проверка.»")}]
  (assert (and (pos-int? owner) (#{"agent" "miniagent"} host)))
  (let [endpoint (if (= "preview" (second *command-line-args*)) "preview" "jobs")]
    (http/post (str "http://127.0.0.1:" port "/v1/cron/" endpoint)
               {:headers (if key {"X-API-Key" key} {})
                :content-type :json :body (json/generate-string job)
                :socket-timeout 8000 :connection-timeout 3000})))
(shutdown-agents)
