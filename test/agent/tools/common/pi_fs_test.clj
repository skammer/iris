(ns agent.tools.common.pi-fs-test
  (:require
   [agent.tools.bundles :as bundles]
   [agent.tools.common.fs :as fs]
   [agent.tools.common.pi-fs :as pi-fs]
   [agent.tools.core :as tools]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]])
  (:import
   [java.nio.file Files]
   [java.nio.file.attribute FileAttribute PosixFilePermissions]
   [java.util Base64]))

(defn- run-fixture [f]
  (let [root (.toFile (Files/createTempDirectory "iris-pi-fs-" (make-array FileAttribute 0)))
        config {:roots [(.getCanonicalPath root)]}
        registry (reduce tools/register-tool
                         (tools/create-registry {:approval-check (constantly {:allow true})})
                         (concat (pi-fs/create-pi-tools config) (fs/create-fs-tools config)))
        run (fn
              ([name input]
               (tools/execute-tool registry name input
                                   {:permissions #{:filesystem-read :filesystem-write}}))
              ([name input context]
               (tools/execute-tool registry name input context)))]
    (try
      (f root run)
      (finally
        (doseq [file (reverse (file-seq root))]
          (io/delete-file file true))))))

(defn- file! [root path text]
  (let [file (io/file root path)]
    (io/make-parents file)
    (spit file text :encoding "UTF-8")
    file))

(defn- error-type [f]
  (try
    (f)
    (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest bundle-names-and-workspace-effects
  (is (= #{:read :bash :edit :write} (bundles/tool-names :coding)))
  (is (= #{:read :grep :find :ls} (bundles/tool-names "read-only")))
  (is (= :edit (bundles/canonical-name :fs_replace)))
  (run-fixture
   (fn [root run]
     (let [file (file! root "assigned/local.txt" "local")
           outside (file! root "other/sibling.txt" "outside")
           context {:workspace-root (.getCanonicalPath (.getParentFile file))
                    :permissions #{:filesystem-read}
                    :allowed-tools (bundles/tool-names :read-only)}]
       (is (= "local" (:content (run :read {:path "local.txt"} context))))
       (is (= :path-not-allowed (error-type #(run :read {:path "../other/sibling.txt"} context))))
       (is (= :path-not-allowed (error-type #(run :read {:path (.getCanonicalPath outside)} context))))
       (is (= :tool-blocked (error-type #(run :write {:path "local.txt" :content "denied"} context))))
       (is (= :tool-blocked (error-type #(run :fs_read {:path "local.txt"} context))))
       (is (= :path-not-allowed
              (error-type #(run :read {:path "sibling.txt"} (assoc context :working-dir "../other")))))
       (let [link (io/file (.getParentFile file) "outside-link")]
         (Files/createSymbolicLink (.toPath link) (.toPath outside) (make-array FileAttribute 0))
         (is (= :path-not-allowed (error-type #(run :read {:path "outside-link"} context))))
         (is (= :path-not-allowed
                (error-type #(run :write {:path "outside-link" :content "blocked"}
                                  {:workspace-root (:workspace-root context)
                                   :working-dir "."
                                   :permissions #{:filesystem-write}}))))
         (is (= "outside" (slurp outside))))
       (is (= "local" (slurp file)))))))

(deftest read-line-paging-and-oversized-utf8
  (run-fixture
   (fn [root run]
     (file! root "unicode.txt" "начало\r\n雪\r\n👋\n")
     (let [first-page (run :read {:path "unicode.txt" :limit 2})
           last-page (run :read {:path "unicode.txt" :offset (:next-offset first-page)})]
       (is (= {:start 1 :end 2} (:span first-page)))
       (is (= "начало\n雪" (:content first-page)))
       (is (= :limit (:truncation-reason first-page)))
       (is (= "👋" (:content last-page)))
       (is (= (:revision first-page) (:revision last-page)))
       (is (false? (:truncated last-page))))
     (let [large-line (apply str (repeat 20000 "雪"))
           _ (file! root "large.txt" (str large-line "\r\nend"))
           first-page (run :read {:path "large.txt"})
           second-page (run :read {:path "large.txt" :offset (:next-offset first-page)
                                   :byteOffset (:next-byte-offset first-page)})
           [last-part last-line] (str/split-lines (:content second-page))]
       (is (= :oversized-line (:truncation-reason first-page)))
       (is (= 1 (:next-offset first-page)))
       (is (= 51198 (:next-byte-offset first-page)))
       (is (= large-line (str (:content first-page) last-part)))
       (is (= :validation-failed (error-type #(run :read {:path "large.txt" :byteOffset 1}))))
       (is (= "end" last-line))
       (is (false? (:truncated second-page))))
     (file! root "many.txt" (str (apply str (repeat 2000 "a\n")) "b"))
     (is (= {:truncation-reason :line-cap :next-offset 2001}
            (select-keys (run :read {:path "many.txt"}) [:truncation-reason :next-offset]))))))

(deftest read-media-and-opaque-files
  (run-fixture
   (fn [root run]
     (let [png "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jPioAAAAASUVORK5CYII="
           img (io/file root "pixel.bin")]
       (with-open [out (io/output-stream img)]
         (.write out (.decode (Base64/getDecoder) png)))
       (is (= {:type :image :filename "pixel.bin"
               :source {:type :base64 :media-type "image/png" :value png}}
              (first (:content-blocks (run :read {:path "pixel.bin"}))))))
     (file! root "attachment" "%PDF-1.7 sample")
     (file! root "binary.dat" "opaque\u0000test")
     (is (= :opaque (:kind (run :read {:path "attachment"}))))
     (is (= :opaque (:kind (run :read {:path "binary.dat"})))))))

(deftest original-revision-edits-and-atomic-writes
  (run-fixture
   (fn [root run]
     (let [original "\uFEFFone\r\ntwo\r\nthree\nfour\r"
           file (file! root "mixed.txt" original)
           posix (Files/getFileStore (.toPath file))
           supports-posix? (.supportsFileAttributeView posix "posix")
           mode (PosixFilePermissions/fromString "rwxr-x---")
           revision (:revision (run :read {:path "mixed.txt"}))]
       (when supports-posix? (Files/setPosixFilePermissions (.toPath file) mode))
       (testing "a bad range leaves every edit unapplied"
         (is (= :overlapping-edits
                (error-type #(run :edit {:path "mixed.txt"
                                         :edits [{:oldText "one\ntwo" :newText "x"}
                                                 {:oldText "two" :newText "y"}]}))))
         (is (= :not-found (error-type #(run :edit {:path "mixed.txt"
                                                    :edits [{:oldText "one" :newText "uno"}
                                                            {:oldText "uno" :newText "one"}]}))))
         (is (= original (slurp file))))
       (let [result (run :edit {:path "mixed.txt" :expectedRevision revision
                                :edits [{:oldText "one" :newText "ONE\nadded"}
                                        {:oldText "four" :newText "FOUR"}]})]
         (is (= "\uFEFFONE\r\nadded\r\ntwo\r\nthree\nFOUR\r" (slurp file)))
         (is (= [{:start 1 :end 1} {:start 4 :end 4}] (:affected-lines result)))
         (is (:atomic result))
         (is (str/includes? (:diff result) "-one"))
         (is (not= revision (:revision result)))
         (when supports-posix?
           (is (= mode (Files/getPosixFilePermissions (.toPath file) (fs/nofollow-link-options)))))
         (is (= :stale-revision
                (error-type #(run :edit {:path "mixed.txt" :expectedRevision revision
                                         :edits [{:oldText "two" :newText "x"}]})))))
       (is (:created (run :write {:path "new/child/file.txt" :content ""})))
       (is (= "" (slurp (io/file root "new/child/file.txt"))))
       (is (false? (:created (run :write {:path "new/child/file.txt" :content "next"}))))
       (is (= "next" (slurp (io/file root "new/child/file.txt"))))))))

(deftest overlapping-thread-writes-resolve-one-revision
  (run-fixture
   (fn [root run]
     (let [file (file! root "race.txt" "left right")
           revision (:revision (run :read {:path "race.txt"}))
           start (promise)
           edit (fn [old new]
                  (future
                    @start
                    (error-type #(run :edit {:path "race.txt" :expectedRevision revision
                                             :edits [{:oldText old :newText new}]}))))
           a (edit "left" "LEFT")
           b (edit "right" "RIGHT")]
       (deliver start true)
       (let [results [@a @b]]
         (is (= 1 (count (filter map? results))))
         (is (= 1 (count (filter #{:stale-revision} results)))))
       (is (contains? #{"LEFT right" "left RIGHT"} (slurp file)))))))

(deftest bounded-read-only-searches
  (run-fixture
   (fn [root run]
     (file! root ".gitignore" "ignored/\n")
     (file! root "ignored/private.txt" "HIT hidden")
     (file! root "src/note.txt" "before\nHiT one\nafter\nhit two\n")
     (file! root "pkg/src/other.txt" "other")
     (file! root ".dot" "visible")
     (let [listing (run :ls {})
           search (run :grep {:pattern "hit" :ignoreCase true :literal true :context 1 :limit 1})
           ignored (run :grep {:pattern "hidden" :glob "*.txt"})
           exact (run :find {:pattern "src/*.txt"})
           recursive (run :find {:pattern "*.txt"})]
       (is (= [".dot" ".gitignore" "ignored/" "pkg/" "src/"] (:entries listing)))
       (is (= {:total-entries 5 :entry-limit 500 :complete true} (:coverage listing)))
       (is (= :entry-limit (:truncation-reason (run :ls {:limit 2}))))
       (is (= [["src/note.txt" 2 "HiT one"]]
              (mapv (juxt :path :line :text) (:matches search))))
       (is (= [1 2 3] (mapv :line (:lines search))))
       (is (= :match-limit (:truncation-reason search)))
       (is (false? (get-in search [:coverage :complete])))
       (is (empty? (:matches ignored)))
       (is (= ["src/note.txt"] (:paths exact)))
       (is (= #{"src/note.txt" "pkg/src/other.txt"} (set (:paths recursive))))
       (is (= :result-limit (:truncation-reason (run :find {:pattern "*.txt" :limit 1}))))))))
