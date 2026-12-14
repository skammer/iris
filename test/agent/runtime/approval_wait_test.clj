(ns agent.runtime.approval-wait-test
  (:require
   [agent.mcp.result :as mcp-result]
   [agent.persistence.sqlite :as sqlite]
   [agent.persistence.sqlite.common :as db]
   [agent.persistence.sqlite.effects :as effects]
   [agent.persistence.sqlite.requests :as requests]
   [agent.runtime.approval-wait :as waits]
   [agent.tools.approvals :as approvals]
   [agent.tools.core :as tools]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]))

(defn- with-db [f]
  (let [file (java.io.File/createTempFile "iris-approval-wait-" ".db")
        path (.getAbsolutePath file)]
    (try
      (f path)
      (finally (io/delete-file file true)))))

(defn- fixture-system [store f]
  {:store store
   :config {:tools {:permissions {:chat #{:filesystem-write}}}}
   :tool-registry (tools/register-tool
                   (tools/create-registry {:approval-check (approvals/create-policy-hook {:store store})})
                   (tools/create-tool
                    {:description (tools/create-tool-description :write "Write a reviewed fixture"
                                                                 :input-schema [:map {:closed true} [:value :string]]
                                                                 :required-permissions #{:filesystem-write}
                                                                 :operation :act :sensitive true)
                     :execute-fn (fn [input _] (f input))}))})

(defn- parked-call [session-id]
  {:session-id session-id :request-id "req-1" :step 2 :tool-call-id "call-1"
   :tool-name :write :input {:value "reviewed" :purpose "verify fixture"}
   :scope {:permission-profile :chat :permissions #{:filesystem-write}
           :allowed-tools #{:write} :telegram-chat-id 1234}})

(defn- mcp-system [store contract execute]
  {:store store
   :config {:tools {:permissions {:chat #{:mcp-call}}}}
   :tool-registry
   (tools/register-tool
    (tools/create-registry {:approval-check (approvals/create-policy-hook {:store store})})
    (tools/create-tool
     {:description (assoc (tools/create-tool-description
                          :remote_mutate "Change an external fixture" :source :mcp
                          :source-details {:bundles #{:coding}} :operation :act
                          :sensitive true :required-permissions #{:mcp-call}
                          :input-schema [:map-of :any :any])
                          :mcp-contract contract)
      :coerce-fn identity
      :execute-fn execute}))})

(defn- mcp-call [session-id]
  (-> (parked-call session-id)
      (assoc :tool-name :remote_mutate :mcp-contract "original-target"
             :input {:config/path nil :purpose "required argument"})
      (assoc :scope {:permission-profile :chat :permissions #{:mcp-call} :tool-bundle :coding
                     :allowed-tools #{:remote_mutate}})))

(defn- checkpoint! [store session-id]
  (sqlite/append-message! store session-id "assistant" "Tool approval required."
                          {:metadata {:request-id "req-1" :request-terminal :approval-required}})
  (waits/checkpoint! store session-id "req-1"))

(defn- error-type [f]
  (try (f) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest chat-approval-is-parked-before-advisory-review
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            session-id (:id (sqlite/create-session! store "advisory"))
            system (fixture-system store (fn [_] (throw (AssertionError. "Not approved"))))
            call (parked-call session-id)
            reviews (atom 0)]
        (try
          (is (= :approval-required
                 (error-type #(tools/execute-tool (:tool-registry system) :write (:input call)
                                                  {:session-id session-id :user session-id
                                                   :permissions #{:filesystem-write}}))))
          (is (empty? (sqlite/list-tool-approvals store {:limit 10})))
          (with-redefs [approvals/review-with-magi!
                        (fn [_ approval _ _ _]
                          (swap! reviews inc)
                          (is (= :waiting (:phase (waits/public-state store (:id approval)))))
                          (assoc approval :magi-review {:decision :yes :reason "Advisory only"}))]
            (let [approval (waits/park! system call)]
              (is (= :yes (get-in approval [:magi-review :decision])))
              (is (= "pending" (:status approval)))
              (is (= (:id approval) (:id (waits/park! system call))))
              (is (= 1 @reviews))))
          (finally (sqlite/close-store! store)))))))

(deftest approval-resumes-once-after-reopen
  (with-db
    (fn [path]
      (let [calls (atom 0)
            execute #(do (swap! calls inc) {:value (:value %)})
            {:keys [approval-id session-id]}
            (let [store (sqlite/create-store {:path path})]
              (try
                (let [session (:id (sqlite/create-session! store "parked"))
                      system (fixture-system store execute)
                      call (parked-call session)
                      approval (waits/park! system call)]
                  (is (= (:id approval) (:id (waits/park! system call))))
                  (is (= (:id approval) (:id (waits/park! system (assoc-in call [:input :purpose] "same effect")))))
                  (is (= :approval-invalid (error-type #(waits/park! system (assoc-in call [:input :value] "different")))))
                  (is (= :waiting (:phase (waits/public-state store (:id approval)))))
                  (is (= :approval-forbidden (error-type #(waits/assert-telegram-scope! store (:id approval) 9999))))
                  (waits/assert-telegram-scope! store (:id approval) 1234)
                  (checkpoint! store session)
                  {:approval-id (:id approval) :session-id session})
                (finally (sqlite/close-store! store))))
            store (sqlite/create-store {:path path})
            system (assoc-in (fixture-system store execute) [:tool-registry :authority] {:owner 1234})]
        (try
          (approvals/approve! store approval-id "operator" "reviewed")
          (is (= :approval-invalid
                 (error-type #(approvals/resolve-approved-request store approval-id))))
          (is (= :approval-invalid
                 (error-type #(waits/resume! system approval-id {:tool-name :write :input {:value "different"}}))))
          (let [go (promise)
                invoke #(future @go (error-type (fn [] (waits/resume! system approval-id))))
                a (invoke)
                b (invoke)]
            (deliver go true)
            (let [outcomes [@a @b]]
              (is (= 1 (count (filter map? outcomes))))
              (is (= 1 (count (filter #{:claim-conflict} outcomes))))))
          (is (= 1 @calls))
          (is (= :succeeded (:phase (waits/public-state store approval-id))))
          (is (= "succeeded" (:phase (first (effects/list-for-request store session-id "req-1")))))
          (is (= :claim-conflict (error-type #(waits/resume! system approval-id))))
          (finally (sqlite/close-store! store)))))))

(deftest live-policy-and-selected-branch-are-rechecked
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            calls (atom 0)
            session-id (:id (sqlite/create-session! store "revoke"))
            system (fixture-system store #(swap! calls + (count %)))
            approval-id (:id (waits/park! system (parked-call session-id)))]
        (try
          (checkpoint! store session-id)
          (approvals/approve! store approval-id "operator" nil)
          (is (= :permission-denied
                 (error-type #(waits/resume! (assoc-in system [:config :tools :permissions :chat] #{})
                                             approval-id))))
          (is (= :tool-blocked
                 (error-type #(waits/resume! (assoc-in system [:config :tools :profiles :chat :allowed-tools] [])
                                             approval-id))))
          (is (= :waiting (:phase (waits/public-state store approval-id))))
          (sqlite/append-message! store session-id "user" "different branch")
          (is (= :claim-conflict (error-type #(waits/resume! system approval-id))))
          (is (zero? @calls))
          (finally (sqlite/close-store! store)))))))

(deftest approved-effect-cannot-replay-an-unknown-outcome
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            calls (atom 0)
            session-id (:id (sqlite/create-session! store "unknown"))
            system (fixture-system store
                                   (fn [_]
                                     (swap! calls inc)
                                     (throw (RuntimeException. "response lost"))))
            approval-id (:id (waits/park! system (parked-call session-id)))]
        (try
          (checkpoint! store session-id)
          (approvals/approve! store approval-id "operator" nil)
          (is (thrown-with-msg? RuntimeException #"response lost" (waits/resume! system approval-id)))
          (is (= :unknown (:phase (waits/public-state store approval-id))))
          (is (= :claim-conflict (error-type #(waits/resume! system approval-id))))
          (is (= 1 @calls))
          (finally (sqlite/close-store! store)))))))

(deftest mcp-checkpoint-binds-the-exact-input-target-and-bundle
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            calls (atom [])
            session-id (:id (sqlite/create-session! store "remote checkpoint"))
            execute (fn [input context]
                      (swap! calls conj [input (keyword (:tool-bundle context))])
                      (mcp-result/wrap {:content [{:type "text" :text "finished"}]}))
            system (mcp-system store "original-target" execute)
            changed (mcp-system store "different-target" execute)
            call (mcp-call session-id)]
        (try
          (is (= :approval-invalid (error-type #(waits/park! changed call))))
          (let [approval-id (:id (waits/park! system call))]
            (checkpoint! store session-id)
            (approvals/approve! store approval-id "operator" nil)
            (is (= :approval-invalid (error-type #(waits/resume! changed approval-id))))
            (doseq [input [(assoc (:input call) :purpose "different")
                           (dissoc (:input call) :config/path)
                           {:path nil :purpose "required argument"}]]
              (is (= :approval-invalid (error-type #(waits/resume! system approval-id {:input input})))))
            (is (empty? @calls))
            (is (= :succeeded (get-in (waits/resume! system approval-id) [:execution :phase])))
            (is (= [[(:input call) :coding]] @calls)))
          (finally (sqlite/close-store! store)))))))

(deftest post-dispatch-mcp-failure-settles-as-unknown
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            session-id (:id (sqlite/create-session! store "uncertain remote checkpoint"))
            system (mcp-system store "original-target"
                               (fn [_ _]
                                 (throw (tools/tool-error :mcp-invalid-response "Result was invalid"
                                                          {:effect-outcome :unknown}))))
            approval-id (:id (waits/park! system (mcp-call session-id)))]
        (try
          (checkpoint! store session-id)
          (approvals/approve! store approval-id "operator" nil)
          (is (= :mcp-invalid-response (error-type #(waits/resume! system approval-id))))
          (is (= :unknown (:phase (waits/public-state store approval-id))))
          (is (= "unknown" (:phase (first (effects/list-for-request store session-id "req-1")))))
          (is (= :claim-conflict (error-type #(waits/resume! system approval-id))))
          (finally (sqlite/close-store! store)))))))

(deftest expiry-is-rechecked-before-claim
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            session-id (:id (sqlite/create-session! store "expiry"))
            system (fixture-system store (fn [_] (throw (AssertionError. "must not execute"))))
            approval-id (:id (waits/park! system (parked-call session-id)))]
        (try
          (checkpoint! store session-id)
          (approvals/approve! store approval-id "operator" nil)
          (db/with-connection store #(db/execute! % ["UPDATE tool_approvals SET expires_at = ? WHERE id = ?"
                                                    "2000-01-01T00:00:00Z" approval-id]))
          (is (= :approval-expired (error-type #(waits/resume! system approval-id))))
          (is (= :waiting (:phase (waits/public-state store approval-id))))
          (finally (sqlite/close-store! store)))))))

(deftest deleting-a-session-does-not-promote-a-parked-approval-to-standalone
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            session-id (:id (sqlite/create-session! store "delete checkpoint"))
            system (fixture-system store (fn [_] (throw (AssertionError. "must not execute"))))
            approval-id (:id (waits/park! system (parked-call session-id)))]
        (try
          (checkpoint! store session-id)
          (approvals/approve! store approval-id "operator" nil)
          (db/with-connection store #(db/execute! % ["DELETE FROM sessions WHERE id = ?" session-id]))
          (is (= :claim-conflict (error-type #(waits/resume! system approval-id))))
          (is (= :approval-invalid (error-type #(approvals/resolve-approved-request store approval-id))))
          (finally (sqlite/close-store! store)))))))

(deftest cancelled-request-cannot-resume-a-persisted-gate
  (with-db
    (fn [path]
      (let [store (sqlite/create-store {:path path})
            session-id (:id (sqlite/create-session! store "cancelled checkpoint"))
            system (fixture-system store (fn [_] (throw (AssertionError. "must not execute"))))
            owner (requests/new-owner)]
        (try
          (requests/admit! store owner session-id "req-1" "fixture-hash")
          (requests/activate! store owner session-id "req-1")
          (let [approval-id (:id (waits/park! system (parked-call session-id)))]
            (checkpoint! store session-id)
            (requests/settle! store owner "req-1" {:result {:cancelled? true}})
            (approvals/approve! store approval-id "operator" nil)
            (is (= :claim-conflict (error-type #(waits/resume! system approval-id)))))
          (finally (sqlite/close-store! store)))))))
