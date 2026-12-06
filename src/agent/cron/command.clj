(ns agent.cron.command
  "Bounded execution of an operator-supplied argv without a shell wrapper."
  (:require [clojure.string :as str])
  (:import (java.io File)
           (java.lang ProcessBuilder$Redirect ProcessHandle)
           (java.nio.charset StandardCharsets)
           (java.util.concurrent TimeUnit)
           (java.util.function Consumer)))

(defn absolute-argv? [argv]
  (and (vector? argv) (seq argv)
       (every? #(and (string? %) (not (str/blank? %)) (not (str/includes? % "\u0000"))) argv)
       (.isAbsolute (File. ^String (first argv)))))

(defn execute! [argv {:keys [label timeout-ms output-limit include-stderr?]}]
  (when-not (absolute-argv? argv)
    (throw (ex-info (str label " requires an absolute executable and fixed arguments")
                    {:type :invalid-cron-command})))
  (let [builder (ProcessBuilder. ^java.util.List argv)
        _ (if include-stderr?
            (.redirectErrorStream builder true)
            (.redirectError builder ProcessBuilder$Redirect/DISCARD))
        process (.start builder)
        stdout (.getInputStream process)
        capture (future
                  (with-open [stream stdout]
                    (.readNBytes stream (inc output-limit))))]
    (try
      (.close (.getOutputStream process))
      (when-not (.waitFor process timeout-ms TimeUnit/MILLISECONDS)
        (throw (ex-info (str label " timed out") {:type :cron-command-timeout})))
      (let [bytes @capture
            exit (.exitValue process)]
        (when (> (alength ^bytes bytes) output-limit)
          (throw (ex-info (str label " exceeded its output limit") {:type :cron-command-overflow})))
        (let [output (String. ^bytes bytes StandardCharsets/UTF_8)]
          (when-not (zero? exit)
            (throw (ex-info (str label " exited with code " exit
                                 (when include-stderr? (str "\n" (subs output 0 (min 800 (count output))))))
                            {:type :cron-command-failed :exit exit})))
          output))
      (finally
        (when (.isAlive process)
          (with-open [children (.descendants (.toHandle process))]
            (.forEach children (reify Consumer (accept [_ child] (.destroyForcibly ^ProcessHandle child)))))
          (.destroyForcibly process))
        (.close stdout)
        (future-cancel capture)))))
