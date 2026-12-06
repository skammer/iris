(ns agent.cron.office-report
  "One Home Assistant snapshot, one retained sample, and a deterministic daily report."
  (:require [agent.runtime.cancel :as cancel]
            [agent.tools.core :as tools]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import (java.time Instant ZoneId)
           (java.time.format DateTimeFormatter)))

(def ^:private sensors
  [[[:plants :plant-a :soil_moisture_pct] "sensor.plant_a_soil_moisture"]
   [[:plants :plant-a :temperature_c] "sensor.plant_a_temperature"]
   [[:plants :plant-a :battery_pct] "sensor.plant_a_battery"]
   [[:plants :plant-b :soil_moisture_pct] "sensor.plant_b_humidity"]
   [[:plants :plant-b :temperature_c] "sensor.plant_b_temperature"]
   [[:plants :plant-b :battery_pct] "sensor.plant_b_battery"]
   [[:climate :temperature_c] "sensor.room_temperature"]
   [[:climate :humidity_pct] "sensor.room_humidity"]])

(def ^:private months ["янв" "фев" "мар" "апр" "мая" "июн" "июл" "авг" "сен" "окт" "ноя" "дек"])

(defn- samples [file]
  (when (.isFile file)
    (when (> (.length file) (* 4 1024 1024))
      (throw (ex-info "Office report JSONL exceeds 4 MiB" {:type :office-log-too-large})))
    (with-open [r (io/reader file)]
      (into [] (keep (fn [line]
                       (try
                         (json/parse-string-strict line true)
                         (catch com.fasterxml.jackson.core.JsonProcessingException _ nil))))
            (line-seq r)))))

(defn- measurement [value]
  (when-some [parsed (when (some? value) (parse-double (str value)))]
    (when (Double/isFinite parsed) parsed)))

(defn- sample! [system run time cancellation]
  (let [response (tools/execute-tool
                  (:tool-registry system) :homeassistant
                  {:action :get_states :entity_ids (mapv second sensors)}
                  {:permissions #{:homeassistant} :request-id (:request-id run)
                   :cancellation-token cancellation})
        states (into {} (map (juxt :entity_id :state)) (get-in response [:body :entities]))]
    (when-not (some (comp measurement val) states)
      (throw (ex-info "Датчики офиса не вернули измерений" {:type :office-no-measurements})))
    (reduce (fn [sample [path entity]] (assoc-in sample path (measurement (get states entity))))
            {:timestamp (.format time DateTimeFormatter/ISO_OFFSET_DATE_TIME) :run_id (:id run)}
            sensors)))

(defn- amount [value unit]
  (if (number? value)
    (str (.toPlainString (.stripTrailingZeros (.setScale (bigdec value) 1 java.math.RoundingMode/HALF_UP))) unit)
    "—"))

(defn- delta [current previous]
  (when (and (number? current) (number? previous))
    (/ (Math/round (* 10.0 (- current previous))) 10.0)))

(defn- trend [change unit steady]
  (cond
    (nil? change) "—"
    (zero? change) steady
    (pos? change) (str "↑ +" (amount change unit))
    :else (str "↓ " (amount change unit))))

(defn- plant-row [label plant previous]
  (let [{:keys [soil_moisture_pct temperature_c battery_pct]} plant
        moisture (delta soil_moisture_pct (:soil_moisture_pct previous))
        heat (delta temperature_c (:temperature_c previous))
        battery (delta battery_pct (:battery_pct previous))
        movement (cond
                   (and battery (neg? battery)) (str "🔋 " (amount battery "%") " садится")
                   (and moisture (not (zero? moisture))) (trend moisture "%" "▸ стабильно")
                   (some? heat) (trend heat "°C" "▸ стабильно")
                   :else (trend moisture "%" "▸ стабильно"))]
    (str "| " label " | " (amount soil_moisture_pct "%") " | " (amount temperature_c "°C")
         " | " (amount battery_pct "%") " | " movement " |\n")))

(defn- report [time current previous]
  (let [climate (:climate current)
        old-climate (:climate previous)
        soil (get-in current [:plants :plant-a :soil_moisture_pct])
        diff (delta soil (get-in previous [:plants :plant-a :soil_moisture_pct]))
        low (keep (fn [[key label]]
                    (when-let [battery (get-in current [:plants key :battery_pct])]
                      (when (<= battery 20) (str label " " (amount battery "%")))))
                  [[:plant-a "растение А"] [:plant-b "растение Б"]])
        missing (keep (fn [[path entity]] (when (nil? (get-in current path)) entity)) sensors)
        opening (nth ["По растениям" "На подоконнике" "Наблюдение" "Сводка"
                      "Заметка на сегодня" "Для ухода"] (mod (.toEpochDay (.toLocalDate time)) 6))]
    (str "**🌿 Растения — " (.getDayOfMonth time) " " (nth months (dec (.getMonthValue time))) ", "
         (.format time (DateTimeFormatter/ofPattern "HH:mm")) " МСК**\n\n"
         "| Растение | 💧 | 🌡️ | 🔋 | Тренд |\n|---|---:|---:|---:|:---|\n"
         (plant-row "Растение А" (get-in current [:plants :plant-a]) (get-in previous [:plants :plant-a]))
         (plant-row "Растение Б" (get-in current [:plants :plant-b]) (get-in previous [:plants :plant-b]))
         "\n**🏢 Климат**\n\n| Параметр | Значение | vs вчера |\n|---|---|---|\n"
         "| 🌡️ Температура | " (amount (:temperature_c climate) "°C") " | "
         (trend (delta (:temperature_c climate) (:temperature_c old-climate)) "°C" "▸ без изменений") " |\n"
         "| 💧 Влажность | " (amount (:humidity_pct climate) "%") " | "
         (trend (delta (:humidity_pct climate) (:humidity_pct old-climate)) "%" "▸ без изменений") " |\n\n"
         "**Вывод:** " opening " — "
         (cond
           (nil? diff) "сравнение влажности грунта пока недоступно."
           (neg? diff) (str "грунт растения А суше на " (amount (- diff) " п.п.") " Проверьте перед поливом.")
           (pos? diff) (str "влажность грунта выросла на " (amount diff " п.п."))
           :else "влажность грунта без изменений.")
         (if (seq low) (str " Низкий заряд: " (str/join ", " low) ".") " Проверьте изменения климата в таблице.")
         (when (seq missing) (str "\n\nНет данных: " (str/join ", " missing) ".")))))

(defn run-report! [system run directory cancellation]
  (let [dir (io/file directory)
        _ (when-not (.isAbsolute dir)
            (throw (ex-info "Office report requires an absolute log directory" {:type :invalid-cron-path})))
        time (.atZone (Instant/parse (:scheduled-for run)) (ZoneId/of "UTC+03:00"))
        today (.toLocalDate time)
        log-file #(io/file dir (str "ha-report-" % ".jsonl"))
        file (log-file today)
        previous (peek (samples (log-file (.minusDays today 1))))
        existing (some #(when (= (:id run) (:run_id %)) %) (samples file))
        current (or existing (sample! system run time cancellation))]
    (when-not existing
      (cancel/throw-if-cancelled! {:cancellation-token cancellation})
      (.mkdirs dir)
      (spit file (str (json/generate-string current) "\n") :append true))
    (report time current previous)))
