(ns agent.runtime.tool-router-test
  (:require
   [agent.runtime.tool-router :as tool-router]
   [clojure.test :refer [deftest is]]))

(def tools
  [{:name :read :category :system :operation :read :routing-categories #{:read}}
   {:name :ls :category :system :operation :read :routing-categories #{:read :search}}
   {:name :write :category :system :operation :act :routing-categories #{:write}}
   {:name :bash :category :system :operation :act :routing-categories #{:run}}
   {:name :http :category :api :operation :act :routing-categories #{:web :read}}
   {:name :telegram_send_document :category :messaging :operation :act :routing-categories #{:messaging}}])

(deftest route-tools-adds-respond-and-shrinks-schema-test
  (let [routed (tool-router/route-tools
                {:tools tools
                 :profile {:respond-tool? true
                           :tool-routing? true}
                 :messages [{:role "user" :content "read file"}]})]
    (is (= #{:read :ls :http :respond} (:allowed-tools routed)))))

(deftest route-tools-keeps-telegram-document-for-russian-send-request-test
  (let [routed (tool-router/route-tools
                {:tools tools
                 :profile {:respond-tool? true
                           :tool-routing? true}
                 :messages [{:role "user"
                             :content "попробуем ещё раз. А отправь мне какой-нибудь документ."}]})]
    (is (= #{:telegram_send_document :respond} (:allowed-tools routed)))))

(deftest route-tools-keeps-read-and-telegram-for-russian-find-and-send-request-test
  (let [routed (tool-router/route-tools
                {:tools tools
                 :profile {:respond-tool? true
                           :tool-routing? true}
                 :messages [{:role "user"
                             :content "попробуем ещё раз. А отправь мне какой-нибудь документ. Ну типа найди в ~ и отправь"}]})]
    (is (= #{:read :ls :http :telegram_send_document :respond} (:allowed-tools routed)))))

(deftest route-tools-includes-reaction-tools-in-read-requests
  (let [catalog (conj tools {:name :telegram_list_reactions :category :messaging :operation :read})
        routed (tool-router/route-tools {:tools catalog :profile {:tool-routing? true}
                                         :messages [{:content "Покажи реакции на сообщение"}]})]
    (is (contains? (:allowed-tools routed) :telegram_list_reactions))))

(deftest route-tools-fallback-all-test
  (let [routed (tool-router/route-tools
                {:tools tools
                 :profile {:respond-tool? true
                           :tool-routing? false}
                 :messages []})]
    (is (= #{:read :ls :write :bash :http :telegram_send_document :respond} (:allowed-tools routed)))))

(deftest deferred-tools-activate-only-from-authorized-catalog
  (let [catalog (conj tools {:name :tool_search} {:name :tool_result_read} {:name :context})
        opts {:tools catalog :profile {:tool-discovery? true :core-tools [:read]}}
        initial (tool-router/route-tools opts)
        resumed (tool-router/route-tools (assoc opts :active-tools [:http "foreign"]))]
    (is (= #{:read :tool_search :tool_result_read :context} (:allowed-tools initial)))
    (is (= #{:read :http :tool_search :tool_result_read :context} (:allowed-tools resumed)))
    (is (contains? (set (map :name (:discoverable-tools initial))) :http))
    (is (not (contains? (set (map :name (:discoverable-tools resumed))) :http)))
    (is (not (contains? (:allowed-tools (tool-router/route-tools {:tools catalog})) :tool_search)))))
