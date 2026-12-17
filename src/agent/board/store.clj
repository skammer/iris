(ns agent.board.store
  "One discussion per root session. Actor identity always comes from the executing session."
  (:require [agent.persistence.sqlite.common :as db]
            [agent.persistence.sqlite.sessions.queries :as queries]
            [agent.tools.core :as tools]
            [clojure.string :as str]))

(def defaults {:max-agents 8 :max-pending 24 :max-steps 12 :max-turns 48
               :max-tokens 500000 :lease-seconds 900 :wait-seconds 600})

(defn limits [config]
  (merge defaults (select-keys (get-in config [:chat :agents]) (keys defaults))))

(def ^:dynamic *limits* defaults)

(defn check! [ok message]
  (when-not ok (throw (tools/validation-error message {}))))

(defn one [c sql & args] (db/select-one c (into [sql] args) identity))
(defn rows [c sql & args] (db/select-many c (into [sql] args) identity))
(defn exec! [c sql & args] (db/execute! c (into [sql] args)))
(defn member [c sid] (one c "SELECT * FROM board_members WHERE sid=?" sid))
(defn- address [s] (let [h (str/replace-first (or s "") #"^@" "")]
                     (if (= h "parent") "root" h)))
(defn- recipient! [c root h]
  (check! (one c "SELECT sid FROM board_members WHERE root=? AND handle=? AND stopped=0" root h)
          "Unknown or stopped agent. Check list_agents."))
(defn- clip [s n] (subs (str s) 0 (min n (count (str s)))))

(defn post! [c root sender recipient kind thread body]
  (exec! c "INSERT INTO board_posts(root,sender,recipient,kind,thread,body,created) VALUES(?,?,?,?,?,?,?)"
         root sender recipient kind thread (clip body 6000) (db/now-str))
  (:id (one c "SELECT last_insert_rowid() id")))

(defn roster [c root]
  (rows c "SELECT m.handle,m.sid,m.turns,m.tokens,
             CASE WHEN m.stopped THEN 'stopped' WHEN j.request IS NOT NULL THEN 'running'
                  WHEN m.waiting IS NOT NULL THEN 'waiting' ELSE 'idle' END state,
             (SELECT count(*) FROM board_posts p WHERE p.root=m.root AND p.recipient IN (m.handle,'all')
               AND p.sender<>m.handle AND p.id>m.cursor) unread
           FROM board_members m LEFT JOIN board_jobs j ON j.sid=m.sid WHERE m.root=? ORDER BY m.rowid" root))

(defn- tasks [c root]
  (rows c "SELECT id,owner,state,substr(task,1,200) task,substr(result,1,300) result,
                 (SELECT group_concat(needs) FROM board_needs WHERE task=t.id) needs
            FROM board_tasks t WHERE root=? ORDER BY id DESC LIMIT 30" root))

(defn snapshot [store sid]
  (when (:datasource store)
    (db/with-connection store
      (fn [c]
        (when-let [root (:root (member c sid))]
          {:agents (roster c root) :tasks (tasks c root)
           :posts (rows c "SELECT id,sender,recipient,kind,thread,substr(body,1,260) body FROM board_posts
                           WHERE root=? ORDER BY id DESC LIMIT 12" root)})))))

(defn unread [c {:keys [root handle cursor]}]
  (rows c "SELECT id,sender,recipient,kind,thread,body FROM board_posts
           WHERE root=? AND recipient IN (?,'all') AND sender<>? AND id>? ORDER BY id LIMIT 12"
        root handle handle cursor))

(defn advance! [c sid posts]
  (when-let [id (:id (last posts))]
    (exec! c "UPDATE board_members SET cursor=max(cursor,?) WHERE sid=?" id sid)))

(defn- add-task! [c root h task needs]
  (recipient! c root h)
  (check! (not (str/blank? task)) "Provide a task.")
  (check! (< (:n (one c "SELECT count(*) n FROM board_tasks WHERE root=? AND state IN ('ready','waiting','claimed','blocked')" root)) (:max-pending *limits*))
          "Too many pending tasks.")
  (exec! c "INSERT INTO board_tasks(root,owner,task,state) VALUES(?,?,?,?)"
         root h task (if (seq needs) "waiting" "ready"))
  (let [id (:id (one c "SELECT last_insert_rowid() id"))]
    ;; New tasks can depend only on older IDs, so cycles are impossible.
    (doseq [n (distinct needs)]
      (check! (one c "SELECT id FROM board_tasks WHERE root=? AND id=? AND id<?" root n id) "Unknown dependency.")
      (exec! c "INSERT INTO board_needs VALUES(?,?)" id n))
    {:agent h :task-id id :post-id (post! c root "root" h "task" id task)}))

(defn- spawn! [c root h task needs request-id]
  (check! (and (re-matches #"[a-z][a-z0-9_-]{0,30}" h) (not (#{"root" "all" "parent"} h))) "Invalid agent handle.")
  (check! (not (one c "SELECT sid FROM board_members WHERE root=? AND handle=?" root h)) "Handle already exists. Use task.")
  (check! (<= (count (roster c root)) (:max-agents *limits*)) "Agent limit reached.")
  (let [sid (db/uuid-str)]
    (db/execute! c (queries/create-session-sqlvec
                    {:id sid :title (str "@" h " · " (clip task 60)) :kind "chat" :created_at (db/now-str)
                     :metadata_json (db/json-string {:session-role :subagent :parent-session-id root
                                                     :parent-request-id request-id :board-handle h})}))
    (exec! c "INSERT INTO board_members(root,handle,sid) VALUES(?,?,?)" root h sid)
    (assoc (add-task! c root h task needs) :session-id sid)))

(defn- command! [c {:keys [sid root handle] :as actor} request-id op
                 {:keys [agent task needs to kind text thread after seconds action id]}]
  (let [h (address (or agent to))
        parent? (= sid root)]
    (when (and (= op :task) (= action "cancel"))
      (check! (pos-int? id) "Provide a task ID."))
    (when (#{:spawn_agent :stop_agent :task} op) (check! parent? "Only the parent manages tasks."))
    (when thread (check! (one c "SELECT id FROM board_tasks WHERE root=? AND id=?" root thread) "Unknown task thread."))
    (case op
      :spawn_agent (spawn! c root h task needs request-id)
      :list_agents {:agents (roster c root) :tasks (tasks c root)}
      :task
      (case action
        "list" {:tasks (tasks c root)}
        "create" (do (check! (not= h "root") "Assign a child.") (add-task! c root h task needs))
        "cancel" (do (check! (pos? (exec! c "UPDATE board_tasks SET state='cancelled' WHERE root=? AND id=?
                                             AND state IN ('waiting','ready','claimed','blocked')" root id))
                             "Task not active.")
                     (let [owner (:owner (one c "SELECT owner FROM board_tasks WHERE id=?" id))]
                       (exec! c "UPDATE board_members SET waiting=NULL WHERE root=? AND handle=? AND NOT EXISTS
                                 (SELECT 1 FROM board_tasks WHERE root=? AND owner=? AND state='blocked')" root owner root owner))
                     {:cancelled id}))
      :stop_agent
      (do (check! (not= h "root") "Cannot stop the parent.")
          (recipient! c root h)
          (exec! c "UPDATE board_members SET stopped=1,waiting=NULL WHERE root=? AND handle=?" root h)
          (post! c root "root" h "info" nil "Stopped by parent.")
          (exec! c "UPDATE board_tasks SET state='cancelled' WHERE root=? AND owner=? AND state IN ('ready','waiting','claimed','blocked')" root h)
          {:stopped h})
      :send_message
      (let [k (or kind "info")
            topic (or thread (:task (one c "SELECT task FROM board_jobs WHERE sid=?" sid)))]
        (check! (and (not= h handle) (not (str/blank? text))) "Address another agent with a nonempty message.")
        (if (= h "all") (check! (= k "info") "Broadcasts are informational only.") (recipient! c root h))
        (check! (not (one c "SELECT id FROM board_posts WHERE root=? AND sender=? AND recipient=? AND kind=? AND body=?
                             AND id IN (SELECT id FROM board_posts WHERE root=? ORDER BY id DESC LIMIT 12)"
                          root handle h k text root)) "Repeated message.")
        {:post-id (post! c root handle h k topic text)})
      :read_thread {:posts (rows c "SELECT * FROM board_posts WHERE root=? AND id>? AND (? IS NULL OR thread=?) ORDER BY id LIMIT 12"
                                 root (or after 0) thread thread)}
      :inbox (let [posts (unread c actor)] (advance! c sid posts) {:posts posts :cursor (or (:id (last posts)) (:cursor actor))})
      :wait_for
      (do (check! (< (:turns actor) (:max-turns *limits*)) "Wait budget exhausted. Report remaining gaps.")
          (check! (one c "SELECT sid FROM board_members WHERE root=? AND sid<>root" root) "No agents to wait for.")
          (exec! c "UPDATE board_members SET waiting=?,deadline=? WHERE sid=?" request-id
                 (+ (System/currentTimeMillis) (* 1000 (or seconds (:wait-seconds *limits*)))) sid)
          {:parked true}))))

(defn cancel-team!
  "Cancel outstanding work without deleting the discussion. Fence workers before signalling them."
  [store root]
  (when (and root (:datasource store))
    (db/with-transaction store
      (fn [c]
        (when (one c "SELECT sid FROM board_members WHERE root=?" root)
          (let [n (exec! c "UPDATE board_tasks SET state='cancelled' WHERE root=?
                            AND state IN ('ready','waiting','claimed','blocked')" root)
                waits (exec! c "UPDATE board_members SET waiting=NULL WHERE root=? AND waiting IS NOT NULL" root)
                jobs (exec! c "UPDATE board_jobs SET until_ms=0 WHERE sid IN (SELECT sid FROM board_members WHERE root=?)" root)]
            (exec! c "UPDATE board_members SET cursor=coalesce((SELECT max(id) FROM board_posts WHERE root=?),0)
                      WHERE root=? AND sid<>root" root root)
            (pos? (+ n waits jobs))))))))

(defn invoke! [store route op input {:keys [session-id request-id tool-step tool-call-id delegated? board-run?]}]
  (db/with-transaction store
    (fn [c]
      (when-not delegated?
        (exec! c "INSERT OR IGNORE INTO board_members(root,handle,sid,route) VALUES(?,'root',?,?)"
               session-id session-id (db/json-string route)))
      (let [{:keys [root stopped] :as actor} (member c session-id)
            key (pr-str [request-id tool-step tool-call-id op])]
        (check! (and actor (zero? stopped) (= (boolean delegated?) (not= root session-id))) "Invalid board scope.")
        (when (or delegated? board-run?)
          (check! (one c "SELECT j.sid FROM board_jobs j LEFT JOIN board_tasks t ON t.id=j.task
                         WHERE j.sid=? AND j.request=? AND j.until_ms>? AND (j.task IS NULL OR t.state='claimed')"
                       session-id request-id (System/currentTimeMillis)) "Agent lease expired."))
        (when (and (not delegated?) (not board-run?) (= op :wait_for))
          (exec! c "UPDATE board_members SET route=? WHERE sid=?" (db/json-string route) session-id))
        (if-let [old (:response (one c "SELECT response FROM board_calls WHERE root=? AND call_key=?" root key))]
          (db/parse-json-string old)
          (let [result (command! c actor request-id op input)]
            (when-not (#{:list_agents :read_thread} op)
              (exec! c "INSERT INTO board_calls VALUES(?,?,?)" root key (db/json-string result)))
            result))))))
