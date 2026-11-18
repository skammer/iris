(ns agent.system.lifecycle-test
  (:require [agent.api :as api]
            [agent.channels.core :as channels]
            [agent.chat :as chat]
            [agent.chat.turn :as turn]
            [agent.config :as config]
            [agent.cron.service :as cron]
            [agent.health :as health]
            [agent.logging :as logging]
            [agent.memory.idle :as idle]
            [agent.memory.magi-review :as review]
            [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.requests :as requests]
            [agent.runtime.trace :as trace]
            [agent.skills :as skills]
            [agent.system :as system]
            [agent.system.components :as components]
            [agent.system.resources :as resources]
            [agent.telemetry.observer :as observer]
            [clojure.test :refer [deftest is]]))

(defn- base-system []
  (let [ref (atom nil)
        system {:config config/default-config :config-path "test.edn"
                :system-ref ref :reload-state (atom {})
                :health-registry (health/create-registry)}]
    (reset! ref system)
    system))

(deftest rollback-is-reverse-and-preserves-original-error
  (let [order (atom []) error (ex-info "start failed" {})]
    (is (identical? error
          (try (resources/with-rollback
                (fn [own!]
                  (own! :store #(swap! order conj %))
                  (own! :worker #(do (swap! order conj %) (throw (Exception. "close failed"))))
                  (throw error)))
               (catch Exception e e))))
    (is (= [:worker :store] @order))
    (is (= 1 (count (.getSuppressed error))))))

(deftest startup-and-soft-reload-keep-the-same-dependency-contract
  (let [observer-events (atom [])
        cfg (-> (config/load-config nil)
                (assoc-in [:tools :wasm-bundles]
                          {:enabled? true :dev-roots ["export/homeassistant-wasm-skill"]
                           :enabled [] :settings {}}))]
    (with-redefs [config/load-config (constantly cfg)
                  components/create-observer
                  (fn [& _] (reify observer/IObserver
                              (record-event! [this _] (swap! observer-events conj this))
                              (record-metric! [_ _] nil)
                              (flush! [_] nil)
                              (observer-name [_] "audit")))]
      (let [initial (system/create-system)]
        (try
          (doseq [reload? [false true]
                  :let [_ (when reload? (system/reload! initial))
                        current (system/current-system initial)]]
            (is (= (:tool-registry current) ((:tool-registry-fn (:magi-service current)))))
            (is (some #{"homeassistant"} (map :name (skills/skill-catalog (:skills-registry current)))))
            (let [observed (atom [])]
              (with-redefs [sqlite/log-event! (fn [_ event] event)
                            trace/record-event! (fn [value _] (swap! observed conj value))]
                (reset! observer-events [])
                ((:event-sink current) {:event-type :test :entity-type :system})
                (is (= [(:observer current)] @observer-events))
                (is (= [(:trace current)] @observed)))))
          (is (identical? (:chat-service initial) (:chat-service (system/current-system initial))))
          (finally (system/close-system! (system/current-system initial))))))))

(deftest component-construction-closes-acquired-resources
  (doseq [fail-at [:telemetry :tools]]
    (let [closed (atom []) system (base-system)]
      (with-redefs [config/load-config (constantly config/default-config)
                    logging/start! (constantly nil)
                    components/create-store (constantly ::store)
                    sqlite/close-store! #(swap! closed conj %)
                    components/create-telemetry (fn [_] (if (= fail-at :telemetry)
                                                          (throw (Exception. "telemetry")) nil))
                    chat/create-service (constantly ::chat)
                    chat/stop! #(swap! closed conj %)
                    components/build-tool-registry (fn [& _] (throw (Exception. "tools")))]
        (is (thrown? Exception (components/create-system-components
                               nil (:system-ref system) (:reload-state system)
                               (:health-registry system) nil)))
        (is (= (if (= fail-at :telemetry) [::store] [::chat ::store]) @closed))))))

(deftest api-start-rolls-back-partially-started-edges
  (doseq [fail-at [:telegram :cron]]
    (let [closed (atom []) system (assoc (base-system) :telegram-service ::telegram
                                       :memory-idle-service ::idle :memory-magi-review-service ::review
                                       :cron-service ::cron)
          previous @(:system-ref system)]
      (with-redefs [api/start-server! (constantly ::api)
                    api/stop-server! #(swap! closed conj %)
                    channels/start-adapter! (fn [value] (if (= fail-at :telegram)
                                                         (throw (Exception. "telegram")) value))
                    channels/stop-adapter! #(swap! closed conj %)
                    idle/start! identity idle/stop! #(swap! closed conj %)
                    review/start! identity review/stop! #(swap! closed conj %)
                    cron/start! (fn [_] (throw (Exception. "cron")))
                    cron/stop! #(swap! closed conj %)]
        (is (thrown? Exception (system/start-api! system)))
        (is (= (if (= fail-at :telegram) [::telegram ::api]
                   [::cron ::review ::idle ::telegram ::api]) @closed))
        (is (identical? previous @(:system-ref system)))))))

(deftest full-reload-restores-old-runtime-on-start-failure
  (let [old (assoc (base-system) :store ::old-store :chat-service ::old-chat :api-server ::old-api)
        ref (:system-ref old)
        closed (atom [])]
    (reset! ref old)
    (with-redefs [components/create-system-components (fn [& _] (assoc old :store ::new-store
                                                                        :chat-service ::new-chat :api-server nil))
                  api/stop-server! #(swap! closed conj %)
                  chat/stop! #(swap! closed conj %)
                  sqlite/close-store! #(swap! closed conj %)
                  logging/start! (constantly nil)
                  system/start-api! (fn [s] (if (= ::new-store (:store s))
                                            (throw (Exception. "new start failed"))
                                            (assoc s :api-server ::restored-api)))]
      (is (thrown-with-msg? Exception #"new start failed" (#'system/full-reload-now! old {})))
      (is (= ::old-store (:store @ref)))
      (is (= ::old-chat (:chat-service @ref)))
      (is (= ::restored-api (:api-server @ref)))
      (is (= [::old-api ::new-chat ::new-store] @closed)))))

(deftest soft-reload-restores-services-without-stopping-chat
  (let [old (assoc (base-system) :cron-service ::old-cron :chat-service ::chat)
        ref (:system-ref old) calls (atom [])]
    (reset! ref old)
    (with-redefs [config/load-config (constantly config/default-config)
                  components/rebuild-runtime-components (fn [s _] (assoc s :cron-service ::new-cron))
                  logging/start! (constantly nil)
                  cron/running? (constantly true)
                  cron/stop! #(swap! calls conj [:stop %])
                  cron/start! (fn [service]
                                (swap! calls conj [:start service])
                                (when (= service ::new-cron) (throw (Exception. "cron startup"))))
                  chat/stop! (fn [_] (throw (AssertionError. "Chat must survive soft reload")))]
      (is (thrown-with-msg? Exception #"cron startup" (system/reload! old)))
      (is (identical? old @ref))
      (is (= :failed (:status @(:reload-state old))))
      (is (= [[:stop ::old-cron] [:start ::new-cron] [:stop ::new-cron] [:start ::old-cron]] @calls)))))

(deftest full-reload-waits-for-request-settlement-and-closes-live-generation
  (let [old (assoc (base-system) :store ::old-store :chat-service (chat/create-service))
        ref (:system-ref old)
        scheduled (promise) settling (promise) release (promise) reloaded (promise)
        closed (atom [])]
    (reset! ref old)
    (with-redefs [config/validate-effective-config (constantly {:status :valid})
                  components/create-system-components
                  (fn [& _]
                    (assoc old :store ::new-store :chat-service (chat/create-service)
                           :event-sink #(deliver reloaded %)))
                  sqlite/close-store! #(swap! closed conj %)
                  turn/run-turn! (fn [sys _]
                                   (deliver scheduled (system/reload! sys {:mode :full}))
                                   {:content "reload accepted"})]
      (try
        (let [request (chat/submit-turn! old {:session-id "session"
                                              :settle! (fn [_] (deliver settling true) @release)})]
          (is (= :scheduled (:status (deref scheduled 3000 nil))))
          (is (true? (deref settling 3000 false)))
          (is (= :chat-draining
                 (try (chat/submit-turn! old {:session-id "other"})
                      (catch Exception error (:type (ex-data error))))))
          (is (= :reload-in-progress
                 (try (system/reload! old)
                      (catch Exception error (:type (ex-data error))))))
          (is (= ::old-store (:store @ref)))
          (is (empty? @closed))
          (deliver release true)
          (is (= "reload accepted" (get-in (deref request 3000 nil) [:result :content])))
          (is (= :system.config.reloaded (:event-type (deref reloaded 3000 nil))))
          (is (= ::new-store (:store @ref)))
          (is (= [::old-store] @closed))
          (system/close-system! old)
          (system/close-system! old)
          (is (nil? @ref))
          (is (= [::old-store ::new-store] @closed)))
        (finally
          (deliver release true)
          (system/close-system! old))))))

(deftest full-reload-drain-timeout-resumes-admission
  (let [closed (atom []) failed (promise) entered (promise) release (promise)
        old (assoc (base-system) :store ::old-store :chat-service (chat/create-service))]
    (reset! (:system-ref old) old)
    (with-redefs [config/validate-effective-config (constantly {:status :valid})
                  components/create-system-components (fn [& _] (throw (AssertionError. "Reload requires a drained service")))
                  sqlite/close-store! #(swap! closed conj %)
                  logging/log-error! (fn [event _ _]
                                       (when (= :agent.system.lifecycle/full-reload-failed event)
                                         (deliver failed true)))
                  turn/run-turn! (fn [_ {:keys [request-id]}]
                                   (when (= "blocked" request-id)
                                     (deliver entered true)
                                     @release)
                                   {:content request-id})]
      (try
        (let [request (chat/submit-turn! old {:session-id "session" :request-id "blocked"})]
          (is (true? (deref entered 3000 false)))
          (is (= :scheduled (:status (system/reload! old {:mode :full :drain-timeout-ms 30}))))
          (is (true? (deref failed 3000 false)))
          (is (= :failed (:status @(:reload-state old))))
          (is (identical? old (system/current-system old)))
          (is (empty? @closed))
          (is (= "new" (:content (chat/run! old {:session-id "other" :request-id "new"}))))
          (deliver release true)
          (is (= "blocked" (get-in (deref request 3000 nil) [:result :content]))))
        (finally
          (deliver release true)
          (system/close-system! old))))))

(deftest soft-reload-closes-current-adapter-on-shutdown
  (let [old (assoc (base-system) :telegram-service ::old-telegram)
        closed (atom [])]
    (reset! (:system-ref old) old)
    (with-redefs [config/load-config (constantly (assoc-in config/default-config [:channel-adapters :telegram] {:enabled true}))
                  components/rebuild-runtime-components #(assoc %1 :config %2)
                  components/attach-telegram-service #(assoc % :telegram-service ::new-telegram)
                  channels/adapter-health-check (constantly {:running true})
                  channels/start-adapter! identity
                  channels/stop-adapter! #(swap! closed conj %)
                  logging/start! (constantly nil)]
      (let [old (assoc old :event-sink identity)]
        (reset! (:system-ref old) old)
        (is (= :reloaded (:status (system/reload! old))))
        (system/close-system! old)
        (system/close-system! old)
        (is (= [::old-telegram ::new-telegram] @closed))))))

(deftest duplicate-durable-admission-reuses-live-and-settled-outcome
  (let [database (java.io.File/createTempFile "iris-request" ".db")
        store (sqlite/create-store {:path (.getAbsolutePath database)})
        runtime (assoc (base-system) :store store :chat-service (chat/create-service))
        session (:id (sqlite/create-session! store "dedupe"))
        entered (promise) release (promise) runs (atom 0)
        opts {:session-id session :request-id "same-request"
              :messages [{:role "user" :content "once"}]}]
    (reset! (:system-ref runtime) runtime)
    (with-redefs [turn/run-turn! (fn [_ run-opts]
                                  (swap! runs inc)
                                  (deliver entered (get-in run-opts [:context :request-attempt-id]))
                                  @release
                                  {:content "answer" :stop-reason :completed})]
      (try
        (let [first-turn (chat/submit-turn! runtime opts)]
          (is (string? (deref entered 3000 nil)))
          (is (identical? first-turn (chat/submit-turn! runtime opts)))
          (is (= :request-id-conflict
                 (try (chat/submit-turn! runtime (assoc-in opts [:messages 0 :content] "changed"))
                      (catch Exception error (:type (ex-data error))))))
          (is (= :active (:phase (requests/get-request store "same-request"))))
          (deliver release true)
          (is (= "answer" (get-in (deref first-turn 3000 nil) [:result :content])))
          (is (= :completed (:phase (requests/get-request store "same-request"))))
          (is (= :completed (:stop-reason (chat/run! runtime opts))))
          (is (= 1 @runs)))
        (finally
          (deliver release true)
          (system/close-system! runtime)
          (.delete database))))))

(deftest steering-joins-the-active-turn-and-preserves-ordinary-fifo
  (let [database (java.io.File/createTempFile "iris-steering" ".db")
        store (sqlite/create-store {:path (.getAbsolutePath database)})
        runtime (assoc (base-system) :store store :chat-service (chat/create-service))
        session (:id (sqlite/create-session! store "steering"))
        entered (promise) boundary (promise) injected (promise) finish (promise)
        started (atom [])
        opts (fn [id text] {:session-id session :request-id id :messages [{:role "user" :content text}]})]
    (reset! (:system-ref runtime) runtime)
    (with-redefs [turn/run-turn! (fn [_ {:keys [request-id take-steering!]}]
                                  (swap! started conj request-id)
                                  (when (= "active" request-id)
                                    (deliver entered true)
                                    @boundary
                                    (deliver injected (take-steering!))
                                    @finish)
                                  {:content request-id :stop-reason :completed})]
      (try
        (let [active (chat/submit-turn! runtime (opts "active" "initial"))]
          (is (true? (deref entered 3000 false)))
          (let [ordinary (chat/submit-turn! runtime (opts "fifo-1" "ordinary"))
                steer-opts (assoc (opts "steer-1" "steering input") :steer? true)
                steer (chat/submit-turn! runtime steer-opts)
                trailing (chat/submit-turn! runtime (opts "fifo-2" "trailing"))]
            (is (identical? steer (chat/submit-turn! runtime steer-opts)))
            (is (= :steering-scope-conflict
                   (try (chat/submit-turn! runtime (assoc steer-opts :request-id "other" :permission-profile :cron))
                        (catch Exception error (:type (ex-data error))))))
            (deliver boundary true)
            (is (= "steering input" (get-in (deref injected 3000 nil) [0 :content 0 :text])))
            (is (= :steered (get-in (deref steer 3000 nil) [:result :stop-reason])))
            (is (= "active" (get-in (requests/get-request store "steer-1") [:result :steered-into])))
            (is (= "active" (:active-request-id (chat/session-state runtime session))))
            (is (= ["active"] @started))
            (is (= [{:request-id "steer-1" :steered-into "active"}]
                   (mapv #(select-keys (:metadata %) [:request-id :steered-into])
                         (sqlite/current-llm-context store session))))
            (deliver finish true)
            (is (= ["active" "fifo-1" "fifo-2"]
                   (mapv #(get-in (deref % 3000 nil) [:result :content]) [active ordinary trailing])))
            (is (= ["active" "fifo-1" "fifo-2"] @started))))
        (finally
          (deliver boundary true)
          (deliver finish true)
          (system/close-system! runtime)
          (.delete database))))))
