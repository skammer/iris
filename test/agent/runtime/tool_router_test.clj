(ns agent.runtime.tool-router-test
  (:require
   [agent.runtime.tool-router :as tool-router]
   [clojure.test :refer [deftest is]]))

(def tools
  [{:name :fs_read :category :system :operation :read :routing-categories #{:read}}
   {:name :fs_list :category :system :operation :read :routing-categories #{:read :search}}
   {:name :fs_write :category :system :operation :act :routing-categories #{:write}}
   {:name :shell :category :system :operation :act :routing-categories #{:run}}
   {:name :http :category :api :operation :act :routing-categories #{:web :read}}
   {:name :telegram_send_document :category :messaging :operation :act :routing-categories #{:messaging}}])

(deftest route-tools-adds-respond-and-shrinks-schema-test
  (let [routed (tool-router/route-tools
                {:tools tools
                 :profile {:respond-tool? true
                           :tool-routing? true}
                 :messages [{:role "user" :content "read file"}]})]
    (is (= #{:fs_read :fs_list :http :respond} (:allowed-tools routed)))))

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
    (is (= #{:fs_read :fs_list :http :telegram_send_document :respond} (:allowed-tools routed)))))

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
    (is (= #{:fs_read :fs_list :fs_write :shell :http :telegram_send_document :respond} (:allowed-tools routed)))))

(deftest deferred-tools-activate-only-from-authorized-catalog
  (let [catalog (conj tools {:name :tool_search} {:name :tool_result_read})
        opts {:tools catalog :profile {:tool-discovery? true :core-tools [:fs_read]}}
        initial (tool-router/route-tools opts)
        resumed (tool-router/route-tools (assoc opts :active-tools [:http "foreign"]))]
    (is (= #{:fs_read :tool_search :tool_result_read} (:allowed-tools initial)))
    (is (= #{:fs_read :http :tool_search :tool_result_read} (:allowed-tools resumed)))
    (is (contains? (set (map :name (:discoverable-tools initial))) :http))
    (is (not (contains? (set (map :name (:discoverable-tools resumed))) :http)))
    (is (not (contains? (:allowed-tools (tool-router/route-tools {:tools catalog})) :tool_search)))))
