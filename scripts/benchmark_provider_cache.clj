(ns benchmark-provider-cache
  "Measure three cold/warm prefix pairs on one configured provider and model.
   Offline: clojure -M scripts/benchmark_provider_cache.clj --fixture
   Live: clojure -M scripts/benchmark_provider_cache.clj --live PROVIDER [MODEL]
   Missing cache counters or content deltas print nil. A provider may miss the
   warm cache, and first-visible-ms includes transport and provider queueing."
  (:require [agent.config :as config]
            [agent.llm.core :as llm]
            [agent.llm.service :as service]
            [cheshire.core :as json]
            [clj-http.client :as http]
            [clojure.string :as str])
  (:import (java.io ByteArrayInputStream)
           (java.util UUID)))

(defn- elapsed-ms [start]
  (/ (- (System/nanoTime) start) 1e6))

(defn- measure [client model session prefix phase]
  (let [first-visible (atom nil)
        start (System/nanoTime)]
    (try
      (let [{:keys [content usage]}
            (llm/invoke client {:model model :session-id session :max-retries 0 :max-tokens 128
                                :messages [{:role "system" :content prefix}
                                           {:role "user" :content (str "Reply with exactly OK. Request tag " (name phase) ".")}]
                                :on-content-delta (fn [text]
                                                    (when-not (str/blank? text)
                                                      (compare-and-set! first-visible nil (elapsed-ms start))))})]
        {:phase phase
         :status :ok
         :task-complete? (= "OK" (str/trim (or content "")))
         :input-tokens (:prompt-tokens usage)
         :cache-read-tokens (:cache-read-tokens usage)
         :cache-write-tokens (:cache-write-tokens usage)
         :first-visible-ms @first-visible
         :total-ms (elapsed-ms start)})
      (catch Exception error
        (let [status (:status (ex-data error))]
          (cond-> {:phase phase :status :error :total-ms (elapsed-ms start)}
            (integer? status) (assoc :http-status status)))))))

(defn- benchmark [llm-config provider model pairs]
  (let [{:keys [model]} (service/resolve-provider-selection llm-config {:provider provider :model model})]
    (when-not (and (contains? (:providers llm-config) provider) (not (str/blank? model)))
      (throw (ex-info "Provider and model must be configured" {})))
    (let [client (service/create-llm-provider-with-override
                  (assoc llm-config :fallbacks []) {:provider provider :model model})]
      (vec (for [pair (range 1 (inc pairs))
                 :let [session (str (UUID/randomUUID))
                       prefix (str "Synthetic catalog for benchmark " session "\n"
                                   (apply str (for [i (range 420)]
                                                (str "Entry " i " lists archived sample materials for the training catalog.\n"))))]
                 phase [:cold :warm]]
             (assoc (measure client model session prefix phase)
                    :pair pair :provider provider :model model))))))

(defn- fixture []
  (let [requests (atom [])
        llm-config {:active-provider :fixture
                    :providers {:fixture {:type :openai-compatible :model "fixture-model"
                                          :base-url "http://127.0.0.1:1"}}}
        rows (with-redefs [http/post
                           (fn [_ {:keys [body]}]
                             (let [request (json/parse-string body true)
                                   warm? (= 2 (count (swap! requests conj request)))
                                   usage {:prompt_tokens 5100 :completion_tokens 1 :total_tokens 5101
                                          :prompt_tokens_details {:cached_tokens (if warm? 5000 0)
                                                                  :cache_write_tokens (if warm? 0 5000)}}
                                   sse (str "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"thinking\"}}]}\n\n"
                                            "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"}}]}\n\n"
                                            "data: " (json/generate-string {:usage usage}) "\n\n"
                                            "data: [DONE]\n\n")]
                               {:status 200 :headers {"Content-Type" "text/event-stream"}
                                :body (ByteArrayInputStream. (.getBytes sse "UTF-8"))}))]
               (benchmark llm-config :fixture nil 1))
        [cold warm] @requests]
    (when-not (and (= 2 (count @requests))
                   (= (:user cold) (:user warm))
                   (= (first (:messages cold)) (first (:messages warm)))
                   (not= (last (:messages cold)) (last (:messages warm)))
                   (= [[0 5000] [5000 0]] (mapv (juxt :cache-read-tokens :cache-write-tokens) rows))
                   (every? #(and (:task-complete? %) (number? (:first-visible-ms %))) rows))
      (throw (ex-info "Provider cache fixture failed" {})))
    rows))

(defn- run [args]
  (let [[mode provider model & extra] args
        rows (cond
               (= args ["--fixture"]) (fixture)
               (and (= mode "--live") provider (empty? extra))
               (benchmark (config/llm-config (config/load-config)) (keyword provider) model 3)
               :else (throw (ex-info "Supply --fixture or --live PROVIDER [MODEL]" {})))]
    (run! prn rows)
    (if (every? #(= :ok (:status %)) rows) 0 1)))

(System/exit
 (try
   (run (vec *command-line-args*))
   (catch Exception _
     (binding [*out* *err*]
       (println "Provider cache benchmark could not start. Use --fixture or --live PROVIDER [MODEL]."))
     2)))
