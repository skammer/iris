(ns agent.mcp.schema
  "Validate the original JSON Schema against the exact JSON sent over MCP."
  (:require [agent.tools.core :as tools]
            [agent.util :as util]
            [cheshire.core :as json])
  (:import [com.fasterxml.jackson.databind JsonNode ObjectMapper]
           [com.networknt.schema JsonSchema JsonSchemaFactory
            SpecVersion$VersionFlag ValidationMessage]
           [com.networknt.schema.resource SchemaLoader SchemaLoaders$Builder]
           [java.util.function Consumer]))

(def ^:private ^ObjectMapper mapper (ObjectMapper.))

(def ^:private ^JsonSchemaFactory factory
  (-> (JsonSchemaFactory/builder (JsonSchemaFactory/getInstance SpecVersion$VersionFlag/V202012))
      (.schemaLoaders
       (reify Consumer
         (accept [_ loaders]
           (.add ^SchemaLoaders$Builder loaders
                 (reify SchemaLoader
                   (getSchema [_ _]
                     (throw (IllegalArgumentException. "External MCP schema references are disabled"))))))))
      (.build)))

(defn- json-node ^JsonNode [value]
  (.readTree mapper ^String (json/generate-string value)))

(defn compile-validator [schema]
  (let [compiled (try
                   (let [^JsonSchema compiled (.getSchema factory (json-node schema))]
                     (.initializeValidators compiled)
                     compiled)
                   (catch Exception _
                     (throw (tools/tool-error :mcp-invalid-schema
                                              "MCP tool schema is invalid or references an external schema"))))]
    (fn [value]
      (try
        (->> (.validate ^JsonSchema compiled (json-node value))
             (take 8)
             (mapv (fn [^ValidationMessage error]
                     (let [property (.getProperty error)]
                       (cond-> {:keyword (.getType error)
                                :path (str (.getInstanceLocation error))
                                :message (util/truncate (.getMessage error) 240 (constantly "…"))}
                         property (assoc :property (util/truncate property 240 (constantly "…"))))))))
        (catch Exception _
          (throw (tools/tool-error :mcp-invalid-schema
                                   "MCP tool schema could not validate the JSON value")))))))
