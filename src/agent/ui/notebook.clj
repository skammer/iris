(ns agent.ui.notebook
  "Read-only browser for workspace Markdown and background work."
  (:require [agent.cron.store :as cron]
            [agent.memory.vault.format :as note-format]
            [agent.tools.common.workspace :as workspace]
            [agent.ui.render :as ui]
            [agent.workspace.notes :as notes]
            [clojure.string :as str])
  (:import (java.time Instant ZoneId)
           (java.time.format DateTimeFormatter)))

(def ^:private glyphs
  {:book "M12 6Q7 3 2 5v14q5-2 10 1 5-3 10-1V5q-5-2-10 1v14"
   :file "M14 2H5v20h14V7l-5-5v5h5M9 12h6M9 16h6"
   :folder "M2 5h8l2 3h10v12H2z"
   :pulse "M2 12h5l3-9 4 18 3-9h5"
   :search "M17 10a7 7 0 1 1-14 0 7 7 0 0 1 14 0m-2 5 6 6"
   :clock "M3 12a9 9 0 1 1 3 7M3 5v7h7m2-5v6l4 2"
   :source "M7 6l-6 6 6 6M17 6l6 6-6 6M14 3l-4 18"
   :arrow "M9 6l6 6-6 6"})

(defn- icon [kind]
  [:svg {:width 16 :height 16 :viewBox "0 0 24 24" :fill "none" :stroke "currentColor"
         :stroke-width 1.7 :stroke-linecap "round" :stroke-linejoin "round" :aria-hidden "true"}
   [:path {:d (glyphs kind)}]])

(defn- url [tab path query]
  (str "/ui/memory?tab=" tab
       (when path (str "&note_id=" (ui/url-encode path)))
       (when (seq query) (str "&q=" (ui/url-encode query)))))

(defn- nav [tab path query active?]
  {:type "button" :class (when active? "active") :aria-pressed (str (boolean active?))
   :data-url (url tab path query)
   "data-on:click" "@get(el.dataset.url)"})

(def ^:private fixed {"MEMORY.md" "Карта памяти" "NOW.md" "Сейчас" "USER.md" "Профиль"})
(def ^:private folders {"inbox" "Входящие" "archive" "Архив" "interests" "Интересы"
                        "knowledge" "Знания" "people" "Люди" "projects" "Проекты" "journal" "Дневник"})

