(ns agent.runtime.effect-recovery-test
  (:require [agent.persistence.sqlite :as sqlite]
            [agent.persistence.sqlite.effects :as effects]
            [agent.persistence.sqlite.requests :as requests]
            [agent.runtime.effect-recovery :as recovery]
            [agent.tools.common.http :as http-tool]
            [agent.tools.core :as tools]
            [clj-http.client :as http]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]])
  (:import (java.io IOException)
           (java.net InetAddress)))

(defn- with-interrupted-effect [tool input f]
  (let [file (java.io.File/createTempFile "iris-recovery-" ".sqlite")
        opts {:path (.getPath file)}
        store (sqlite/create-store opts)
        owner (requests/new-owner)
        session-id (:id (sqlite/create-session! store "Effect recovery"))
        request-id "effect-test"
        tool-name (:name (tools/describe tool))
        registry (tools/register-tool (tools/create-registry) tool)
        permissions (:required-permissions (tools/describe tool))
        config {:tools {:permissions {:chat permissions :api permissions}}}]
    (try
      (requests/admit! store owner session-id request-id "test-input")
      (let [attempt (requests/activate! store owner session-id request-id)
            execution {:session-id session-id :request-id request-id :request-attempt-id attempt
                       :tool-step 0 :tool-call-id "first" :permission-profile :chat
                       :permissions permissions :tool-bundle :coding}
            started (try (tools/execute-tool registry tool-name input
                                             (assoc execution :record-tool-intent!
                                                    #(effects/start! store execution %1 %2)))
                         (catch IOException error error))]
        (is (instance? IOException started)))
      (sqlite/close-store! store)
      (let [reopened (sqlite/create-store opts)]
        (try
          (with-redefs [requests/process-owner-dead? (constantly true)]
            (requests/reconcile! reopened))
          (let [system {:store reopened :config config :tool-registry registry}
                effect (first (recovery/list-effects system session-id request-id))]
            (is (= "unknown" (:phase effect)))
            (f system session-id request-id effect permissions))
          (finally (sqlite/close-store! reopened))))
      (finally
        (sqlite/close-store! store)
        (io/delete-file file true)))))

(deftest opted-in-https-reuses-the-initial-idempotency-key-after-reopen
  (let [url "https://example.test/widgets"
        tool (http-tool/create-http-tool {:replay-routes [{:url url :method :post
                                                          :contract "widgets-v1" :window-seconds 3600}]
                                          :resolve-host-fn (constantly [(InetAddress/getByName "198.51.100.25")])})
        wire (atom [])]
    (with-redefs [http/request (fn [opts]
                                 (swap! wire conj opts)
                                 (if (= 1 (count @wire))
                                   (throw (IOException. "Process lost response"))
                                   {:status 200 :headers {} :body "already accepted"}))]
      (with-interrupted-effect tool {:url url :method :post :body {:name "sample"}}
        (fn [system session-id request-id {:keys [effect_key strategy]} permissions]
          (is (= "idempotent" strategy))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Insufficient permissions"
                                (recovery/recover! system session-id request-id effect_key #{})))
          (is (= :ok (:status (recovery/recover! system session-id request-id effect_key permissions))))
          (is (= [effect_key effect_key] (mapv #(get-in % [:headers "Idempotency-Key"]) @wire)))
          (is (= 1 (:attempts (first (recovery/list-effects system session-id request-id)))))
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not currently safe"
                                (recovery/recover! system session-id request-id effect_key permissions))))))))

(deftest resumable-adapter-looks-up-the-checkpoint-without-starting-again
  (let [starts (atom 0)
        replay-bundle (atom nil)
        tool (tools/create-tool
              {:description (tools/create-tool-description :remote-job "Synthetic remote job"
                                                           :input-schema [:map] :operation :act)
               :recovery-fn (constantly {:strategy :resume :contract "job/v1"})
               :execute-fn (fn [_ context]
                             (swap! starts inc)
                             ((:checkpoint-tool-effect! context) {:job "provider-job"})
                             (throw (IOException. "Connection interrupted")))
               :resume-fn (fn [handle context]
                            (reset! replay-bundle (keyword (:tool-bundle context)))
                            (:job handle))})]
    (with-interrupted-effect tool {}
      (fn [system session-id request-id {:keys [effect_key strategy]} permissions]
        (is (= "resume" strategy))
        (is (= "provider-job" (:result (recovery/recover! system session-id request-id effect_key permissions))))
        (is (= :coding @replay-bundle))
        (is (= 1 @starts))))))

(deftest undeclared-side-effect-stays-ambiguous
  (let [tool (tools/create-tool
              {:description (tools/create-tool-description :mutation "Synthetic side effect"
                                                           :input-schema [:map] :operation :act)
               :execute-fn (fn [_ _] (throw (IOException. "Response lost")))})]
    (with-interrupted-effect tool {}
      (fn [system session-id request-id effect permissions]
        (is (nil? (:effect_key effect)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no recovery contract"
                              (recovery/recover! system session-id request-id "missing" permissions)))))))
