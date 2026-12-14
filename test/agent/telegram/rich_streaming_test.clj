(ns agent.telegram.rich-streaming-test
  (:require
   [agent.telegram.test-support :refer [chat-stub recording-opts rich-test-config temp-db-path update-for]]
   [agent.chat :as chat]
   [agent.persistence.sqlite :as sqlite]
   [agent.system.events :as system-events]
   [agent.telegram :as telegram]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is testing]]))

(deftest telegram-finalizes-with-full-content-after-incomplete-deltas
  (doseq [mode [:legacy :rich :downgraded]]
    (testing (name mode)
      (let [path (temp-db-path)
            store (sqlite/create-store {:path path :evict-on-close? true})
            recorders {:sent (atom []) :html-sent (atom []) :drafts (atom [])
                       :rich-sent (atom []) :rich-drafts (atom [])}
            system {:store store
                    :event-bus (system-events/create-event-bus)
                    :event-sink (fn [_] nil)}
            prefix "Проверенные и стабильные вариан"
            final (str prefix "ты - Qwen3, GigaEmbeddings, BGE-M3, e5.")
            config (assoc (rich-test-config) :rich-messages? (not= :legacy mode))
            opts (if (= :downgraded mode)
                   (recording-opts recorders
                                   :rich-draft-fn (fn [& _]
                                                    (throw (ex-info "rich draft unavailable" {}))))
                   (recording-opts recorders))]
        (try
          (with-redefs [chat/run! (chat-stub
                                   (fn [_ emit!]
                                     (emit! :message-update {:delta prefix})
                                     (emit! :message-end {:content final :final? true})
                                     {:content final}))]
            (is (= :processed
                   (telegram/process-update! system config opts
                                             (update-for 1 100 7 "hi")))))
          (let [texts (concat (map :text @(:sent recorders))
                              (map :markdown @(:rich-sent recorders)))]
            (is (= [final] (vec texts))
                "send authoritative final content once, replacing the incomplete preview"))
          (finally
            (sqlite/close-store! store)
            (io/delete-file path true)))))))

(deftest telegram-rich-final-clears-stale-reply-keyboard
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        rich-sent (atom [])
        rich-with-markup (atom [])
        expiry (future (Thread/sleep 60000))
        reply-keyboards (atom {100 {:id "old" :future expiry}})
        system {:store store
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)
                :telegram-reply-keyboards reply-keyboards}
        opts (assoc (recording-opts
                     {:sent (atom []) :html-sent (atom []) :drafts (atom [])
                      :rich-sent rich-sent :rich-drafts (atom [])})
                    :send-rich-message-with-reply-markup-fn
                    (fn [chat-id markdown reply-markup]
                      (swap! rich-with-markup conj
                             {:chat-id chat-id
                              :markdown markdown
                              :reply-markup reply-markup})))]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [_ emit!]
                                 (emit! :message-update {:delta "fresh answer"})
                                 (emit! :message-end {:content "fresh answer" :final? true})
                                 {:content "fresh answer"}))]
        (is (= :processed
               (telegram/process-update! system (rich-test-config) opts
                                         (update-for 1 100 7 "new context")))))
      (is (= [{:chat-id 100
               :markdown "fresh answer"
               :reply-markup {:remove_keyboard true}}]
             @rich-with-markup))
      (is (nil? (get @reply-keyboards 100)))
      (is (empty? @rich-sent))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-rich-final-keeps-keyboard-from-current-ask
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        rich-sent (atom [])
        rich-with-markup (atom [])
        system {:store store
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)}
        opts (assoc (recording-opts
                     {:sent (atom []) :html-sent (atom []) :drafts (atom [])
                      :rich-sent rich-sent :rich-drafts (atom [])})
                    :send-rich-message-with-reply-markup-fn
                    (fn [& args] (swap! rich-with-markup conj args)))]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [_ emit!]
                                 (emit! :tool-execution-end
                                        {:receipt {:tool-name "telegram_ask"
                                                   :status :ok}})
                                 (emit! :message-update {:delta "waiting"})
                                 (emit! :message-end {:content "waiting" :final? true})
                                 {:content "waiting"}))]
        (is (= :processed
               (telegram/process-update! system (rich-test-config) opts
                                         (update-for 1 100 7 "ask me")))))
      (is (empty? @rich-with-markup))
      (is (some #(= "waiting" (:markdown %)) @rich-sent))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))
