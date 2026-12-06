(ns agent.cron.fixed-jobs-test
  (:require [agent.cron.fixed-jobs :as fixed]
            [agent.cron.office-report :as office]
            [agent.llm.instrumented :as llm]
            [agent.persistence.sqlite :as sqlite]
            [agent.tools.core :as tools]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]])
  (:import (java.nio.file Files)
           (java.time ZonedDateTime)))

(defn- temp-directory []
  (.toFile (Files/createTempDirectory "iris-fixed-cron-" (make-array java.nio.file.attribute.FileAttribute 0))))

(defn- clean! [dir]
  (doseq [file (reverse (file-seq dir))] (io/delete-file file true)))

(deftest codex-report-keeps-format-and-detects-a-new-reset
  (let [source (str "## Latest Codex limit reset\n\n"
                    "**4 days ago** · `2026-12-03T07:47:17.000Z` · Regular reset\n\n"
                    "## Current status\n\n"
                    "- **Resets:** 76\n- **Avg. reset interval:** 5.9d\n"
                    "## Announcements\n")
        time (ZonedDateTime/parse "2026-12-06T10:00:00+03:00[Europe/Moscow]")
        same (fixed/codex-report source time {:output "<sub>Последний ресет: 03.12.2026, 10:47 МСК · 2 дня</sub>"})
        fresh (fixed/codex-report source time {:usage {:source-reset-at "2026-12-02T04:44:12Z"}})]
    (is (str/starts-with? (:content same) "# 2 дня с последнего ресета"))
    (is (str/includes? (:content same) "03.12.2026, 10:47 МСК"))
    (is (str/includes? (:content same) "Средний интервал: 6 дней"))
    (is (not (str/includes? (:content same) "Новый ресет")))
    (is (str/includes? (:content fresh) "Новый ресет с прошлой проверки"))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"структура изменилась"
                          (fixed/codex-report "# Unexpected" time nil)))))

(deftest office-report-reads-once-and-retains-one-sample-per-run
  (let [dir (temp-directory)
        requests (atom [])
        run {:id "office-run-1" :request-id "office-run-1" :scheduled-for "2026-12-07T06:00:00Z"}
        yesterday (io/file dir "ha-report-2026-12-06.jsonl")]
    (try
      (spit yesterday (json/generate-string {:plants {:dratsena {:soil_moisture_pct 75}}
                                             :climate {:temperature_c 19}}))
      (with-redefs [tools/execute-tool
                    (fn [_ tool input _]
                      (swap! requests conj [tool input])
                      {:body {:entities [{:entity_id "sensor.dratsena_soil_moisture" :state "70.0"}
                                         {:entity_id "sensor.dratsena_battery" :state "10"}
                                         {:entity_id "sensor.gradusnik_temperature" :state "19.5"}]}})]
        (let [result (office/run-report! {} run (.getAbsolutePath dir) (atom false))]
          (is (str/includes? result "грунт драцены суше на 5 п.п."))
          (is (str/includes? result "↑ +0.5°C"))
          (is (str/includes? result "Низкий заряд: драцена 10%"))
          (is (str/includes? result "Нет данных:"))
          (is (= result (office/run-report! {} run (.getAbsolutePath dir) (atom false))))
          (is (= 1 (count @requests)))
          (is (= 8 (count (get-in @requests [0 1 :entity_ids]))))
          (is (= 1 (count (str/split-lines (slurp (io/file dir "ha-report-2026-12-07.jsonl"))))))))
      (finally (clean! dir)))))

(deftest daily-note-uses-the-completed-moscow-day-and-appends-once
  (let [dir (temp-directory)
        store (sqlite/create-store {:path (str (io/file dir "agent.db"))})
        responses (atom ["## Новости\nнет данных\n\n## Что случилось за день\nтихий день\n\n## Общение с Максимом\nнет данных\n\n## Мысли и мудрости\nБывают тихие дни."
                         "## Что случилось за день\nДобавилась новая задача."])
        run {:id "daily-1" :trigger :scheduled :scheduled-for "2026-12-06T21:00:00Z"
             :snapshot {:fixed-job {:kind :daily-note :vault-dir (.getAbsolutePath dir)
                                    :sync-command ["/usr/bin/true"]}}}
        file (io/file dir "daily/2026-12-06.md")]
    (try
      (with-redefs [llm/invoke-with-telemetry! (fn [_ _ _ opts _]
                                               (is (not (contains? opts :tools)))
                                               (let [content (first @responses)]
                                                 (swap! responses rest)
                                                 {:content content :stop-reason "stop"}))]
        (let [first (fixed/execute! {:store store} run nil (atom false) 5000)
              original (slurp file)
              second-run (assoc run :id "daily-2")]
          (is (str/includes? (:content first) "06.12 создана"))
          (is (str/includes? (:content (fixed/execute! {:store store} second-run nil (atom false) 5000)) "дополнена"))
          (let [updated (slurp file)]
            (is (str/starts-with? updated original))
            (is (str/includes? updated "Добавилась новая задача."))
            (fixed/execute! {:store store} second-run nil (atom false) 5000)
            (is (= updated (slurp file)))
            (is (empty? @responses)))))
      (finally (sqlite/close-store! store) (clean! dir)))))
