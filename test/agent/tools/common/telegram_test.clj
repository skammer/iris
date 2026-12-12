(ns agent.tools.common.telegram-test
  (:require
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.telegram-outbox :as outbox]
   [agent.telegram.api :as telegram-api]
   [agent.telegram.test-support :refer [temp-db-path]]
   [clojure.java.io :as io]
   [agent.tools.common.telegram :as t-tool]
   [agent.tools.core :as tools]
   [clojure.test :refer [deftest is]]))

(deftest enabled-only-when-token-set
  (is (false? (t-tool/enabled? {})))
  (is (false? (t-tool/enabled? {:bot-token ""})))
  (is (true? (t-tool/enabled? {:bot-token "abc"}))))

(deftest send-photo-tool-requires-chat-id
  (let [tool (t-tool/create-send-photo-tool {:bot-token "t"})
        ex (try (tools/execute tool {:photo "https://example.com/a.png"} {})
                (catch Exception e e))]
    (is (= :missing-context (:type (ex-data ex))))))

(defn- with-store [f]
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})]
    (try
      (f store)
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest photo-and-document-return-queued-and-store-payload
  (with-store
    (fn [store]
      (let [config {:bot-token "t" :store store}
            context {:telegram-chat-id 100 :telegram-thread-id 7}
            photo (t-tool/create-send-photo-tool config)
            document (t-tool/create-send-document-tool config)]
        (doseq [[tool input expected]
                [[photo {:photo "https://example.com/a.png" :caption "hi"}
                  {:photo "https://example.com/a.png" :caption "hi" :forum? false}]
                 [document {:document "https://example.com/a.pdf"}
                  {:document "https://example.com/a.pdf" :caption nil :forum? false}]
                 [document {}
                  {:document "https://www.w3.org/WAI/ER/tests/xhtml/testfiles/resources/pdf/dummy.pdf"
                   :caption nil :forum? false}]]]
          (let [result (tools/execute tool input context)
                job (outbox/claim! store "default")]
            (is (= :queued (:delivery-status result)))
            (is (= (:delivery-id result) (:id job)))
            (is (= 7 (:thread_id job)))
            (is (= expected (db/parse-json-string (:payload_json job))))
            (outbox/settle! store (:id job) :sent {})))))))

(deftest ask-tool-sends-reply-keyboard
  (let [calls (atom [])
        reply-keyboards (atom {})]
    (with-redefs [telegram-api/send-message-with-reply-markup!
                  (fn [token chat-id text reply-markup]
                    (swap! calls conj {:token token
                                       :chat-id chat-id
                                       :text text
                                       :reply-markup reply-markup})
                    {:ok true})]
      (let [tool (t-tool/create-ask-tool {:bot-token "t"
                                          :reply-keyboards reply-keyboards
                                          :ask-timeout-seconds 3600})
            result (tools/execute tool
                                  {:question "Deploy?"
                                   :choices ["Yes" "No" "Later"]
                                   :input-placeholder "Pick option"}
                                  {:telegram-chat-id 200})]
        (is (= true (:sent result)))
        (is (= true (:awaiting-reply result)))
        (is (= [{:token "t"
                 :chat-id 200
                 :text "Deploy?"
                 :reply-markup {:keyboard [[{:text "Yes"} {:text "No"}]
                                           [{:text "Later"}]]
                                :resize_keyboard true
                                :one_time_keyboard true
                                :input_field_placeholder "Pick option"}}]
               @calls))
        (is (some? (get @reply-keyboards 200)))
        (future-cancel (:future (get @reply-keyboards 200)))))))

(deftest ask-tool-expires-and-removes-reply-keyboard
  (let [calls (atom [])
        expired (promise)
        reply-keyboards (atom {})]
    (with-redefs [telegram-api/send-message-with-reply-markup!
                  (fn [_ chat-id text reply-markup]
                    (swap! calls conj {:chat-id chat-id
                                       :text text
                                       :reply-markup reply-markup})
                    (when (= {:remove_keyboard true} reply-markup)
                      (deliver expired true))
                    {:ok true})]
      (let [tool (t-tool/create-ask-tool {:bot-token "t"
                                          :reply-keyboards reply-keyboards
                                          :ask-timeout-seconds 1})]
        (tools/execute tool
                       {:question "Still needed?" :choices ["Yes" "No"]}
                       {:telegram-chat-id 200})
        (is (= true (deref expired 2000 false)))
        (is (= {:chat-id 200
                :text "Question expired."
                :reply-markup {:remove_keyboard true}}
               (last @calls)))
        (is (nil? (get @reply-keyboards 200)))))))

(deftest send-document-snapshots-file-and-reuses-delivery-on-replay
  (with-store
    (fn [store]
      (let [tmp (java.nio.file.Files/createTempDirectory "iris-telegram-doc" (make-array java.nio.file.attribute.FileAttribute 0))
            file (.toFile (.resolve tmp "sample.txt"))
            config {:bot-token "t" :store store :document-roots [(str tmp)]}
            tool (t-tool/create-send-document-tool config)
            status-tool (t-tool/create-delivery-status-tool config)
            context {:telegram-chat-id 200 :telegram-thread-id 8 :permissions #{:filesystem-read}
                     :request-id "request" :tool-step 2 :tool-call-id "tool"}
            input {:document (str file) :caption "local"}]
        (try
          (spit file "hello")
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Insufficient permissions"
                                (tools/execute tool input (dissoc context :permissions))))
          (let [{:keys [delivery-id] :as result} (tools/execute tool input context)
                _ (io/delete-file file)
                replay (tools/execute tool input context)
                item (outbox/claim! store "default")]
            (is (= result replay))
            (is (= :queued (:delivery-status result)))
            (is (= "hello" (String. ^bytes (:attachment item) "UTF-8")))
            (is (= "sample.txt" (:filename (db/parse-json-string (:payload_json item)))))
            (is (= :sending (:delivery-status (tools/execute status-tool {:delivery-id delivery-id} context))))
            (is (thrown? clojure.lang.ExceptionInfo
                         (tools/execute status-tool {:delivery-id delivery-id} (assoc context :telegram-thread-id 9))))
            (outbox/settle! store delivery-id :sent {:message-ids [12]})
            (is (nil? (outbox/claim! store "default"))))
          (finally
            (io/delete-file file true)
            (io/delete-file (.toFile tmp) true)))))))

(deftest send-photo-tool-validates-input
  (let [tool (t-tool/create-send-photo-tool {:bot-token "t"})
        ex (try (tools/execute tool {:photo ""} {:telegram-chat-id 100})
                (catch Exception e e))]
    (is (#{:validation-failed} (:type (ex-data ex))))))
