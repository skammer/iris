(ns agent.tools.common.discovery-test
  (:require
   [agent.tools.common.discovery :as discovery]
   [agent.tools.core :as tools]
   [clojure.test :refer [deftest is]]))

(def catalog
  [{:name :read :description "Read a task detail" :input-schema {}}
   {:name :calendar__get :description "Get a calendar event"
    :input-schema {:properties {:events {:items {:properties {:roomCode {:type "string"}}}}}}}
   {:name :tasks__search :description "Search issues assigned to a user" :input-schema {}}
   {:name :tasks__archive :description "Archive completed tasks" :input-schema {}}])

(deftest search-prefers-exact-names-and-indexes-english-russian-and-schema-terms
  (let [tool (discovery/create-search-tool)
        search #(tools/execute tool {:query %1 :limit %2} {:discoverable-tools catalog})]
    (is (true? (:activates-tools? (tools/describe tool))))
    (is (= [:read] (:activate-tools (search "read" 1))))
    (is (= [:tasks__search] (:activate-tools (search "search" 1))))
    (is (= [:tasks__search] (:activate-tools (search "найди задачи" 1))))
    (is (= [:calendar__get] (:activate-tools (search "room code" 8))))
    (is (= [:calendar__get] (:activate-tools (search "get" 1))))
    (is (= [] (:activate-tools (tools/execute tool {:query "tasks__archive"} {}))))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"schema validation"
                          (tools/execute tool {:query "read" :discoverable-tools catalog} {})))))

(deftest discovery-ties-and-limits-are-stable
  (let [tool (discovery/create-search-tool)
        search #(tools/execute tool {:query "item" :limit 1}
                               {:discoverable-tools %})
        first-tool {:name :a_tool :description "Retrieve an item"}
        second-tool {:name :b_tool :description "Retrieve an item"}]
    (is (= [:a_tool] (:activate-tools (search [first-tool second-tool]))))
    (is (= (search [first-tool second-tool]) (search [second-tool first-tool])))))
