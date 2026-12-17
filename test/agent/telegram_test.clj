(ns agent.telegram-test
  (:require
   [agent.telegram.test-support :refer [chat-stub eventually temp-db-path update-for]]
   [agent.channels.core :as channels]
   [agent.chat :as chat]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.telegram-inbox :as inbox]
   [agent.system.events :as system-events]
   [agent.telegram :as telegram]
   [agent.telegram.transport :as transport]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is ]]))

(deftest telegram-advertises-only-implemented-adapter-capabilities
  (let [service (telegram/create-service {:config {:channel-adapters {:telegram {:bot-token "token"}}}})
        caps (:capabilities (channels/describe-adapter service))]
    (is (= #{:supports-outbound
             :supports-typing}
           caps))
    (is (empty? (channels/capability-validation-errors service)))))

(deftest telegram-async-chat-does-not-send-agent-lifecycle-messages
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        sent (atom [])
        active-tasks (atom {})
        system {:store store
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}}
        opts {:async-chat? true
              :active-tasks active-tasks
              :send-message-fn (fn [chat-id text]
                                 (swap! sent conj {:chat-id chat-id :text text}))
              :send-message-draft-fn (fn [& _] nil)
              :send-chat-action-fn (fn [& _] nil)}]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [_ emit!]
                                 (emit! :message-update {:delta "pong"})
                                 (emit! :message-end {:content "pong" :final? true})
                                 {:content "pong"}))]
        (is (= :processed
               (telegram/process-update! system config opts (update-for 1 100 7 "hi")))))
      (is (eventually #(empty? @active-tasks)))
      (is (not-any? #(#{"Agent started." "Agent stopped."} (:text %)) @sent))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-service-start-stop-skips-revoked-chats
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        sent (atom [])
        marked (atom [])
        menu-calls (atom [])
        system {:store store
                :config {:channel-adapters {:telegram {:enabled true
                                                       :bot-token "token"
                                                       :poll-timeout-seconds 1
                                                       :poll-limit 1
                                                       :allowlist {:user-ids ["100"]}}}}
                :event-sink (fn [_] nil)}
        service (telegram/create-service
                 system
                 {:get-updates-fn (fn [_]
                                    (Thread/sleep 50)
                                    [])
                  :menu-request-fn (fn [method body]
                                     (swap! menu-calls conj [method body]))
                  :send-message-fn (fn [chat-id text]
                                     (swap! sent conj {:chat-id chat-id :text text}))
                  :send-message-with-reply-markup-fn
                  (fn [chat-id text reply-markup]
                    (swap! marked conj {:chat-id chat-id
                                        :text text
                                        :reply-markup reply-markup}))})]
    (try
      (sqlite/ensure-channel-session!
       store
       {:source :telegram
        :external-chat-id 100
        :title "Telegram: Test"
        :metadata {:chat {:id 100 :type "private"}}})
      (doseq [[id kind] [[101 "private"] [-102 "group"]]]
        (sqlite/ensure-channel-session!
         store {:source :telegram :external-chat-id id :title "Revoked"
                :metadata {:chat {:id id :type kind}}}))
      (telegram/start! service)
      (is (eventually #(= 3 (count @menu-calls))))
      (is (= ["default" "all_private_chats" "all_group_chats"]
             (mapv #(get-in % [1 :scope :type]) @menu-calls)))
      (doseq [[method {:keys [commands]}] @menu-calls]
        (is (= "setMyCommands" method))
        (is (= ["start" "help" "stop" "reset" "memory" "agents" "status" "prompt"
                "loop" "skills" "photo" "file"]
               (mapv :command commands))))
      (is (= [{:chat-id 100
               :text "Agent started."
               :reply-markup {:remove_keyboard true}}]
             @marked))
      (is (empty? @sent))
      (telegram/stop! service 1000)
      (is (= [{:chat-id 100 :text "Agent stopped."}] @sent))
      (telegram/stop! service 1000)
      (is (= 1 (count @sent)))
      (finally
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-poller-checkpoints-while-another-chat-is-running
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        system {:store store :event-bus (system-events/create-event-bus) :event-sink identity
                :config {:channel-adapters {:telegram {:enabled true :bot-token "735:fixture"
                                                       :allowlist {:allow-all? true}}}}}
        enter (promise)
        release (promise)
        other-chat (promise)
        polls (atom [])
        calls (atom [])
        service (telegram/create-service
                 system
                 {:send-message-fn (fn [& _])
                  :menu-request-fn (fn [& _])
                  :send-message-draft-fn (fn [& _])
                  :send-chat-action-fn (fn [& _])
                  :get-updates-fn (fn [{:keys [offset]}]
                                    (swap! polls conj offset)
                                    (case offset
                                      nil [(update-for 10 100 7 "first")]
                                      11 [(update-for 10 100 7 "first")
                                          (update-for 11 100 7 "next")
                                          (update-for 12 200 7 "other")]
                                      []))})]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [{:keys [request-id]} _]
                                 (swap! calls conj request-id)
                                 (case request-id
                                   "telegram:735:10" (do (deliver enter true) @release)
                                   "telegram:735:12" (deliver other-chat true)
                                   nil)
                                 {:content "done"}))]
        (telegram/start! service)
        (is (true? (deref enter 3000 false)))
        (is (true? (deref other-chat 3000 false)))
        (is (= [nil 11 13] (take 3 @polls)))
        (is (= "received" (:status (sqlite/get-channel-inbox-update store "telegram:735" 10))))
        (is (not-any? #{"telegram:735:11"} @calls))
        (deliver release true)
        (is (eventually #(= "processed" (:status (sqlite/get-channel-inbox-update store "telegram:735" 11)))))
        (is (= {"telegram:735:10" 1 "telegram:735:11" 1 "telegram:735:12" 1} (frequencies @calls))))
      (finally
        (deliver release true)
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-start-notification-precedes-polling-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        notifying (promise)
        release-notification (promise)
        polling (promise)
        service (telegram/create-service
                 {:store store
                  :config {:channel-adapters {:telegram {:enabled true :bot-token "token"
                                                         :allowlist {:chat-ids [100]}}}}
                  :event-sink (constantly nil)}
                 {:get-updates-fn (fn [_] (deliver polling true) (Thread/sleep 10) [])
                  :send-message-fn (fn [_ _] (deliver notifying true) @release-notification)})]
    (try
      (sqlite/ensure-channel-session! store {:source :telegram :external-chat-id 100 :title "test"})
      (let [starting (future (telegram/start! service))]
        (is (= true (deref notifying 1000 ::timeout)))
        (is (= ::not-polling (deref polling 100 ::not-polling)))
        (deliver release-notification true)
        (is (= service (deref starting 1000 ::timeout)))
        (is (= true (deref polling 1000 ::timeout))))
      (finally
        (deliver release-notification true)
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-stop-drains-replies-and-discards-late-polled-updates-test
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path})
        sent (atom [])
        processed (atom [])
        polling (promise)
        release-poll (promise)
        release-reply (promise)
        stopped (promise)
        active-tasks (atom {})
        service (telegram/create-service
                 {:store store
                  :config {:channel-adapters {:telegram {:enabled true :bot-token "token"
                                                         :allowlist {:chat-ids [100]}}}}
                  :event-sink (constantly nil)}
                 {:active-tasks active-tasks
                  :get-updates-fn (fn [_]
                                    (deliver polling true)
                                    @release-poll
                                    [(update-for 1 100 7 "late update")])
                  :send-message-fn (fn [_ text]
                                     (swap! sent conj text)
                                     (when (= "Agent stopped." text) (deliver stopped true)))})]
    (try
      (sqlite/ensure-channel-session! store {:source :telegram :external-chat-id 100 :title "test"})
      (with-redefs [telegram/process-update! (fn [& args] (swap! processed conj args))]
        (telegram/start! service)
        (is (= true (deref polling 1000 ::timeout)))
        (swap! active-tasks assoc 100
               {:future (future @release-reply (swap! sent conj "old reply"))})
        (let [stopping (future (telegram/stop! service 1000))]
          (is (eventually #(false? @(:running? service))))
          (deliver release-poll true)
          (is (= ::draining (deref stopped 100 ::draining)))
          (deliver release-reply true)
          (is (= service (deref stopping 2000 ::timeout)))
          (is (empty? @processed))
          (is (= ["Agent started." "old reply" "Agent stopped."] @sent))))
      (finally
        (deliver release-poll true)
        (deliver release-reply true)
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-service-resolves-reloaded-system
  (let [system-ref (atom nil)
        old-system {:version :old
                    :system-ref system-ref
                    :config {:channel-adapters {:telegram {}}}}
        new-system (assoc old-system :version :new)
        service (telegram/create-service old-system)]
    (reset! system-ref old-system)
    (reset! system-ref new-system)
    (is (= :new (:version (#'telegram/current-system (:system service)))))))

(deftest telegram-skills-command-and-slash-skill-ack-test
  (let [path (temp-db-path)
        root (.toFile (java.nio.file.Files/createTempDirectory "iris-telegram-skills-" (make-array java.nio.file.attribute.FileAttribute 0)))
        skill-dir (io/file root "review")
        _ (.mkdirs skill-dir)
        _ (spit (io/file skill-dir "SKILL.md")
                "---\nname: review\ndescription: Review code\n---\n# Review\n\nUse review checklist.")
        store (sqlite/create-store {:path path :evict-on-close? true})
        sent (atom [])
        prompts (atom [])
        system {:store store
                :skills-registry {:dirs [(.getAbsolutePath root)]}
                :event-bus (system-events/create-event-bus)
                :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}}
        opts {:send-message-fn (fn [chat-id text]
                                 (swap! sent conj {:chat-id chat-id :text text}))
              :send-chat-action-fn (fn [& _] nil)
              :send-message-draft-fn (fn [& _] nil)}]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [chat-opts emit!]
                                 (swap! prompts conj (get-in chat-opts [:messages 0 :content]))
                                 (emit! :message-end {:content "ok" :final? true})
                                 {:content "ok"}))]
        (telegram/process-update! system config opts (update-for 1 100 7 "/skills rev"))
        (telegram/process-update! system config opts (update-for 2 100 7 "/review this")))
      (is (str/includes? (:text (first @sent)) "/review - Review code"))
      (is (= "Skills: /review" (:text (second @sent))))
      (is (= "/review this" (first @prompts)))
      (finally
        (sqlite/close-store! store)
        (io/delete-file (io/file skill-dir "SKILL.md") true)
        (.delete skill-dir)
        (.delete root)
        (io/delete-file path true)))))

(deftest telegram-stop-cancels-active-chat
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        sent (atom [])
        active-tasks (atom {})
        task-started (promise)
        release-task (promise)
        task-id "task-1"
        task (future
               (deliver task-started true)
               @release-task)
        system {:store store
                :event-sink (fn [_] nil)}
        config {:bot-token "token"
                :allowlist {:allow-all? true}}
        opts {:active-tasks active-tasks
              :send-message-fn (fn [chat-id text]
                                 (swap! sent conj {:chat-id chat-id
                                                   :text text}))}]
    (try
      (is (true? (deref task-started 1000 false)))
      (swap! active-tasks assoc 100 {:id task-id :future task})
      (is (= :processed
             (telegram/process-update! system config opts (update-for 1 100 7 "/stop"))))
      (is (= [{:chat-id 100 :text "Stopping."}] @sent))
      (is (nil? (get @active-tasks 100)))
      (deliver release-task true)
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-allowlist-blocks-unknown
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        events (atom [])
        sent (atom [])
        system {:store store
                :event-sink #(swap! events conj %)}
        config {:bot-token "token"
                :allowlist {:user-ids ["7"]
                            :chat-ids []}}
        opts {:send-message-fn (fn [chat-id text]
                                 (swap! sent conj {:chat-id chat-id
                                                   :text text}))}]
    (try
      (is (= :blocked
             (telegram/process-update! system config opts (update-for 1 100 8 "hi"))))
      (is (empty? @sent))
      (is (= :telegram.blocked (:event-type (first @events))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-denies-empty-allowlist-by-default
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        events (atom [])
        sent (atom [])
        system {:store store
                :event-sink #(swap! events conj %)}
        config {:bot-token "token"
                :allowlist {:user-ids []
                            :chat-ids []}}
        opts {:send-message-fn (fn [chat-id text]
                                 (swap! sent conj {:chat-id chat-id
                                                   :text text}))}]
    (try
      (is (= :blocked
             (telegram/process-update! system config opts (update-for 1 100 8 "hi"))))
      (is (empty? @sent))
      (is (= :telegram.blocked (:event-type (first @events))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-native-stop-preserves-partial-and-cancels-matching-draft
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        finalized (atom 0)
        events (atom [])
        active-tasks (atom {100 {:session-id "session-1"
                                 :draft-id (atom 42)
                                 :finalize! #(swap! finalized inc)}})
        system {:store store :event-sink #(swap! events conj %)}
        config {:allowlist {:user-ids ["100"]}}
        update {:update_id 1
                :stopped_message_generation
                {:chat {:id 100 :type "private"}
                 :draft_id 42}}]
    (try
      (is (= :processed
             (telegram/process-update! system config {:active-tasks active-tasks} update)))
      (is (= 1 @finalized))
      (is (nil? (get @active-tasks 100)))
      (is (= :telegram.generation-stopped
             (:event-type (last @events))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-native-stop-ignores-stale-draft
  (let [active-tasks (atom {100 {:session-id "session-1"
                                 :draft-id (atom 41)}})
        update {:update_id 1
                :stopped_message_generation
                {:chat {:id 100 :type "private"}
                 :draft_id 42}}]
    (is (= :ignored
           (telegram/process-update! {:event-sink (fn [_] nil)}
                                     {:allowlist {:allow-all? true}}
                                     {:active-tasks active-tasks}
                                     update)))
    (is (contains? @active-tasks 100))))

(deftest telegram-poll-respects-server-retry-after
  (let [error (ex-info "Flood control" {:status 429 :body {:parameters {:retry_after 15}}})]
    (is (= 15000 (transport/retry-delay-ms 1000 error)))
    (is (= 30000 (transport/retry-delay-ms 30000 error)))
    (is (= 4000 (transport/retry-delay-ms 4000 (ex-info "Offline" {}))))))

(deftest telegram-checkpoint-and-inbox-share-one-transaction
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        entry {:update_id 10 :partition "100" :update (update-for 10 100 7 "hello")}]
    (try
      (db/with-connection store
        #(db/execute-ddl! % "CREATE TRIGGER checkpoint_failure BEFORE INSERT ON channel_offsets
                             BEGIN SELECT raise(ABORT, 'checkpoint failed'); END"))
      (is (thrown-with-msg? java.sql.SQLException #"checkpoint failed"
                            (inbox/enqueue! store "telegram:99" [entry])))
      (is (nil? (sqlite/get-channel-inbox-update store "telegram:99" 10)))
      (is (nil? (sqlite/get-channel-offset store "telegram:99")))
      (finally
        (sqlite/close-store! store)
        (io/delete-file path true)))))

(deftest telegram-poll-advances-offset-past-failed-update
  ;; A poison update must not head-of-line-block the channel: it is preserved
  ;; as :failed in channel_inbox and the poller moves on to later updates.
  (let [path (temp-db-path)
        store (sqlite/create-store {:path path :evict-on-close? true})
        events (atom [])
        polls (atom [])
        attempts (atom 0)
        poison (update-for 41 100 7 "hi")
        follow-up (update-for 42 100 7 "hello again")
        system {:store store
                :config {:channel-adapters {:telegram {:enabled true
                                                       :bot-token "token"
                                                       :poll-timeout-seconds 0
                                                       :poll-limit 1
                                                       :allowlist {:allow-all? true}}}}
                :event-bus (system-events/create-event-bus)
                :event-sink #(swap! events conj %)}
        service (telegram/create-service
                 system
                 {:get-updates-fn (fn [{:keys [offset]}]
                                    (swap! polls conj offset)
                                    (cond
                                      (nil? offset) [poison]
                                      (= 42 offset) [follow-up]
                                      :else []))
                  :send-message-fn (fn [_ _] nil)
                  :send-message-draft-fn (fn [& _] nil)
                  :send-chat-action-fn (fn [& _] nil)
                  :async-chat? false})]
    (try
      (with-redefs [chat/run! (chat-stub
                               (fn [_ emit!]
                                 (if (= 1 (swap! attempts inc))
                                   (throw (ex-info "boom" {}))
                                   (do
                                     (emit! :message-end {:content "ok" :final? true})
                                     {:content "ok"}))))]
        (telegram/start! service)
        (is (eventually #(= "processed" (:status (sqlite/get-channel-inbox-update store "telegram:default" 42)))))
        (telegram/stop! service 1000))
      (is (= [nil 42 43] (take 3 @polls)))
      (is (= 2 @attempts))
      (is (= 43 (:next_offset (sqlite/get-channel-offset store "telegram:default"))))
      (is (= "failed" (:status (sqlite/get-channel-inbox-update store "telegram:default" 41))))
      (is (= "processed" (:status (sqlite/get-channel-inbox-update store "telegram:default" 42))))
      (finally
        (telegram/stop! service 1000)
        (sqlite/close-store! store)
        (io/delete-file path true)))))
