(ns agent.persistence.sqlite.invocations
  "Versioned, redacted invocation contracts recorded before provider execution."
  (:require [agent.persistence.sqlite.common :as common]
            [agent.persistence.sqlite.requests :as requests]
            [agent.security :as security]
            [clojure.java.io :as io]
            [hugsql.core :as hugsql]))

(declare append-invocation-sqlvec list-invocations-sqlvec list-wait-phases-sqlvec)
(hugsql/def-sqlvec-fns "agent/persistence/sqlite/invocations.sql")

(def contract-version 1)

(defn- label [value]
  (when-let [text (cond
                    (keyword? value) (subs (str value) 1)
                    (symbol? value) (str value)
                    (string? value) value)]
    (if (re-matches #"[A-Za-z0-9_./:+@-]{1,200}" text)
      text
      (str "sha256:" (security/sha256-hex text)))))

(defn- labels [values]
  (->> values (keep label) distinct sort vec))

(defn- tool-label [value]
  (label (if (map? value) (:name value) value)))

(defn- workspace-identity [workspace-root]
  (let [file (io/file (or workspace-root (System/getProperty "user.dir")))]
    (str "sha256:" (security/sha256-hex (.getCanonicalPath file)))))

(defn- tool-contract [tool]
  (when-let [tool-name (tool-label tool)]
    (cond-> {:name tool-name}
      (map? tool) (assoc :operation (label (:operation tool))
                         :permissions (labels (:required-permissions tool))))))

(defn- edit-facts [edit]
  ;; A null slot is a working note. Never record its text in a contract.
  (cond-> (into {} (filter (comp integer? val))
                (select-keys edit [:revision :tokens-before :tokens-after :saved-tokens]))
    (= :stale (:status edit)) (assoc :status "stale")
    (:order edit)
    (assoc :order (mapv #(when (pos-int? %) %) (:order edit))
           :removed (mapv (fn [{:keys [ref role tools tokens]}]
                            {:ref (when (pos-int? ref) ref) :role (label role)
                             :tools (labels tools) :tokens (when (nat-int? tokens) tokens)})
                          (:removed edit)))))

(defn- facts [{:keys [permission-profile permissions allowed-actions tools discoverable-tools provider provider-type edit
                      model workspace-root prompt-revision tool-bundle profile-revision composition packing decisions]}]
  (cond-> {:permission-profile (label permission-profile)
   :profile-revision (label profile-revision)
   :permissions (labels permissions)
   :allowed-actions (into (sorted-map)
                          (keep (fn [[tool actions]] (when-let [tool-name (label tool)] [tool-name (labels actions)])))
                          allowed-actions)
   :tools (into [] (keep tool-contract) tools)
   :discoverable-tools (->> discoverable-tools (keep tool-label) distinct sort vec)
   :tool-bundle (label tool-bundle)
   :provider (label provider)
   :provider-type (label provider-type)
   :model (label model)
   :workspace-id (workspace-identity workspace-root)
   :prompt-revision prompt-revision}
    edit (assoc :edit (edit-facts edit))
    composition
    (assoc :composition (mapv (fn [{:keys [role source scope revision tokens]}]
                                {:role (label role) :source (label source) :scope (label scope)
                                 :revision (label revision) :tokens (when (number? tokens) tokens)}) composition)
           :decisions (mapv label decisions)
           :packing (into {} (filter (comp number? val))
                          (select-keys packing [:tokens-before :tokens-after :budget :max-output-tokens :context-window])))))

(defn- row->invocation [row]
  {:id (:id row) :request-id (:request_id row) :attempt-id (:attempt_id row)
   :step (:step row) :phase (keyword (:phase row)) :contract-version (:contract_version row)
   :contract (common/parse-json-string (:contract_json row)) :recorded-at (:recorded_at row)})

(defn record!
  "Append a snapshot for an owned phase. Detached invocations have no journal attempt."
  [store {:keys [session-id request-id attempt-id phase step prompt-revision] :or {phase :model step 0} :as input}]
  (when (and (requests/durable-store? store) attempt-id)
    (let [failure {:type :chat-persistence-failed :operation :record-invocation :request-id request-id}]
      (when-not (and (integer? step) (<= 0 step) (string? prompt-revision)
                     (re-matches #"[0-9a-f]{64}" prompt-revision))
        (throw (ex-info "Invocation requires a non-negative step and a SHA-256 prompt revision" failure)))
      (or (try
            (common/with-connection
             store
             #(common/select-one
               % (append-invocation-sqlvec {:session_id session-id :request_id request-id :attempt_id attempt-id
                                            :phase (label phase) :step step :contract_version contract-version
                                            :contract_json (common/json-string (facts input)) :recorded_at (common/now-str)})
               row->invocation))
            (catch Exception error
              (throw (ex-info "Could not persist the invocation contract"
                              (assoc failure :cause-class (.getSimpleName (class error)))))))
          (throw (ex-info "Invocation attempt no longer owns this request" failure))))))

(defn page [store session-id request-id {:keys [after limit]}]
  (let [limit (common/bounded-limit limit 30 100)
        rows (common/with-connection
              store
              #(common/select-many % (list-invocations-sqlvec {:session_id session-id :request_id request-id
                                                               :after (or after 0) :limit (inc limit)}) row->invocation))
        records (vec (take limit rows))]
    (cond-> {:invocations records}
      (> (count rows) limit) (assoc :next-after (:id (peek records))))))

(defn wait-phases [store session-id request-id]
  (let [rows (common/with-connection
              store
              #(common/select-many % (list-wait-phases-sqlvec {:session_id session-id :request_id request-id}) identity))]
    (cond-> {:approval-waits
             (mapv (fn [{:keys [approval_id phase step decision error_type created_at claimed_at settled_at] :as row}]
                     (let [interrupted? (and (= "claimed" phase) (requests/process-owner-dead? row))]
                       {:approval-id approval_id :step step :decision (keyword decision)
                        :phase (if interrupted? :unknown (keyword phase))
                        :error-type (if interrupted? :process-interrupted (some-> error_type keyword))
                        :created-at created_at :claimed-at claimed_at :settled-at settled_at}))
                   (take 100 rows))}
      (> (count rows) 100) (assoc :approval-waits-truncated? true))))
