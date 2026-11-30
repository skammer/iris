(ns agent.tools.common.fs-test
  (:require
   [agent.tools.common.fs :as fs]
   [clojure.java.io :as io]
   [clojure.test :refer [deftest is]]))

(deftest workspace-path-resolves-home-and-working-directory
  (let [home (.getCanonicalPath (io/file (System/getProperty "user.home")))
        roots (fs/configured-roots {:roots ["~"]})]
    (is (= [home] roots))
    (is (= home (:path (fs/workspace-path! roots "~" {} nil))))
    (is (= (.getCanonicalPath (io/file home "iris.edn"))
           (:path (fs/workspace-path! roots "iris.edn" {:working-dir home} nil))))))
