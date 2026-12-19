(ns agent.api.operator-test
  (:require [agent.api.handlers.inspect :as inspect]
            [agent.api.handlers.settings :as settings]
            [agent.config :as config]
            [agent.persistence.sqlite :as sqlite]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- invoke [handler system key body]
  (let [response (handler system {:headers {"x-iris-ui" "1" "x-iris-admin" key} :body-params body})]
    (assoc (json/parse-string (:body response) true) :code (:status response))))

(deftest settings-roundtrip
  (let [dir (.getCanonicalFile (io/file "target" (str "settings-" (random-uuid))))
        file (io/file dir "config.edn")
        key (or (System/getenv "IRIS_ADMIN_KEY") "test-admin")
        call (partial invoke settings/handle {} key)]
    (.mkdirs dir)
    (binding [config/*env* {"IRIS_CONFIG_DIR" (str dir)} config/*cwd* (constantly (str dir))]
      (spit (io/file dir "admin.key") "test-admin")
      (spit file "{:api {:key \"private-value\"} :chat {:agents {:max-turns 5}}}")
      (is (= 403 (:code (invoke settings/handle {} "bad" {:action "list"}))))
      (let [index (call {:action "list"})
            id (some #(when (str/ends-with? (:id %) ".edn") (:id %)) (:files index))
            old (call {:action "read" :id id})
            save (assoc old :action "save" :text (str/replace (:text old) "turns 5" "turns 6"))]
        (is (= 200 (:code index)))
        (let [form (call (assoc old :action "form"))]
          (is (some #(= "[:chat :agents :max-turns]" (:path %)) (:fields form)))
          (is (some #(= "[:llm :active-provider]" (:path %)) (:fields form)))
          (is (not (str/includes? (str form) "private-value"))))
        (is (not (str/includes? (str index old) "private-value")))
        (is (= 400 (:code (call (update save :text str/replace "turns 6" "turns 0")))))
        (is (= 400 (:code (call (assoc save :text "{}")))))
        (is (= 200 (:code (call save))))
        (is (= 6 (get-in (config/load-config) [:chat :agents :max-turns])))
        (is (= "private-value" (get-in (config/load-config) [:api :key])))
        (is (= 400 (:code (call save))))
        (is (= 400 (:code (call {:action "read" :id "../admin.key"})))))
      (let [d (call {:action "read" :id "Local/SOUL.md"})
            saved (call (assoc d :action "save" :text "new"))
            prior (call (assoc saved :action "read" :version (first (:versions saved))))]
        (is (= "new" (:text saved)))
        (is (= "" (:draft prior)))))))

(deftest remembered-settings-access
  (let [dir (.getCanonicalFile (io/file "target" (str "settings-" (random-uuid))))
        key (or (System/getenv "IRIS_ADMIN_KEY") "test-admin")
        login #(invoke settings/handle {} % {:action "remember"})
        use-token (fn [token action headers]
                    (:status (settings/handle {} {:headers (merge {"x-iris-ui" "1" "x-iris-session" token} headers)
                                                  :body-params {:action action}})))]
    (.mkdirs dir)
    (binding [config/*env* {"IRIS_CONFIG_DIR" (str dir)} config/*cwd* (constantly (str dir))]
      (spit (io/file dir "admin.key") "test-admin")
      (is (= 403 (:code (login "bad"))))
      (let [a (:token (login key)) b (:token (login key))]
        (is (and (seq a) (seq b) (not= a b) (not= a key)))
        (is (= 403 (use-token "bad" "list" {})))
        (is (= 403 (use-token a "list" {"sec-fetch-site" "cross-site"})))
        (is (= 403 (use-token a "list" {"x-iris-ui" nil})))
        (is (= 400 (use-token a "remember" {})))
        (is (= 200 (use-token a "list" {})))
        (is (= 200 (use-token a "lock" {})))
        (is (= 403 (use-token a "list" {})))
        (is (= 200 (use-token b "list" {})))
        (when-not (System/getenv "IRIS_ADMIN_KEY")
          (spit (io/file dir "admin.key") "rotated")
          (is (= 403 (use-token b "list" {}))))))))

(deftest board-ui
  (let [store (sqlite/create-store {:path (str "target/" (random-uuid) ".db")})
        root (:id (sqlite/create-session! store "Parent"))
        call (partial invoke inspect/handle {:store store} nil)]
    (try
      (let [body {:session root :activity true :action "spawn_agent" :input {:agent "reader" :task "check"}}
            res (call body)]
        (is (= 200 (:code res)))
        (is (= 2 (count (:members res))))
        (is (= 1 (count (sqlite/list-sessions store {:kind :chat :sidebar? true}))))
        (is (= 400 (:code (call (assoc body :session (-> res :members last :sid))))))
        (is (= 400 (:code (call (assoc body :action "inbox")))))
        (is (= "task" (-> (call {:session root :kind "task"}) :posts first :kind)))
        (is (= "cancelled" (-> (call {:session root :action "cancel-team"}) :tasks first :state))))
      (finally (sqlite/close-store! store)))))
