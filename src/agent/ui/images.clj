(ns agent.ui.images
  "Reference stored images by session, message and block. The digest changes on edits."
  (:require [agent.security :as security]
            [agent.ui.format :as fmt]
            [clojure.string :as str]))

(defn embedded-image [{:keys [type source]}]
  (when (= :image (keyword type))
    (let [value (:value source)
          [mime data] (case (keyword (:type source))
                        :base64 [(:media-type source) value]
                        :url (when (and (string? value) (str/starts-with? value "data:image/"))
                               (let [[prefix body] (str/split value #"," 2)]
                                 [(second (re-matches #"data:(image/[\w.+-]+);base64" prefix)) body]))
                        nil)]
      (when (and (string? mime) (re-matches #"image/[\w.+-]+" mime)
                 (string? data) (seq data))
        {:mime mime :data data :version (security/sha256-hex data)}))))

(defn image-url [{:keys [session-id id]} index block]
  (when (and session-id id)
    (when-let [{:keys [version]} (embedded-image block)]
      (str "/ui/chat/image?session_id=" (fmt/url-encode session-id)
           "&message_id=" (fmt/url-encode id) "&block=" index "&v=" version))))
