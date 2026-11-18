(ns agent.tools.common.tool-results
  "Durable, session-scoped recovery for tool output removed from model context."
  (:require [agent.mcp.result :as mcp-result]
            [agent.persistence.sqlite.common :as db]
            [agent.runtime.messages :as messages]
            [agent.tools.core :as tools]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io BufferedOutputStream DataOutputStream OutputStream OutputStreamWriter RandomAccessFile)
           (java.nio.channels FileChannel)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption OpenOption StandardCopyOption StandardOpenOption)
           (java.nio.file.attribute FileAttribute)
           (java.security DigestOutputStream MessageDigest)
           (java.time Instant)
           (java.util HexFormat UUID)))

(def ^:private result-id-pattern #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
(def ^:private result-file-pattern #"([0-9a-f-]{36})\.(result|edn)")
(def ^:private no-follow (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))
(def ^:private attrs (make-array FileAttribute 0))
(def ^:private local-lock (Object.))

(def default-policy
  {:max-artifact-bytes (* 80 1024 1024)
   :max-session-bytes (* 512 1024 1024)
   :max-total-bytes (* 4 1024 1024 1024)
   :orphan-retention-days 30})

(defn storage-policy [system]
  (merge default-policy (get-in system [:config :tools :result-storage])))

(defn- result-file [data-dir result-id extension]
  (when-not (and (string? result-id)
                 (re-matches result-id-pattern result-id))
    (throw (tools/validation-error "Invalid result_id" {})))
  (io/file data-dir "tool-results" (str result-id extension)))

(defn- with-storage-lock [data-dir f]
  (let [dir (.toPath (io/file data-dir "tool-results"))]
    (Files/createDirectories dir attrs)
    (locking local-lock
      (with-open [channel (FileChannel/open (.resolve dir ".lock")
                                            (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE
                                                                    LinkOption/NOFOLLOW_LINKS]))
                  _lock (.lock channel)]
        (f dir)))))

(defn- stored-owner [file extension]
  (try
    (if (= "result" extension)
      (with-open [reader (RandomAccessFile. ^java.io.File file "r")]
        (.readUTF reader))
      (with-open [reader (io/reader file :encoding "UTF-8")]
        (let [buffer (char-array 2048)
              n (.read ^java.io.Reader reader buffer)]
          (when (pos? n)
            (second (re-find #":session-id\s+\"([^\"]+)\"" (String. buffer 0 n)))))))
    (catch java.io.IOException _ nil)))

(defn- artifact-entry [^java.nio.file.Path path]
  (let [file (.toFile path)
        filename (.getName file)
        [_ id ext] (re-matches result-file-pattern filename)
        pending? (boolean (re-matches #"\.pending-[0-9]+\.(result|meta\.edn)" filename))]
    (when (and (or pending? (and id (re-matches result-id-pattern id)))
               (Files/isRegularFile path no-follow))
      {:id (or id filename) :file file :pending? pending?
       :owner (stored-owner file (if (str/ends-with? filename ".result") "result" ext))
       :bytes (.length file) :modified (.lastModified file)})))

(defn- with-artifacts [dir f]
  (with-open [paths (Files/list dir)]
    (f (eduction (keep artifact-entry) (iterator-seq (.iterator paths))))))

(defn- quota! [policy session-id existing]
  (let [{:keys [max-artifact-bytes max-session-bytes max-total-bytes]} policy
        [total owned] (reduce (fn [[total owned] {:keys [owner bytes]}]
                                [(+ total bytes) (if (= owner session-id) (+ owned bytes) owned)])
                              [0 0] existing)
        budget (min max-artifact-bytes (- max-session-bytes owned) (- max-total-bytes total))]
    (when-not (pos? budget)
      (throw (tools/tool-error :artifact-quota-exceeded "Tool result storage quota exhausted" {})))
    budget))

(defn- bounded-output [^OutputStream output budget]
  (let [written (volatile! 0)
        charge! (fn [n]
                  (when (> (vswap! written + n) budget)
                    (throw (tools/tool-error :artifact-quota-exceeded "Tool result exceeds its storage quota" {}))))]
    (proxy [OutputStream] []
      (write
        ([value]
         (if (number? value)
           (do (charge! 1) (.write output (int value)))
           (do (charge! (alength ^bytes value)) (.write output ^bytes value))))
        ([bytes offset length]
         (charge! length)
         (.write output ^bytes bytes (int offset) (int length))))
      (flush [] (.flush output))
      (close [] (.close output)))))

(defn save!
  "Publish a session-owned result only after the writer has finished. New
   artifacts use seekable UTF-16 so legacy character cursors remain valid."
  ([data-dir session-id write-content!]
   (save! data-dir session-id default-policy {} write-content!))
  ([data-dir session-id policy metadata write-content!]
   (with-storage-lock
    data-dir
    (fn [dir]
      (let [id (str (UUID/randomUUID))
            target (.toPath (result-file data-dir id ".result"))
            metadata-target (.toPath (result-file data-dir id ".meta.edn"))
            budget (with-artifacts dir #(quota! policy session-id %))
            tmp (Files/createTempFile dir ".pending-" ".result" attrs)
            digest (MessageDigest/getInstance "SHA-256")
            capture (volatile! nil)
            atomic (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE])]
        (try
          (with-open [bytes (DataOutputStream.
                             (BufferedOutputStream.
                              (DigestOutputStream. (bounded-output (io/output-stream (.toFile tmp)) budget) digest)))]
            (.writeUTF bytes session-id)
            (with-open [writer (OutputStreamWriter. bytes StandardCharsets/UTF_16BE)]
              (vreset! capture (write-content! writer))))
          (let [manifest (Files/createTempFile dir ".pending-" ".meta.edn" attrs)]
            (try
              (spit (.toFile manifest)
                    (pr-str (cond-> (merge (select-keys metadata [:request-id :tool-call-id :tool-name])
                                           {:id id :session-id session-id :bytes (Files/size tmp)
                                            :sha256 (.formatHex (HexFormat/of) (.digest digest))
                                            :media-type "text/plain; charset=UTF-16BE" :created-at (str (Instant/now))})
                              (:capture @capture) (assoc :capture (:capture @capture)))))
              (Files/move tmp target atomic)
              (try (Files/move manifest metadata-target atomic)
                   (catch Exception e (Files/deleteIfExists target) (throw e)))
              (finally (Files/deleteIfExists manifest))))
          id
          (finally (Files/deleteIfExists tmp))))))))

(defn preserve!
  "Persist before advertising recovery. On storage failure retain the full inline result."
  ([data-dir session-id receipt] (preserve! data-dir session-id default-policy {} receipt))
  ([data-dir session-id policy metadata receipt]
  (if (and data-dir session-id (nil? (:output-ref receipt))
           (not= "tool_result_read" (some-> (:tool-name receipt) name)))
    (try
      (let [raw? (messages/raw-mcp-artifact? receipt)
            write! (if raw?
                     #(json/generate-stream (mcp-result/recoverable (:result receipt)) %)
                     (let [text (messages/full-tool-output-content receipt)]
                       (when (> (count text) 2000) #(.write ^java.io.Writer % ^String text))))]
        (cond-> receipt write!
          (assoc :output-ref (save! data-dir session-id policy (merge receipt metadata) write!))))
      (catch Exception e
        (update receipt :diagnostics (fnil conj []) {:code (or (:type (ex-data e)) :artifact-write-failed)})))
    receipt)))

(defn- assert-owner! [session-id owner]
  (when-not (= session-id owner)
    (throw (tools/validation-error "Result not found in this session" {}))))

(defn- referenced? [conn id owner]
  (boolean
   (db/select-one
    conn ["SELECT 1 WHERE
             EXISTS (SELECT 1 FROM chat_requests WHERE session_id=? AND phase IN ('admitted', 'active'))
             OR EXISTS (SELECT 1 FROM session_entries WHERE instr(payload_json, ?)>0)
             OR EXISTS (SELECT 1 FROM messages WHERE instr(content, ?)>0 OR instr(metadata_json, ?)>0)
             OR EXISTS (SELECT 1 FROM tool_effects WHERE output_ref=?)
             OR EXISTS (SELECT 1 FROM approval_waits WHERE output_ref=?)
             OR EXISTS (SELECT 1 FROM tool_effect_recovery WHERE instr(result_json, ?)>0)
             OR EXISTS (SELECT 1 FROM chat_workflow_phases WHERE instr(result_edn, ?)>0)
             OR EXISTS (SELECT 1 FROM chat_requests WHERE instr(result_json, ?)>0)
             OR EXISTS (SELECT 1 FROM cron_runs WHERE instr(output, ?)>0)
             OR EXISTS (SELECT 1 FROM agent_events WHERE instr(payload, ?)>0)"
          owner id id id id id id id id id id] identity)))

(defn prune-orphans!
  "Preview or reclaim old unpublished/unreferenced artifacts. References from any session, including forks, pin the source artifact."
  [store data-dir policy apply?]
  (with-storage-lock
   data-dir
   (fn [dir]
     (let [cutoff (- (System/currentTimeMillis) (* 86400000 (:orphan-retention-days policy)))
           candidates (db/with-connection
                        store
                        (fn [conn]
                          (with-artifacts
                           dir #(into []
                                      (filter (fn [{:keys [id owner modified pending?]}]
                                                (and (< modified cutoff)
                                                     (or pending? (and owner (not (referenced? conn id owner)))))))
                                      %))))
           removed (when apply?
                     (filterv (fn [{:keys [id file pending?]}]
                                (when (Files/deleteIfExists (.toPath ^java.io.File file))
                                  (when-not pending?
                                    (Files/deleteIfExists (.toPath (result-file data-dir id ".meta.edn"))))
                                  true))
                              candidates))]
       {:applied? (boolean apply?)
        :candidates (mapv #(select-keys % [:id :owner :bytes]) candidates)
        :reclaimed-bytes (transduce (map :bytes) + 0 removed)}))))

(defn- read-metadata [data-dir session-id id]
  (let [file (result-file data-dir id ".meta.edn")]
    (when (and (Files/isRegularFile (.toPath file) no-follow) (<= (.length file) 16384))
      (try
        (let [metadata (edn/read-string (slurp file :encoding "UTF-8"))]
          (when (= session-id (:session-id metadata)) metadata))
        (catch Exception _ nil)))))

(defn- page [id total offset limit char-at slice]
  (when (or (> offset total)
            (and (< offset total) (Character/isLowSurrogate (char-at offset))))
    (throw (tools/validation-error "offset must be within total_chars and at a character boundary" {:total_chars total})))
  (let [end0 (min total (+ offset limit))
        end (if (and (< end0 total) (pos? end0)
                     (Character/isHighSurrogate (char-at (dec end0)))
                     (Character/isLowSurrogate (char-at end0)))
              (inc end0)
              end0)]
    {:result_id id :offset offset :next_offset end :total_chars total
     :eof (= end total) :content (slice offset end)}))

(defn- read-current [file session-id result-id offset limit]
  (with-open [reader (RandomAccessFile. ^java.io.File file "r")]
    (assert-owner! session-id (.readUTF reader))
    (let [start (.getFilePointer reader)
          total (quot (- (.length reader) start) 2)
          seek! #(.seek reader (+ start (* 2 %)))]
      (page result-id total offset limit
            (fn [pos] (seek! pos) (.readChar reader))
            (fn [from to]
              (let [bytes (byte-array (* 2 (- to from)))]
                (seek! from)
                (.readFully reader bytes)
                (String. bytes StandardCharsets/UTF_16BE)))))))

(defn read-result
  [data-dir session-id {:keys [result_id offset limit] :or {offset 0 limit 16000}}]
  (when-not (and session-id (integer? offset) (<= 0 offset)
                 (integer? limit) (<= 1 limit 24000))
    (throw (tools/validation-error "Session, nonnegative offset and limit 1..24000 required" {})))
  (let [file (result-file data-dir result_id ".result")]
    (if (Files/isRegularFile (.toPath file) no-follow)
      (let [result (read-current file session-id result_id offset limit)]
        (if-let [metadata (read-metadata data-dir session-id result_id)]
          (assoc result :artifact metadata)
          result))
      (let [legacy (result-file data-dir result_id ".edn")
            stored (when (Files/isRegularFile (.toPath legacy) no-follow)
                     (edn/read-string (slurp legacy :encoding "UTF-8")))
            text (:text stored)]
        (assert-owner! session-id (:session-id stored))
        (page result_id (count text) offset limit #(.charAt ^String text %) #(subs text %1 %2))))))

(defn create-read-tool [data-dir]
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :tool_result_read
     "Read a saved tool result in this session without re-executing the original tool. Use result_id from the result reference; start offset=0 and follow next_offset until eof=true. Offsets use UTF-16 positions; pages never split a Unicode character."
     :category :system :operation :read :approval-sensitive? false
     :input-schema [:map
                    [:result_id :string]
                    [:offset {:optional true} [:int {:min 0}]]
                    [:limit {:optional true} [:int {:min 1 :max 24000}]]])
    :execute-fn (fn [input context]
                  (let [result (read-result data-dir (:session-id context) input)]
                    ;; Avoid JSON escaping doubling a page beyond the inline budget.
                    (assoc result :result-text
                           (str "result_id=" (:result_id result)
                                " offset=" (:offset result)
                                " next_offset=" (:next_offset result)
                                " total_chars=" (:total_chars result)
                                " eof=" (:eof result) "\n"
                                (:content result)))))}))
