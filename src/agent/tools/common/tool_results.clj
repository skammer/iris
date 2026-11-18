(ns agent.tools.common.tool-results
  "Durable, session-scoped recovery for tool output removed from model context."
  (:require [agent.runtime.messages :as messages]
            [agent.tools.core :as tools]
            [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import (java.io BufferedOutputStream DataOutputStream OutputStreamWriter RandomAccessFile)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files StandardCopyOption)
           (java.nio.file.attribute FileAttribute)
           (java.util UUID)))

(defn- result-file [data-dir result-id extension]
  (when-not (and (string? result-id)
                 (re-matches #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" result-id))
    (throw (tools/validation-error "Invalid result_id" {})))
  (io/file data-dir "tool-results" (str result-id extension)))

(defn save!
  "Publish a session-owned result only after the writer has finished. New
   artifacts use seekable UTF-16 so legacy character cursors remain valid."
  [data-dir session-id write-content!]
  (let [id (str (UUID/randomUUID))
        target (.toPath (result-file data-dir id ".result"))
        dir (.getParent target)
        attrs (make-array FileAttribute 0)]
    (Files/createDirectories dir attrs)
    (let [tmp (Files/createTempFile dir ".pending-" ".result" attrs)]
      (try
        (with-open [bytes (DataOutputStream. (BufferedOutputStream. (io/output-stream (.toFile tmp))))]
          (.writeUTF bytes session-id)
          (with-open [writer (OutputStreamWriter. bytes StandardCharsets/UTF_16BE)]
            (write-content! writer)))
        (Files/move tmp target (into-array java.nio.file.CopyOption [StandardCopyOption/ATOMIC_MOVE]))
        id
        (finally (Files/deleteIfExists tmp))))))

(defn preserve!
  "Persist before advertising recovery. On storage failure retain the full inline result."
  [data-dir session-id receipt]
  (if (and data-dir session-id (nil? (:output-ref receipt))
           (not= "tool_result_read" (some-> (:tool-name receipt) name)))
    (try
      (let [text (messages/full-tool-output-content receipt)]
        (if (> (count text) 2000)
          (assoc receipt :output-ref (save! data-dir session-id #(.write ^java.io.Writer % ^String text)))
          receipt))
      (catch Exception _ receipt))
    receipt))

(defn- assert-owner! [session-id owner]
  (when-not (= session-id owner)
    (throw (tools/validation-error "Result not found in this session" {}))))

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
    (if (.isFile file)
      (read-current file session-id result_id offset limit)
      (let [legacy (result-file data-dir result_id ".edn")
            stored (when (.isFile legacy) (edn/read-string (slurp legacy :encoding "UTF-8")))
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
