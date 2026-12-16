(ns bench.webserver
  "webserver: Pedestal on Jetty on the JVM, Pedestal's interceptor chain on
  ring-chez-adapter on Jolt. Serves two routes until the process is killed;
  the runner loads them with ApacheBench from outside the process."
  (:require [ai.obney.grain.webserver.interface :as webserver]
            [bench.util :as u]))

(def body (apply str (repeat 64 "0123456789abcdef")))

(defn routes []
  #{["/text" :get (fn [_] {:status 200 :headers {"Content-Type" "text/plain"} :body "ok"})
     :route-name ::text]
    ["/edn" :get (fn [_] {:status 200 :headers {"Content-Type" "application/edn"}
                          :body (pr-str {:items (vec (range 50)) :body body})})
     :route-name ::edn]})

(defn run [{:keys [port] :or {port 18080}}]
  (webserver/start {:http/port port :http/join? false :http/routes (routes)})
  (println "READY" port)
  (flush)
  @(promise))
