(ns iris2-verify)
(require '[agent.config :as config] :reload
         '[cheshire.core :as json]
         '[clojure.string :as str])
(let [key (get-in (config/load-config) [:api :key])
      get! (fn [path]
             (let [conn (.openConnection (java.net.URL. (str "http://127.0.0.1:8689" path)))]
               (.setConnectTimeout conn 3000)
               (.setReadTimeout conn 15000)
               (when key (.setRequestProperty conn "X-API-Key" key))
               (with-open [in (.getInputStream conn)] (slurp in))))
      health (json/parse-string (get! "/health") true)
      page (get! "/ui/memory")
      registry (get! "/v1/tools")]
  (println "health" (:ok health) (:provider health) (get-in health [:storage :details :schema-version]))
  (println "adapters" (select-keys (:channel-adapters health) [:healthy :count]))
  (assert (get-in health [:channel-adapters :healthy]))
  (println "UI" (count page) "workspace" (str/includes? registry "\"workspace\""))
  (assert (and (:ok health) (str/includes? page "NOW.md") (str/includes? page "Фоновая работа")
               (str/includes? registry "\"workspace\"")
               (not (str/includes? registry "\"memory_propose_create\"")))))
(shutdown-agents)
