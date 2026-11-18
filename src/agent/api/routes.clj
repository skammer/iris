(ns agent.api.routes
  (:require
   [agent.api.routes.chat :as chat]
   [agent.api.routes.cron :as cron]
   [agent.api.routes.a2a :as a2a]
   [agent.api.routes.events :as events]
   [agent.api.routes.memory :as memory]
   [agent.api.routes.providers :as providers]
   [agent.api.routes.root :as root]
   [agent.api.routes.sessions :as sessions]
   [agent.api.routes.tools :as tools]
   [agent.api.routes.ui :as ui]
   [agent.api.routes.workflows :as workflows]))

(def routes
  (vec (mapcat identity
               [root/routes
                ui/routes
                a2a/routes
                sessions/routes
                chat/routes
                workflows/routes
                cron/routes
                providers/routes
                tools/routes
                events/routes
                memory/routes])))
