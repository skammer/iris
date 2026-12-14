(ns agent.workspace.notes
  (:require [agent.workspace.sql :as sql]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.io File FileOutputStream RandomAccessFile)
           (java.nio.file Files StandardCopyOption)
           (java.util.concurrent TimeUnit)))

(defn- check-path [^File file]
  (when (Files/isSymbolicLink (.toPath file))
    (throw (ex-info "Symlink rejected" {})))
  file)

(defn- note [memory path]
  (when-not (and (string? path) (str/ends-with? path ".md")
                 (every? #(not (or (str/blank? %) (str/starts-with? % ".") (str/includes? % "\\")))
                         (str/split path #"/" -1)))
    (throw (ex-info "Expected relative Markdown path" {})))
  (reduce #(check-path (io/file %1 %2)) memory (str/split path #"/")))

(defn- git [memory & args]
  (when-not (.isDirectory (check-path (io/file memory ".git")))
    (throw (ex-info "Missing memory repository" {})))
  (let [pb (doto (ProcessBuilder.
                   ^java.util.List (into ["git" "-c" "core.hooksPath=/dev/null" "-c" "user.name=Iris"
                                          "-c" "user.email=iris@localhost"] args))
             (.directory memory)
             (.redirectErrorStream true))]
    (doto (.environment pb)
      (.clear)
      (.putAll {"PATH" (System/getenv "PATH") "GIT_LITERAL_PATHSPECS" "1" "LANG" "C.UTF-8"}))
    (let [p (.start pb)
          output (future (with-open [in (.getInputStream p)] (slurp in :encoding "UTF-8")))]
      (when-not (.waitFor p 10 TimeUnit/SECONDS)
        (.destroyForcibly p)
        (throw (ex-info "Git timeout" {})))
      (when-not (zero? (.exitValue p))
        (throw (ex-info (subs @output 0 (min 500 (count @output))) {})))
      @output)))

(defn- commit! [memory message & paths]
  (apply git memory "add" "-A" "--" paths)
  (when (seq (apply git memory "diff" "--cached" "--name-only" "--" paths))
    (apply git memory "commit" "-qm" message "--" paths)))

(defn- read-note [^File file]
  (when (or (not (.isFile file)) (> (.length file) sql/max-bytes))
    (throw (ex-info "Missing or oversized note" {})))
  (slurp file :encoding "UTF-8"))

(defn- listing [^File memory {:keys [action query include-drafts]}]
  (let [needle (str/lower-case (or query ""))]
    (->> (tree-seq #(.isDirectory ^File %)
                   (fn [^File dir]
                     (remove #(or (Files/isSymbolicLink (.toPath ^File %))
                                  (str/starts-with? (.getName ^File %) ".")
                                  (and (= dir memory) (not include-drafts)
                                       (#{"archive" "inbox"} (.getName ^File %))))
                             (.listFiles dir))) memory)
         (keep (fn [^File file]
                 (when (and (.isFile file) (str/ends-with? (.getName file) ".md")
                            (<= (.length file) sql/max-bytes))
                   (let [path (str (.relativize (.toPath memory) (.toPath file)))]
                     (if (= "list" action) path
                         (when (seq needle)
                           (some #(when (str/includes? (str/lower-case %) needle)
                                    [path (subs % 0 (min 500 (count %)))])
                                 (str/split-lines (read-note file)))))))))
         sort)))

(defn catalogue
  "Full local UI catalogue. Tool responses remain bounded."
  [root query]
  (listing (check-path (io/file root "memory"))
           {:action (if (seq query) "search" "list") :include-drafts true :query query}))

(defn- save! [memory file path content]
  (when (or (str/blank? content) (> (alength (.getBytes ^String content "UTF-8")) sql/max-bytes))
    (throw (ex-info "Empty or oversized note" {})))
  (when (.exists file)
    (commit! memory "Preserve manual changes" path))
  (io/make-parents file)
  (let [tmp (File/createTempFile ".iris" ".tmp" (.getParentFile file))]
    (try
      (with-open [out (FileOutputStream. tmp)]
        (.write out (.getBytes ^String content "UTF-8"))
        (.sync (.getFD out)))
      (Files/move (.toPath tmp) (.toPath file)
                  (into-array [StandardCopyOption/ATOMIC_MOVE StandardCopyOption/REPLACE_EXISTING]))
      (finally (Files/deleteIfExists (.toPath tmp))))))

(def ^:private write-lock (Object.))

(defn- change! [root memory {:keys [action path content revision]}]
  (locking write-lock
    (with-open [lockfile (RandomAccessFile. (check-path (io/file root ".notes.lock")) "rw")
                _lock (.lock (.getChannel lockfile))]
      (let [file (note memory path)
            msg (str "Iris " action " " path)]
        (git memory "rev-parse" "HEAD")
        (case action
          "archive"
          (let [target (str "archive/" path)
                dest (note memory target)]
            (read-note file)
            (io/make-parents dest)
            (Files/move (.toPath file) (.toPath dest) (make-array java.nio.file.CopyOption 0))
            (commit! memory msg path target))
          ("write" "restore")
          (let [body (if (= "write" action) content
                         (do (when-not (re-matches #"[a-f0-9]{40}" (or revision ""))
                               (throw (ex-info "Expected Git commit" {})))
                             (git memory "show" (str revision ":" path))))]
            (save! memory file path body)
            (commit! memory msg path))
          (throw (ex-info "Unknown action" {})))
        (str/trim (git memory "rev-parse" "HEAD"))))))

(defn request [root {:keys [action path] :as req}]
  (let [memory (check-path (io/file root "memory"))]
    (if (#{"list" "search"} action)
      (vec (take 300 (listing memory req)))
      (let [file (note memory path)]
        (case action
          "read" (read-note file)
          "diff" (let [s (git memory "diff" "HEAD" "--" path)] (subs s 0 (min sql/max-bytes (count s))))
          "history" (git memory "log" "-20" "--format=%H %cI %s" "--" path)
          (change! root memory req))))))