(defn- file-label [path]
  (let [filename (last (str/split path #"/"))]
    (if-let [[_ slug] (re-matches #"mem_[0-9a-f]{12,}-(.+)\.md" filename)]
      (str/replace slug "-" " ")
      filename)))

(defn- file-row [selected query path snippet]
  [:button.nb-file (assoc (nav "notes" path query (= selected path))
                          :title path :data-note path)
   (icon :file)
   [:span (or (fixed path) (file-label path))
    (when-let [caption (or snippet (when (or (seq query) (fixed path)) path))]
      [:small caption])]])

(defn- tree [selected paths]
  (let [groups (group-by #(first (str/split % #"/")) (filter #(str/includes? % "/") paths))]
    (for [[folder entries] (sort-by (fn [[dir]] [(case dir "inbox" 1 "archive" 2 0) dir]) groups)]
      [:details.memory-tree-folder.nb-folder
       {:open (boolean (some #{selected} entries))}
       [:summary (icon :arrow) (icon :folder) [:span (get folders folder folder)] [:small.count-badge (count entries)]]
       (for [path entries]
         [:div.nb-child (file-row selected nil path
                                  (when (> (count (str/split path #"/")) 2)
                                    (subs path 0 (str/last-index-of path "/"))))])])))

(defn- catalogue [cfg paths selected query]
  (let [search? (seq query)
        hits (when search?
               (into {} (notes/catalogue (:root cfg) query)))
        matches (if search?
                  (filter #(or (contains? hits %) (str/includes? (str/lower-case %) (str/lower-case query))) paths)
                  paths)]
    [:aside.nb-sidebar
     [:form.nb-search {"data-on:submit" "@get(el.dataset.url + '&q=' + encodeURIComponent(el.elements.q.value))"
                       :data-url (url "search" selected nil)}
      [:button {:type "submit" :aria-label "Найти"} (icon :search)]
      [:input {:type "search" :name "q" :aria-label "Поиск по имени и тексту"
               :placeholder "Поиск по памяти" :maxlength 160 :value query}]
      (when search? [:button (assoc (nav "search" selected nil false) :aria-label "Сбросить поиск") "×"])]
     [:div.nb-tree {:id (str "note-list-" (hash query))}
      [:div.nb-label (if search? "Результаты" "Файлы") [:span.count-badge (count matches)]]
      (if search?
        (if (seq matches)
          (for [path matches] (file-row selected query path (hits path)))
          [:p.nb-empty "Совпадений нет"])
        (list
         (for [path paths :when (not (str/includes? path "/"))]
           (file-row selected nil path nil))
         (when (some #(str/includes? % "/") paths) [:div.nb-label "Папки"])
         (tree selected paths)))]]))

(def ^:private timestamp
  (.withZone (DateTimeFormatter/ofPattern "dd.MM.yyyy · HH:mm") (ZoneId/of "Europe/Moscow")))

(defn- stamp [value]
  (when value
    [:time {:datetime value :title "Московское время"}
     (try (.format timestamp (Instant/parse value)) (catch Exception _ value))]))

(defn- history [cfg path]
  (try
    (let [lines (str/split-lines (workspace/call! cfg {:action "history" :path path}))]
      (if (some seq lines)
        [:ol.nb-history
         (for [line lines :let [[sha at message] (str/split line #" " 3)]]
           [:li (stamp at) [:code {:title sha} (subs sha 0 (min 8 (count sha)))] [:span message]])]
        [:p.nb-empty "Сохранённых версий пока нет"]))
    (catch Exception _ [:p.nb-empty "История Git недоступна"])))

(defn- document-body [content path paths]
  ;; Only known local note links can be translated to internal navigation.
  (let [{:keys [body frontmatter]} (note-format/parse-note-content content path)
        known (set paths)
        folder (subs path 0 (str/last-index-of (str "/" path) "/"))]
    (ui/message-content
     (str/replace (if (seq frontmatter) body content) #"(?<!!)\[([^\]\n]+)\]\(([^()\n]+\.md)\)"
                  (fn [[original label target]]
                    (if-let [dest (or (known (str folder target)) (known target))]
                      (str "[" label "](#note-" (ui/url-encode dest) ")")
                      original))))))

(defn- reader [cfg paths selected tab query]
  [:section.nb-reader
   [:header.nb-bar
    [:button.nb-mobile {:type "button" "data-on:click" "el.closest('#memory-workspace').toggleAttribute('data-browse')"
                        :aria-label "Открыть список файлов"} (icon :folder)]
    [:strong {:title selected} (if selected (file-label selected) "Нет заметок")]
    (when selected
      [:div.nb-actions.ui-segmented
       (for [[mode label glyph] [["notes" "Текст" :book] ["source" "Исходник" :source] ["history" "История" :clock]]]
         [:button (assoc (nav mode selected query (= tab mode)) :aria-label label :title label)
          (icon glyph) [:span label]])])]
   [:div.memory-browser-preview.nb-page {:id (str "note-view-" (hash [selected tab]))}
    [:div.nb-paper
     (cond
       (nil? selected) [:p.nb-empty "В каталоге памяти ещё нет Markdown-файлов"]
       (= "history" tab) (history cfg selected)
       :else
       (try
         (let [content (workspace/call! cfg {:action "read" :path selected})]
           (cond
             (= tab "source") [:pre.nb-source content]
             (str/blank? content) [:p.nb-empty "Файл пуст"]
             :else [:div.nb-prose
                    {"data-on:click" "if (evt.target.closest('a[href^=\"#note-\"]')) { evt.preventDefault(); @get('/ui/memory?tab=notes&note_id=' + evt.target.closest('a').getAttribute('href').slice(6)) }"}
                    (document-body content selected paths)]))
         (catch Exception _ [:p.nb-empty "Не удалось открыть заметку. Обновите список файлов."])))]]])

(def ^:private statuses
  {:succeeded "Готово" :failed "Ошибка" :running "В работе" :claimed "Начато"
   :cancelled "Отменено" :abandoned "Прервано" :skipped "Пропущено"})

(defn- goals [cfg]
  (try
    (let [rows (:rows (workspace/call! cfg {:action "sql_query"
                                            :sql "SELECT objective,status,next_step FROM goals ORDER BY updated_at DESC LIMIT 20"}))]
      (when (seq rows)
        [:section.nb-goals [:h3 "Цели"]
         (for [[objective status next-step] rows]
           [:details [:summary [:strong objective] [:small status]]
            [:p (or next-step "Следующий шаг не указан")]])]))
    (catch Exception _ [:p.nb-empty "Цели недоступны"])))

(defn- activity [system cfg selected query job-id]
  (let [jobs (cron/list-jobs (:store system) {:status :active})
        chosen (some #(when (= job-id (:id %)) %) jobs)
        runs (cron/list-runs (:store system) (:id chosen) 30)]
    [:section.nb-activity
     [:aside.nb-jobs
      [:h3 "Расписание" [:small "МСК"]]
      [:button.nb-job (nav "activity" selected query (nil? chosen)) "Все запуски"]
      (for [job (sort-by :next-run-at jobs)]
        [:button.nb-job (update (nav "activity" selected query (= (:id job) (:id chosen)))
                               :data-url str "&job=" (ui/url-encode (:id job)))
         [:strong (:name job)] (stamp (:next-run-at job))])
      (when-not (seq jobs) [:p.nb-empty "Нет активных задач"])
      (goals cfg)]
     [:div.nb-feed
      [:h3 (or (:name chosen) "Последние запуски") [:small "МСК"]]
      (for [{:keys [status created-at snapshot usage error output notification-status]} runs]
        [:details.nb-run
         [:summary (icon :arrow)
          [:strong (or (:name snapshot) "Задача")]
          [:span.nb-state.badge {:data-state (name status)} (get statuses status (name status))]
          (stamp created-at)]
         [:div.nb-outcome
          [:small (if-let [n (:tokens usage)] (str (ui/format-tokens n) " токенов") "Расход не указан")
           (case notification-status
             :succeeded " · Доставлено" :failed " · Ошибка доставки" :unknown " · Доставка не подтверждена" "")]
          (when (seq error) [:pre.nb-source error])
          (when (seq output) [:pre.nb-source output])]])
      (when-not (seq runs) [:p.nb-empty "Запусков пока нет"])]]))

(defn fragment [system cfg {:keys [tab note-id query job]}]
  (let [paths (notes/catalogue (:root cfg) nil)
        paths (sort-by #(get {"MEMORY.md" 0 "NOW.md" 1 "USER.md" 2} % 3) paths)
        selected (or (some #{note-id} paths) (first paths))
        mode (if (#{"source" "history" "activity"} tab) tab "notes")
        query (str/trim (or query ""))
        activity? (= "activity" mode)]
    (ui/render
     [:section#memory-workspace.memory-workspace.nb
      (cond-> (ui/refresh-on-return (str (url mode selected query)
                                         (when (and activity? job) (str "&job=" (ui/url-encode job)))))
        (= tab "search") (assoc :data-browse "true"))
      [:header.nb-head
       [:h2 "Память"]
       [:nav.ui-segmented {:aria-label "Разделы памяти"}
        [:button (nav "notes" selected query (not activity?)) (icon :book) "Заметки"]
        [:button (nav "activity" selected query activity?) (icon :pulse) "Фоновая работа"]]]
      (if activity?
        (activity system cfg selected query job)
        [:div.nb-layout
         (catalogue cfg paths selected query)
         (reader cfg paths selected mode query)])])))
