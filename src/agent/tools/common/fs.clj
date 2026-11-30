(ns agent.tools.common.fs
  "Path resolution and mutation guards for bounded file operations."
  (:require
   [agent.tools.core :as tools]
   [clojure.java.io :as io]
   [clojure.string :as str])
  (:import
   [java.nio.file Files LinkOption OpenOption]
   [java.nio.file.attribute BasicFileAttributes]))

(defn- expand-home [path]
  (let [path (if (instance? java.io.File path) (.getPath path) (str path))
        home (System/getProperty "user.home")]
    (cond
      (= path "~") home
      (str/starts-with? path "~/") (str home (subs path 1))
      :else path)))

(defn- canonical-path [path]
  (.getCanonicalPath (io/file (expand-home path))))

(defn- nio-path [path]
  (-> (io/file (expand-home path))
      .getAbsoluteFile
      .toPath
      .normalize))

(defn- within-root? [roots path]
  (let [target (nio-path (canonical-path path))]
    (some #(.startsWith target (nio-path %)) roots)))

(defn- resolve-allowed-path! [roots path]
  (when-not (and (string? path) (not (str/blank? path)))
    (throw (tools/validation-error "path must be a non-blank string" {:path path})))
  (let [candidate (nio-path path)
        canonical (canonical-path (.toFile candidate))]
    (when-not (within-root? roots canonical)
      (throw (tools/tool-error :path-not-allowed
                               "Path is outside allowed roots"
                                {:path canonical
                                 :roots roots})))
    {:roots roots
     :path canonical
     :nio-path candidate}))

(defn- symlink-segment [roots path]
  (loop [current path]
    (cond
      (nil? current) nil
      (and (Files/isSymbolicLink current)
           (within-root? roots (.toFile current))) current
      :else (recur (.getParent current)))))

(defn ensure-no-symlink-segments! [{:keys [roots path nio-path]}]
  (when-let [segment (symlink-segment roots nio-path)]
    (throw (tools/tool-error :path-not-allowed
                             "Path must not contain symlink segments"
                             {:path path
                              :segment (str segment)}))))

(defn nofollow-link-options []
  (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn nofollow-open-options [& opts]
  (into-array OpenOption (conj (vec opts) LinkOption/NOFOLLOW_LINKS)))

(defn regular-file-attrs! [{:keys [path nio-path] :as path-info}]
  (ensure-no-symlink-segments! path-info)
  (let [attrs (Files/readAttributes nio-path BasicFileAttributes (nofollow-link-options))]
    (when-not (.isRegularFile attrs)
      (throw (tools/tool-error :not-found "File not found" {:path path})))
    attrs))

(defn configured-roots [opts]
  (mapv canonical-path (get opts :roots ["."])))

(defn workspace-path!
  "Resolve an operation in the optional assigned workspace within configured roots."
  [roots path {:keys [workspace-root working-dir]} default-working-dir]
  (let [workspace (when (some? workspace-root)
                    (let [info (resolve-allowed-path! roots (str workspace-root))]
                      (ensure-no-symlink-segments! info)
                      (when-not (Files/isDirectory (:nio-path info) (nofollow-link-options))
                        (throw (tools/tool-error :not-directory "Workspace is not a directory"
                                                 {:path (:path info)})))
                      (:path info)))
        allowed-roots (if workspace [workspace] roots)
        base (or workspace default-working-dir (first allowed-roots))
        resolve-relative (fn [base path]
                           (let [file (io/file (expand-home path))]
                             (if (and base (not (.isAbsolute file)))
                               (.getPath (io/file base (.getPath file)))
                               (.getPath file))))
        cwd (if working-dir
              (let [info (resolve-allowed-path! allowed-roots
                                                (resolve-relative base working-dir))]
                (ensure-no-symlink-segments! info)
                (when-not (Files/isDirectory (:nio-path info) (nofollow-link-options))
                  (throw (tools/tool-error :not-directory "Working directory is not a directory"
                                           {:path (:path info)})))
                (:path info))
              base)]
    (when-not (and (string? path) (not (str/blank? path)))
      (throw (tools/validation-error "path must be a non-blank string" {:path path})))
    (resolve-allowed-path! allowed-roots (resolve-relative cwd path))))

(defonce ^:private mutation-locks (vec (repeatedly 256 #(java.util.concurrent.locks.ReentrantLock.))))

(defn with-mutation-guard
  "Serialize Iris mutations of the same canonical host path through settlement."
  [path effect]
  (let [^java.util.concurrent.locks.ReentrantLock lock (nth mutation-locks (mod (hash path) (count mutation-locks)))]
    (.lockInterruptibly lock)
    (try
      (effect)
      (finally (.unlock lock)))))
