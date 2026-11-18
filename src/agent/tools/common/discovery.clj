(ns agent.tools.common.discovery
  "Search deferred descriptions from an authorized run catalog."
  (:require
   [agent.tools.core :as tools]
   [clojure.set :as set]
   [clojure.string :as str])
  (:import
   [java.text Normalizer Normalizer$Form]
   [java.util Locale]))

(def ^:private stop-words
  #{"a" "an" "and" "for" "in" "of" "the" "to" "with"
    "в" "для" "и" "из" "как" "на" "по" "с"})

(def ^:private russian-terms
  {#"^(?:найти|найди|искать|ищи|поиск\p{L}*)$" #{"search" "find"}
   #"^(?:прочитать|прочитай|читать|читай|чтение)$" #{"read" "get"}
   #"^(?:показать|покажи|список|перечисл\p{L}*)$" #{"list" "show"}
   #"^(?:задач\p{L}*|тикет\p{L}*)$" #{"todo" "task" "issue"}
   #"^сообщен\p{L}*$" #{"message"}
   #"^(?:файл\p{L}*|документ\p{L}*)$" #{"file" "document"}
   #"^(?:календар\p{L}*|расписан\p{L}*)$" #{"calendar" "schedule"}})

(defn- normalize [^String text]
  (.toLowerCase (Normalizer/normalize text Normalizer$Form/NFC) Locale/ROOT))

(defn- token [word]
  (if (and (re-matches #"[a-z]{4,}s" word) (not (str/ends-with? word "ss")))
    (subs word 0 (dec (count word)))
    word))

(defn- terms [text]
  (->> (str/replace (or text "") #"([a-z0-9])([A-Z])" "$1 $2")
       normalize
       (re-seq #"[\p{L}\p{M}\p{N}]+")
       (remove stop-words)
       (map token)
       set))

(defn- equivalent-terms [term]
  (into #{term}
        (mapcat (fn [[pattern variants]]
                  (when (re-matches pattern term) variants)))
        russian-terms))

(defn- name-key [text]
  (str/replace (normalize (str/trim text)) #"[^\p{L}\p{N}_]+" "_"))

(defn- schema-terms [schema]
  (letfn [(children [{:keys [properties items anyOf oneOf allOf]}]
            (concat (vals properties) [items] anyOf oneOf allOf))]
    (->> (tree-seq map? children schema)
         (filter map?)
         (take 256)
         (mapcat (fn [{:keys [properties description]}]
                   (cons description (map name (keys properties)))))
         (str/join " ")
         terms)))

(defn- score-tool [exact-query query-groups description]
  (let [tool-name (name (:name description))
        candidate (name-key tool-name)
        name-terms (terms tool-name)
        description-terms (terms (:description description))
        schema-terms (schema-terms (:input-schema description))
        exact-score (cond
                      (= exact-query candidate) 2
                      (str/ends-with? candidate (str "__" exact-query)) 1
                      :else 0)
        weights (map (fn [group]
                       (cond
                         (seq (set/intersection group name-terms)) 4
                         (seq (set/intersection group description-terms)) 2
                         (seq (set/intersection group schema-terms)) 1
                         :else 0))
                     query-groups)
        coverage (count (filter pos? weights))]
    (when (or (pos? exact-score) (pos? coverage))
      {:score [(- exact-score) (- coverage) (- (reduce + weights)) tool-name]
       :tool {:name (keyword tool-name)
              :description (let [text (or (:description description) "")]
                             (if (> (count text) 240) (str (subs text 0 239) "…") text))}})))

(defn- search [{:keys [query limit] :or {limit 8}} context]
  (let [exact-query (name-key query)
        query-groups (map equivalent-terms (terms query))
        matches (->> (:discoverable-tools context)
                     (keep #(score-tool exact-query query-groups %))
                     (sort-by :score)
                     (map :tool)
                     (take limit)
                     vec)]
    {:tools matches
     :activate-tools (mapv :name matches)
     :result-text (if (seq matches)
                    (str "Available on the next step.\n"
                         (str/join "\n" (map #(str (name (:name %)) " — " (:description %)) matches)))
                    "No available tools matched.")}))

(defn create-search-tool []
  (tools/create-tool
   {:description
    (tools/create-tool-description
     :tool_search
     "Find an optional tool by exact name or task. Matching tools become available on the next step."
     :category :system
     :input-schema [:map {:closed true}
                    [:query [:string {:min 1 :max 500}]]
                    [:limit {:optional true} [:int {:min 1 :max 16}]]]
     :operation :read
     :activates-tools? true)
    :validate-fn (fn [{:keys [query] :as input}]
                   (when (str/blank? query)
                     (throw (tools/validation-error "query must be non-blank" {})))
                   input)
    :execute-fn search}))
