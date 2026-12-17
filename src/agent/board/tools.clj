(ns agent.board.tools
  (:require [malli.core :as malli]
            [agent.board.store :as board]
            [agent.chat.service :as service]
            [agent.tools.core :as tools]))

(def ^:private handle [:string {:min 1 :max 32}])
(def ^:private body [:string {:min 1 :max 6000}])
(def ^:private needs [:needs {:optional true} [:vector {:max 12} :int]])
(def ^:private thread [:thread {:optional true} :int])

(def ^:private shared
  {:list_agents ["List the team, unread counts, task IDs, dependencies and results." []]
   :inbox ["Read and acknowledge the next page of messages addressed to you." []]
   :read_thread ["Read shared posts, optionally for a task ID, after a post ID. Does not acknowledge."
                 [thread [:after {:optional true} :int]]]
   :send_message ["Post to @parent, @name or @all. Questions wake peers. Answer questions explicitly. Info and progress are quiet. All posts are visible to the team."
                  [[:to handle] [:text body] thread
                   [:kind {:optional true} [:enum "info" "progress" "question" "answer" "blocked"]]]]
   :wait_for ["Call alone to end this turn and resume automatically on an unread question, answer, blockage, result or timeout. No polling."
              [[:seconds {:optional true} [:int {:min 1 :max 3600}]]]]})

(def ^:private management
  {:spawn_agent ["Start a named asynchronous research agent with a private session. Use a short lowercase handle. Optional needs are earlier task IDs. Call wait_for when ready for reports."
                 [[:agent handle] [:task body] needs]]
   :task ["List tasks, create another task for an existing agent (optional prerequisite IDs), or cancel by ID."
          [[:action [:enum "create" "list" "cancel"]] [:agent {:optional true} handle]
           [:task {:optional true} body] needs [:id {:optional true} :int]]]
   :stop_agent ["Cancel an agent and its pending work." [[:agent handle]]]})

(defn operator-input [op input]
  (let [[_ fields] (get (merge shared management) op)]
    (board/check! (and (#{:spawn_agent :stop_agent :task :send_message} op)
                       (malli/validate (into [:map {:closed true}] fields) input))
                  "Check agent, task, message and dependencies.")
    input))

(defn available [system opts env]
  (let [{:keys [submission-scope context session-id telegram-handoff-route]} opts
        owner (get-in system [:config :tools :workspace :owner])
        chat (:chat telegram-handoff-route)
        background? (:board-run? context)]
    (when (and session-id (:datasource (:store system))
               (not= false (get-in system [:config :chat :board?]))
               (= :chat (:permission-profile env))
               (or background?
                   (and (not (:tool-bundle env)) (nil? (:allowed-tools env))
                        (not-any? (or context {}) [:permissions :cron-run-id :private-worker? :delegated? :approval-id])
                        (or (= :web submission-scope)
                            (and (= :telegram submission-scope) (= "private" (:type chat))
                                 (not (:thread-id chat)) (or (nil? owner) (= owner (:id chat))))))))
      (if (:delegated? context) shared (merge shared management)))))

(defn install [system specs route]
  (reduce-kv
   (fn [sys op [description fields]]
     (update sys :tool-registry tools/register-tool
             (tools/create-tool
              {:description (tools/create-tool-description
                             op description :category :system :routing-categories #{:respond}
                             :operation (if (#{:list_agents :read_thread} op) :read :act)
                             :input-schema (into [:map {:closed true}] fields))
               :execute-fn (fn [input context]
                             (let [result (binding [board/*limits* (board/limits (:config system))]
                                            (board/invoke! (:store system) route op input context))]
                               (when (#{:spawn_agent :send_message :task :stop_agent} op)
                                 (service/emit-session-state! system (or (:board-root context) (:session-id context)) :board))
                               result))})))
   system specs))
