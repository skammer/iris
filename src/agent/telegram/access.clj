(ns agent.telegram.access
  "Shared checks for incoming events and work delayed across a policy change.")

(defn bot-id [token]
  (or (second (re-find #"^(\d+):" (or token ""))) "default"))

(defn- member? [ids id]
  (and (some? id) (contains? (set (map str ids)) (str id))))

(defn allowed? [{:keys [allowlist]} user-id chat-id]
  (or (true? (:allow-all? allowlist))
      (member? (:user-ids allowlist) user-id)
      (member? (:chat-ids allowlist) chat-id)))

(defn approver? [config route actor]
  (let [reviewers (get-in config [:allowlist :approver-user-ids])]
    (if (seq reviewers)
      (member? reviewers actor)
      (and (some? actor) (= (str actor) (:user-id route))))))

(defn authorized-route? [config route]
  (and (= (bot-id (:bot-token config)) (:bot-id route))
       (allowed? config (:user-id route) (get-in route [:chat :id]))))
