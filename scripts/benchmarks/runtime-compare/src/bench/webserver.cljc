(ns bench.webserver
  "webserver: Pedestal on Jetty on the JVM, Pedestal's interceptor chain on
  ring-chez-adapter on Jolt. Serves until the process is killed; the runner
  loads it from another process (see bench.load)."
  (:require [ai.obney.grain.webserver.interface :as webserver]
            [bench.util :as u]))

(def body (apply str (repeat 64 "0123456789abcdef")))

(defn extra-routes
  "n more routes, as an application of some size has."
  [n]
  (for [i (range n)]
    [(str "/extra/" i "/:id") :get (fn [_] {:status 200 :body "extra"})
     :route-name (keyword "extra" (str "route-" i))]))

(defn routes []
  #{["/text" :get (fn [_] {:status 200 :headers {"Content-Type" "text/plain"} :body "ok"})
     :route-name ::text]
    ["/edn" :get (fn [_] {:status 200 :headers {"Content-Type" "application/edn"}
                          :body (pr-str {:items (vec (range 50)) :body body})})
     :route-name ::edn]})

(defn run [{:keys [port extra] :or {port 18080 extra 0}}]
  (webserver/start {:http/port port :http/join? false :http/routes (into (routes) (extra-routes extra))})
  (println "READY" port)
  (flush)
  @(promise))
