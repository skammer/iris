(ns agent.util
  "Small shared utilities used across runtime boundaries."
  (:require
   [cheshire.core :as json])
  (:import
   (java.time Instant)
   (java.time.format DateTimeFormatter DateTimeFormatterBuilder)))

(defn now-instant [] (Instant/now))

(defn now-str []
  (str (now-instant)))

(def ^:private ^DateTimeFormatter message-clock
  (.toFormatter (.appendInstant (DateTimeFormatterBuilder.) 9)))

(defn message-time
  "Fixed fractions preserve chronological order in the transcript's text
   index. With variable precision, .123Z sorts after .123001Z."
  ([] (message-time (now-instant)))
  ([instant] (.format message-clock instant)))

(defn duration-ms [start-ns]
  (/ (double (- (System/nanoTime) start-ns)) 1000000.0))

(defn truncate
  "Truncate text to max-chars, appending (marker-fn dropped-char-count)."
  [text max-chars marker-fn]
  (let [text* (str text)]
    (if (> (count text*) max-chars)
      (str (subs text* 0 max-chars) (marker-fn (- (count text*) max-chars)))
      text*)))

(defn result-content [value]
  (cond
    (string? value) value
    (nil? value) ""
    :else (json/generate-string value)))

(defn emit!
  [sink event]
  (when sink
    (sink event))
  event)
