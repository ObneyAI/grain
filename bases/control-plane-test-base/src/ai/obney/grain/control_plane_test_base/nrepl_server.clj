(ns ai.obney.grain.control-plane-test-base.nrepl-server
  "The node's nREPL server, which live-test.clj drives the node through."
  (:require [nrepl.server :as nrepl]))

(defn start
  "Start an nREPL server on port, reachable from outside the container."
  [port]
  (nrepl/start-server :bind "0.0.0.0" :port port))

(defn stop [server]
  (nrepl/stop-server server))
