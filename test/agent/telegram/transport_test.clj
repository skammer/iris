(ns agent.telegram.transport-test
  (:require
   [agent.telegram.test-support :refer [chat-stub photo-update-for recording-opts rich-test-config temp-db-path update-for voice-update-for]]
   [agent.chat :as chat]
   [agent.persistence.sqlite :as sqlite]
   [agent.system.events :as system-events]
   [agent.telegram :as telegram]
   [agent.telegram.api :as telegram-api]
   [agent.telegram.rich :as rich]
   [clj-http.client :as http]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is ]]))

(deftest telegram-get-updates-subscribes-to-handled-update-types
  (let [calls (atom [])]
    (with-redefs [telegram-api/request! (fn [_ method body]
	                                          (swap! calls conj {:method method :body body})
	                                          [])]
      (telegram-api/get-updates! "token" {:offset 10 :timeout 1 :limit 2})
      (is (= [{:method "getUpdates"
               :body {:timeout 1
                      :limit 2
                      :allowed_updates ["message" "callback_query"
                                        "stopped_message_generation"
                                        "message_reaction" "message_reaction_count"]
                      :offset 10}}]
             @calls)))))

(deftest telegram-api-preserves-status-and-hides-the-url-from-transport-errors
  (let [request #(telegram-api/request! "123:fixture" "getUpdates" {})
        failure #(try (request) (catch clojure.lang.ExceptionInfo e e))]
    (with-redefs [http/post (constantly {:status 200 :body "{\"ok\":true,\"result\":[{\"update_id\":1}]}"})]
      (is (= [{:update_id 1}] (request))))
    (with-redefs [http/post (constantly {:status 502 :body "<html>Bad gateway</html>"})]
      (is (= 502 (:status (ex-data (failure))))))
    (with-redefs [http/post (fn [url _] (throw (java.io.IOException. url)))]
      (let [e (failure)]
        (is (= :telegram-transport-error (:type (ex-data e))))
        (is (nil? (ex-cause e)))
        (is (not (.contains (pr-str (Throwable->map e)) "123:fixture")))))))

(deftest rich-fallback-sends-only-the-undelivered-chunks
  (let [calls (atom [])
        markup {:inline_keyboard [[{:text "Yes" :callback_data "yes"}]]}]
    (with-redefs [rich/final-chunks (fn [_ _] ["first" "second" "third"])
                  telegram-api/request! (fn [_ method body]
                                           (swap! calls conj [method body])
                                           (when (= "second" (get-in body [:rich_message :markdown]))
                                             (throw (ex-info "Rejected" {:status 400})))
                                           true)]
      (is (= [true true true]
             (telegram-api/send-message-with-reply-markup! "token" 10 "original" markup))))
    (is (= ["sendRichMessage" "sendRichMessage" "sendMessage" "sendMessage"] (mapv first @calls)))
    (is (= [markup nil nil nil] (mapv #(get-in % [1 :reply_markup]) @calls)))
    (is (= ["second" "third"] (mapv #(get-in % [1 :text]) (drop 2 @calls))))))

(deftest rate-limited-fallback-preserves-the-rendering-path
  (let [calls (atom [])
        completed (volatile! [])
        send! (fn [previous]
                (binding [telegram-api/*send-progress* {:previous previous :completed completed}]
                  (telegram-api/send-reply! "123:fixture" 10
                                            {:rich? true :text "answer" :legacy-thinking-html "preview"})))]
    (with-redefs [telegram-api/request!
                  (fn [_ method body]
                    (let [n (count (swap! calls conj [method (:text body)]))]
                      (case n
                        1 (throw (ex-info "Method unavailable" {:type :telegram-api-error :status 404}))
                        3 (throw (ex-info "Rate limited" {:type :telegram-api-error :status 429}))
                        {:message_id n})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Rate limited" (send! [])))
      (let [progress @completed]
        (vreset! completed [])
        (is (= [2 4] (mapv :message_id (send! progress)))))
      (is (= [["sendRichMessage" nil] ["sendMessage" "preview"]
              ["sendMessage" "answer"] ["sendMessage" "answer"]] @calls)))))

(deftest telegram-send-chat-action-calls-api
  (let [calls (atom [])]
    (with-redefs [telegram-api/request! (fn [token method body]
                                          (swap! calls conj {:token token
                                                             :method method
                                                             :body body})
                                          {:ok true})]
      (telegram-api/send-chat-action! "token" 100 "typing")
      (is (= [{:token "token"
               :method "sendChatAction"
               :body {:chat_id 100
                      :action "typing"}}]
             @calls)))))

(deftest telegram-send-message-disables-link-preview
  (let [calls (atom [])]
    (with-redefs [telegram-api/request! (fn [token method body]
                                          (swap! calls conj {:token token
                                                             :method method
                                                             :body body})
                                          {:ok true})]
      (telegram-api/send-message! "token" 100 "https://example.com")
      (is (= [{:token "token"
               :method "sendMessage"
               :body {:chat_id 100
                      :text "https://example\\.com"
                      :parse_mode "MarkdownV2"
                      :link_preview_options {:is_disabled true}}}]
             @calls)))))

(deftest telegram-send-html-message-uses-rich-message
  (let [calls (atom [])]
    (with-redefs [telegram-api/request! (fn [token method body]
                                          (swap! calls conj {:token token
                                                             :method method
                                                             :body body})
                                          {:ok true})]
      (telegram-api/send-html-message! "token" 100 "<blockquote expandable>x</blockquote>")
      (is (= [{:token "token"
               :method "sendRichMessage"
               :body {:chat_id 100
                      :rich_message {:markdown "<blockquote expandable>x</blockquote>"}
                      :link_preview_options {:is_disabled true}}}]
             @calls)))))

(deftest telegram-long-html-message-uses-rich-chunks-without-truncation
  (let [calls (atom [])
        text (apply str (repeat 70000 "x"))]
    (with-redefs [telegram-api/request! (fn [token method body]
                                          (swap! calls conj {:token token
                                                             :method method
                                                             :body body})
                                          {:ok true})]
      (telegram-api/send-html-message! "token" 100 text))
    (is (= 3 (count @calls)))
    (is (every? #(= "sendRichMessage" (:method %)) @calls))
    (is (= 70000
           (->> @calls
                (map #(count (get-in % [:body :rich_message :markdown])))
                (reduce +))))
    (is (every? #(<= (count (get-in % [:body :rich_message :markdown])) 32768)
                @calls))))

(deftest telegram-rich-message-chunks-long-markdown
  (let [calls (atom [])
        text (apply str (repeat 70000 "x"))]
    (with-redefs [telegram-api/request! (fn [token method body]
                                          (swap! calls conj {:token token
                                                             :method method
                                                             :body body})
                                          {:ok true})]
      (telegram-api/send-rich-message! "token" 100 text))
    (is (= 3 (count @calls)))
    (is (every? #(= "sendRichMessage" (:method %)) @calls))
    (is (= 70000
           (->> @calls
                (map #(count (get-in % [:body :rich_message :markdown])))
                (reduce +))))))

(deftest telegram-rich-reply-markup-attaches-only-to-first-chunk
  (let [calls (atom [])
        text (apply str (repeat 70000 "x"))
        markup {:inline_keyboard [[{:text "Run" :callback_data "run"}]]}]
    (with-redefs [telegram-api/request! (fn [token method body]
                                          (swap! calls conj {:token token
                                                             :method method
                                                             :body body})
                                          {:ok true})]
      (telegram-api/send-message-with-reply-markup! "token" 100 text markup))
    (is (= 3 (count @calls)))
    (is (= markup (get-in (first @calls) [:body :reply_markup])))
    (is (every? #(nil? (get-in % [:body :reply_markup]))
                (rest @calls)))))

(deftest telegram-rich-send-failure-falls-back-to-legacy-chunks
  (let [calls (atom [])
        text (apply str (repeat 9000 "x"))]
    (with-redefs [telegram-api/request! (fn [_ method body]
                                          (if (= "sendRichMessage" method)
                                            (throw (ex-info "rich rejected"
                                                            {:type :telegram-api-error}))
                                            (do
                                              (swap! calls conj {:method method
                                                                 :body body})
                                              {:ok true})))]
      (telegram-api/send-html-message! "token" 100 text))
    (is (= ["sendMessage" "sendMessage" "sendMessage"] (mapv :method @calls)))
    (is (= 9000 (->> @calls (map #(count (get-in % [:body :text]))) (reduce +))))))

(deftest telegram-tool-summary-falls-back-to-literal-text
  (let [plain "Run command · Error\nCommand · echo '**tag** <x>'"
        calls (atom [])]
    (with-redefs [telegram-api/request!
                  (fn [_ method payload]
                    (swap! calls conj [method payload])
                    (if (= "sendRichMessage" method)
                      (throw (ex-info "rich rejected" {:type :telegram-api-error :status 400}))
                      {:message_id 7}))]
      (is (= [{:message_id 7}]
             (telegram-api/send-reply! "token" 100 {:text "<details><summary>Tools</summary>Run command</details>"
                                                    :rich? true :legacy-text plain :legacy-plain? true}))))
    (let [[method fallback] (last @calls)]
      (is (= "sendMessage" method))
      (is (= plain (:text fallback)))
      (is (nil? (:parse_mode fallback))))))

(deftest telegram-photo-command-sends-photo
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        sent (atom [])
        photos (atom [])
        system {:store store :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}}
        opts {:send-message-fn (fn [chat-id text]
                                 (swap! sent conj {:chat-id chat-id :text text}))
              :send-photo-fn (fn [chat-id url caption]
                               (swap! photos conj {:chat-id chat-id
                                                   :url url
                                                   :caption caption}))}]
    (try
      (is (= :processed
             (telegram/process-update! system config opts
                                       (update-for 1 100 7 "/photo https://example.com/a.png nice cat"))))
      (is (= [{:chat-id 100 :url "https://example.com/a.png" :caption "nice cat"}] @photos))
      (is (= :processed
             (telegram/process-update! system config opts
                                       (update-for 2 100 7 "/photo"))))
      (is (= "Usage: /photo <url> [caption]" (:text (last @sent))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-photo-message-downloads-and-sends-rich-content-to-chat-test
  (let [path (temp-db-path)
        data-dir (.toFile (java.nio.file.Files/createTempDirectory
                           "iris-telegram-media-"
                           (make-array java.nio.file.attribute.FileAttribute 0)))
        store (sqlite/create-store {:path path :evict-on-close? true})
        sent (atom [])
        calls (atom [])
        system {:store store
                :config {:iris {:data-dir (.getAbsolutePath data-dir)}}
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}
                :max-download-bytes 1024}
        opts {:send-message-fn (fn [chat-id text]
                                 (swap! sent conj {:chat-id chat-id :text text}))
              :send-message-draft-fn (fn [& _] nil)
              :send-chat-action-fn (fn [& _] nil)
              :get-file-fn (fn [token file-id]
                             (swap! calls conj {:op :get-file
                                                :token token
                                                :file-id file-id})
                             {:file_path "photos/big.jpg"
                              :file_size 11})
              :download-file-fn (fn [token file-path]
                                  (swap! calls conj {:op :download
                                                     :token token
                                                     :file-path file-path})
                                  (.getBytes "image-bytes" "UTF-8"))}]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [{:keys [messages]} emit!]
                                 (swap! calls conj {:op :chat
                                                    :messages messages})
                                 (emit! :message-end {:content "ok" :final? true})
                                 {:content "ok"}))]
        (is (= :processed
               (telegram/process-update! system config opts
                                         (photo-update-for 1 100 7 "what is this?")))))
      (let [content (->> @calls (filter #(= :chat (:op %))) first :messages first :content)
            saved-file (io/file data-dir "telegram-media" "100" "1-01-big.jpg")]
        (is (= {:type :text
                :text (str "what is this?\n\n"
                           "Local copies of attached files:\n"
                           "- " (.getAbsolutePath saved-file))}
               (first content)))
        (is (= [{:type :image
                 :source {:type :base64
                          :media-type "image/jpeg"
                          :local-path (.getAbsolutePath saved-file)
                          :value "aW1hZ2UtYnl0ZXM="}
                 :alt "Telegram photo"
                 :filename "big.jpg"}]
               (rest content)))
        (is (.isFile saved-file))
        (is (= "image-bytes" (slurp saved-file))))
      (is (= [{:op :get-file :token "token" :file-id "big"}
              {:op :download :token "token" :file-path "photos/big.jpg"}]
             (take 2 @calls)))
      (is (= [{:chat-id 100 :text "ok"}] @sent))
      (finally
        (sqlite/close-store! store)
        (doseq [file (reverse (file-seq data-dir))]
          (io/delete-file file true))
        (io/delete-file path true)))))

(deftest telegram-voice-message-becomes-audio-content-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        seen (atom nil)
        system {:store store
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}
                :max-download-bytes 1024}
        opts {:send-message-fn (fn [_ _] nil)
              :send-message-draft-fn (fn [& _] nil)
              :send-chat-action-fn (fn [& _] nil)
              :get-file-fn (fn [_ _] {:file_path "voice/file.ogg"
                                      :file_size 12})
              :download-file-fn (fn [_ _] (.getBytes "ogg" "UTF-8"))}]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [{:keys [messages]} _emit!]
                                 (reset! seen (-> messages first :content))
                                 {:content "ok"}))]
        (is (= :processed
               (telegram/process-update! system config opts
                                         (voice-update-for 2 100 7)))))
      (is (= [{:type :text :text "Analyze attached audio."}
              {:type :audio
               :source {:type :base64
                        :media-type "audio/ogg"
                        :value "b2dn"}
               :alt "Telegram voice message"
               :filename "file.ogg"}]
             @seen))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-file-command-sends-document
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        docs (atom [])
        system {:store store :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}}
        opts {:send-message-fn (fn [_ _] nil)
              :send-document-fn (fn [chat-id url caption]
                                  (swap! docs conj {:chat-id chat-id
                                                    :url url
                                                    :caption caption}))}]
    (try
      (is (= :processed
             (telegram/process-update! system config opts
                                       (update-for 1 100 7 "/file https://example.com/a.pdf"))))
      (is (= [{:chat-id 100 :url "https://example.com/a.pdf" :caption nil}] @docs))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-inbound-rich-message-converts-to-markdown
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        seen-content (atom nil)
        recorders {:sent (atom []) :html-sent (atom []) :drafts (atom [])
                   :rich-sent (atom []) :rich-drafts (atom [])}
        system {:store store
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)}
        opts (recording-opts recorders)
        update {:update_id 1
                :message {:message_id 1
                          :from {:id 7}
                          :chat {:id 100 :type "private" :first_name "Test"}
                          :rich_message {:blocks [{:type "heading" :text "Hi" :size 1}
                                                  {:type "paragraph" :text "body"}]}}}]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [{:keys [messages]} emit!]
                                 (reset! seen-content (-> messages first :content))
                                 (emit! :message-end {:content "ok" :final? true})
                                 {:content "ok"}))]
        (is (= :processed
               (telegram/process-update! system (rich-test-config) opts update))))
      (is (= "# Hi\n\nbody" @seen-content))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-send-rich-message-calls-api
  (let [calls (atom [])]
    (with-redefs [telegram-api/request! (fn [token method body]
                                          (swap! calls conj {:token token
                                                             :method method
                                                             :body body})
                                          {:ok true})]
      (telegram-api/send-rich-message! "token" 100 "# Hello")
      (telegram-api/send-rich-message! "token" 100 "pick" {:reply-markup {:inline_keyboard []}})
      (telegram-api/send-rich-message-draft! "token" 100 42 "partial"))
    (is (= [{:token "token"
             :method "sendRichMessage"
             :body {:chat_id 100
                    :rich_message {:markdown "# Hello"}
                    :link_preview_options {:is_disabled true}}}
            {:token "token"
             :method "sendRichMessage"
             :body {:chat_id 100
                    :rich_message {:markdown "pick"}
                    :reply_markup {:inline_keyboard []}
                    :link_preview_options {:is_disabled true}}}
            {:token "token"
             :method "sendRichMessageDraft"
             :body {:chat_id 100
                    :draft_id 42
                    :rich_message {:markdown "partial"}
                    :link_preview_options {:is_disabled true}}}]
           @calls))))

(deftest telegram-bot-api-10-3-rich-ephemeral-and-stop-payloads
  (let [calls (atom [])]
    (with-redefs [telegram-api/request! (fn [_ method body]
                                          (swap! calls conj {:method method :body body})
                                          {:ephemeral_message_id 9})]
      (telegram-api/send-rich-message!
       "token" -100 "<tg-document src=\"tg://document?id=report\"></tg-document>"
       {:media [{:id "report"
                 :media {:type "document" :media "file-id"}}]
        :ephemeral-message-parameters {:receiver_user_id 7
                                       :callback_query_id "cb-1"
                                       :replace_callback_query_message true}})
      (telegram-api/send-message-draft!
       "token" 100 42 "partial" {:can-stop? true :keep-on-stop? true})
      (telegram-api/send-rich-message-draft!
       "token" 100 42 "partial" {:can-stop? true :keep-on-stop? true})
      (telegram-api/edit-ephemeral-rich-message! "token" -100 7 9 "done")
      (telegram-api/edit-ephemeral-message-media!
       "token" -100 7 9 {:type "document" :media "new-file-id"})
      (telegram-api/delete-ephemeral-message! "token" -100 7 9))
    (is (= [{:method "sendRichMessage"
             :body {:chat_id -100
                    :rich_message
                    {:markdown "<tg-document src=\"tg://document?id=report\"></tg-document>"
                     :media [{:id "report"
                              :media {:type "document" :media "file-id"}}]}
                    :ephemeral_message_parameters
                    {:receiver_user_id 7
                     :callback_query_id "cb-1"
                     :replace_callback_query_message true}
                    :link_preview_options {:is_disabled true}}}
            {:method "sendMessageDraft"
             :body {:chat_id 100 :draft_id 42
                    :text "partial" :parse_mode "MarkdownV2"
                    :can_stop true :keep_on_stop true
                    :link_preview_options {:is_disabled true}}}
            {:method "sendRichMessageDraft"
             :body {:chat_id 100 :draft_id 42
                    :rich_message {:markdown "partial"}
                    :can_stop true :keep_on_stop true
                    :link_preview_options {:is_disabled true}}}
            {:method "editEphemeralMessageText"
             :body {:chat_id -100 :receiver_user_id 7 :ephemeral_message_id 9
                    :rich_message {:markdown "done"}
                    :link_preview_options {:is_disabled true}}}
            {:method "editEphemeralMessageMedia"
             :body {:chat_id -100 :receiver_user_id 7 :ephemeral_message_id 9
                    :media {:type "document" :media "new-file-id"}}}
            {:method "deleteEphemeralMessage"
             :body {:chat_id -100 :receiver_user_id 7 :ephemeral_message_id 9}}]
           @calls))))

(deftest telegram-ephemeral-media-supports-new-file-upload
  (let [call (atom nil)]
    (with-redefs [telegram-api/multipart-request!
                  (fn [token method parts]
                    (reset! call {:token token :method method :parts parts})
                    true)]
      (telegram-api/edit-ephemeral-message-media-file!
       "token" -100 7 9 {:type "document"} "/tmp/report.pdf"))
    (is (= "token" (:token @call)))
    (is (= "editEphemeralMessageMedia" (:method @call)))
    (is (= ["chat_id" "receiver_user_id" "ephemeral_message_id" "media"
            "ephemeral_media"]
           (mapv :name (:parts @call))))
    (is (= "{\"type\":\"document\",\"media\":\"attach://ephemeral_media\"}"
           (:content (nth (:parts @call) 3))))))
