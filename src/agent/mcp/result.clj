(ns agent.mcp.result
  "Trusted identity and model rendering for MCP tools/call results."
  (:require [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io ByteArrayInputStream]
           [java.net URLConnection]
           [java.nio.charset StandardCharsets]
           [java.util Base64]))

(def ^:private marker (Object.))
(def ^:private image-types #{"image/png" "image/jpeg" "image/gif" "image/webp"})
(def ^:private max-image-bytes (* 1024 1024))
(def ^:private max-images 4)

(defn wrap
  "Tag adapter output without changing the map exposed to programmatic callers."
  [result]
  (when-not (map? result)
    (throw (ex-info "MCP tools/call returned a result that was not an object"
                    {:type :mcp-invalid-response})))
  (vary-meta result assoc ::identity marker))

(defn wrapped? [result]
  (identical? marker (::identity (meta result))))

(defn receipt? [receipt]
  (contains? #{:mcp "mcp"} (:result-kind receipt)))

(defn- remove-content-meta [block]
  (if (map? block)
    (cond-> (dissoc block :_meta)
      (map? (:resource block)) (update :resource dissoc :_meta))
    block))

(defn recoverable
  "Return the MCP payload that can be read back by the model."
  [result]
  (cond-> (select-keys result [:content :structuredContent :isError])
    (sequential? (:content result)) (update :content #(mapv remove-content-meta %))))

(defn raw-artifact?
  "Preserve the existing text paging format for a single plain text block."
  [result]
  (let [[block & other] (when (sequential? (:content result)) (:content result))]
    (not (and (map? result)
              (not (contains? result :structuredContent))
              (or (not (contains? result :isError)) (false? (:isError result)))
              (empty? other)
              (= "text" (:type block))
              (string? (:text block))
              (= #{:type :text} (set (keys (remove-content-meta block))))))))

(defn- image-format [^bytes bytes]
  (if (and (<= 12 (alength bytes))
           (= "RIFF" (String. bytes 0 4 StandardCharsets/US_ASCII))
           (= "WEBP" (String. bytes 8 4 StandardCharsets/US_ASCII)))
    "image/webp"
    (URLConnection/guessContentTypeFromStream (ByteArrayInputStream. bytes))))

(defn- image-size [data mime-type remaining]
  (when (and (string? data) (seq data) (<= (count data) (* 4 (quot (+ remaining 2) 3))))
    (try
      (let [bytes (.decode (Base64/getDecoder) ^String data)
            size (alength bytes)]
        (when (and (<= 1 size remaining) (= mime-type (image-format bytes))) size))
      (catch IllegalArgumentException _ nil))))

(defn- append-block [{:keys [image-bytes images] :as view} {:keys [type text mimeType data]}]
  (case type
    "text" (update view :lines conj (if (string? text) text "[Invalid MCP text content.]"))
    "image" (if-let [size (when (and (< (count images) max-images) (contains? image-types mimeType))
                              (image-size data mimeType (- max-image-bytes image-bytes)))]
              (-> view
                  (update :lines conj (str "[MCP returned an image (" mimeType ").]"))
                  (update :images conj {:type :image
                                        :source {:type :base64 :media-type mimeType :value data}})
                  (update :image-bytes + size))
              (update view :lines conj "[MCP image omitted because its format, encoding, or size is unsupported.]"))
    "audio" (update view :lines conj "[MCP audio omitted from model input.]")
    "resource" (update view :lines conj "[MCP embedded resource omitted from model input.]")
    "resource_link" (update view :lines conj "[MCP resource link omitted from model input.]")
    (update view :lines conj "[Unsupported MCP content omitted from model input.]")))

(defn render [{:keys [content isError] :as result}]
  (let [{:keys [lines images]} (reduce append-block {:lines [] :images [] :image-bytes 0}
                                      (when (sequential? content) content))
        structured (when (contains? result :structuredContent)
                     (json/generate-string (:structuredContent result)))
        lines (cond-> lines
                (and structured (not (some #(= structured (str/trim %)) lines)))
                (conj (str "Structured result:\n" structured)))]
    {:text (str (when (true? isError) "MCP tool error: ")
                (if (seq lines) (str/join "\n" lines) "MCP tool returned no content."))
     :images images}))
