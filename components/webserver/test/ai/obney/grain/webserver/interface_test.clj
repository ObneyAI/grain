(ns ai.obney.grain.webserver.interface-test
  (:require [clojure.test :refer [deftest is testing]]
            [ai.obney.grain.webserver.interface :as webserver]
            [io.pedestal.http :as http]
            [io.pedestal.http.route :as route]))

(defn- port [server]
  (let [service-map (get server :ai.obney.grain.webserver.core/server)]
    (.getLocalPort (first (.getConnectors (::http/server service-map))))))

(defn- fetch
  [server path]
  (slurp (str "http://127.0.0.1:" (port server) path)))

(defn- text [body]
  (fn [_] {:status 200 :headers {"Content-Type" "text/plain"} :body body}))

(def routes
  #{["/a" :get (text "a") :route-name ::a]
    ["/b/:id" :get (fn [{:keys [path-params]}]
                     {:status 200 :headers {"Content-Type" "text/plain"} :body (:id path-params)})
     :route-name ::b]})

(deftest serves-the-supplied-routes
  (let [server (webserver/start {:http/routes routes :http/port 0 :http/join? false})]
    (try
      (is (= "a" (fetch server "/a")))
      (is (= "42" (fetch server "/b/42")))
      (finally (webserver/stop server)))))

(deftest serves-a-default-route-when-none-are-supplied
  (let [server (webserver/start {:http/port 0 :http/join? false})]
    (try
      (is (= "Hello, world!" (fetch server "/")))
      (finally (webserver/stop server)))))

(deftest routes-are-read-once-at-start
  (testing "RoutesAreFixedAtStart: serving a request never expands the routes again"
    (let [expansions (atom 0)
          expand route/expand-routes]
      (with-redefs [route/expand-routes (fn [& args] (swap! expansions inc) (apply expand args))]
        (doseq [config [{:http/routes routes} {}]]
          (let [server (webserver/start (merge {:http/port 0 :http/join? false} config))
                path (if (:http/routes config) "/a" "/")]
            (try
              (let [at-start @expansions]
                (dotimes [_ 5] (fetch server path))
                (is (= at-start @expansions)))
              (finally (webserver/stop server)))))))))

(deftest malformed-routes-fail-the-start
  (is (thrown? Throwable
               (webserver/stop
                (webserver/start {:http/routes #{["/a" :get (text "a") :route-name ::same]
                                                 ["/b" :get (text "b") :route-name ::same]}
                                  :http/port 0 :http/join? false})))))
