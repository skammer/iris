(ns agent.api.mcp-approval-test
  (:require
   [agent.api.handlers.tool-approvals :as approval-api]
   [agent.api.handlers.tools :as tools-api]
   [agent.api.handlers.ui.approvals :as approval-ui]
   [agent.persistence.sqlite :as sqlite]
   [agent.tools.approvals :as approvals]
   [agent.tools.core :as tools]
   [cheshire.core :as json]
   [clojure.test :refer [deftest is]])
  (:import [java.io File]))

(def ^:private tool-name :fixture__mutate)

(defn- fixture-tool [contract operation calls]
  (tools/create-tool
   {:description (assoc (tools/create-tool-description
                         tool-name "MCP approval fixture"
                         :source :mcp :operation operation
                         :required-permissions #{:mcp-call}
                         :input-schema [:map-of :any :any]
                         :sensitive (= operation :act))
                        :mcp-contract contract)
    :execute-fn (fn [input _]
                  (swap! calls conj input)
                  {:content []})}))

(defn- error-type [f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest manual-mcp-approval-requires-current-permission-contract-and-exact-arguments
  (let [db (File/createTempFile "iris-mcp-approval-" ".db")
        store (sqlite/create-store {:path (.getPath db)})
        calls (atom [])
        base {:store store
              :tool-registry (tools/create-registry {:approval-check (approvals/create-policy-hook {:store store})})}
        install (fn [system contract operation permissions]
                  (-> system
                      (assoc-in [:config :tools :permissions :api] permissions)
                      (update :tool-registry tools/register-tool (fixture-tool contract operation calls))))
        original (install base "original" :act #{:mcp-call})
        revoked (assoc-in original [:config :tools :permissions :api] #{})
        replacement (install original "replacement" :act #{:mcp-call})
        read-only (install original "read" :read #{:mcp-call})
        input {:a/path "one" :null-field nil :purpose "specific operation"}
        create! (fn [system]
                  (approval-api/create system {:body-params {:tool (name tool-name) :input input}}))
        execute! (fn [system approval-id arguments]
                   (tools-api/execute-tool system {:body-params {:approval_id approval-id :input arguments}}
                                           (name tool-name)))]
    (try
      (is (= :permission-denied (error-type #(create! revoked))))
      (is (= :approval-invalid (error-type #(create! read-only))))
      (let [{:keys [status body]} (create! original)
            {:keys [id requested_permissions]} (:data (json/parse-string body true))]
        (is (= 201 status))
        (is (= ["mcp-call"] requested_permissions))
        (is (= :permission-denied (error-type #(approval-api/decide revoked {} id :approved))))
        (is (= :approval-invalid (error-type #(approval-api/decide replacement {} id :approved))))
        (is (= 200 (:status (approval-api/decide original {} id :approved))))
        (is (= :permission-denied (error-type #(execute! revoked id input))))
        (is (= :approval-invalid (error-type #(execute! replacement id input))))
        (is (= :approval-invalid (error-type #(execute! read-only id input))))
        (doseq [arguments [(dissoc input :null-field)
                           (-> input (dissoc :a/path) (assoc :b/path "one"))
                           (assoc input :purpose "another operation")]]
          (is (= :approval-invalid (error-type #(execute! original id arguments)))))
        (is (= 403 (:status (approval-ui/tool-approval-run revoked {} id))))
        (is (= 403 (:status (approval-ui/tool-approval-run replacement {} id))))
        (is (empty? @calls))
        (is (= 200 (:status (execute! original id input))))
        (is (= [input] @calls)))
      (finally
        (sqlite/close-store! store)
        (.delete db)))))
