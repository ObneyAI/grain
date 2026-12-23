(ns bench.load
  "An HTTP/1.1 load generator for the webserver benchmark, run on the JVM
  against either runtime's server. It counts a request only once its whole
  response has been read and found to be a 200 with the expected body.

  ApacheBench is not used: it speaks HTTP/1.0, and with -k against Jetty, which
  sends no Content-Length there and closes the connection, it counts every
  request twice."
  (:require [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.io BufferedInputStream ByteArrayOutputStream InputStream]
           [java.net InetSocketAddress Socket]
           [java.util Arrays]
           [java.util.concurrent CountDownLatch]
           [java.util.concurrent.atomic AtomicLong]))

(set! *warn-on-reflection* true)

(defn- read-line* ^String [^InputStream in]
  (let [line (StringBuilder.)]
    (loop []
      (let [c (.read in)]
        (cond (neg? c) (throw (java.io.EOFException. "connection closed mid-response"))
              (= c 10) (str line)
              (= c 13) (recur)
              :else (do (.append line (char c)) (recur)))))))

(defn- read-body ^bytes [^InputStream in headers]
  (if (= "chunked" (get headers "transfer-encoding"))
    (let [out (ByteArrayOutputStream.)]
      (loop []
        (let [size (Long/parseLong (first (str/split (read-line* in) #";")) 16)]
          (.write out (.readNBytes in (int size)))
          (read-line* in)
          (when (pos? size) (recur))))
      (.toByteArray out))
    (if-let [length (get headers "content-length")]
      (.readNBytes in (Integer/parseInt length))
      (.readAllBytes in))))

(defn- read-response [^InputStream in]
  (let [status (Long/parseLong (second (str/split (read-line* in) #" ")))
        headers (loop [headers {}]
                  (let [line (read-line* in)]
                    (if (= "" line)
                      headers
                      (let [i (.indexOf line ":")]
                        (recur (assoc headers (str/lower-case (subs line 0 i))
                                      (str/lower-case (str/trim (subs line (inc i))))))))))]
    {:status status
     :body (read-body in headers)
     :close? (or (= "close" (get headers "connection"))
                 (not (or (get headers "content-length") (get headers "transfer-encoding"))))}))

(defn- connect ^Socket [port]
  (doto (Socket.)
    (.setTcpNoDelay true)
    (.setSoTimeout 30000)
    (.connect (InetSocketAddress. "127.0.0.1" (int port)) 5000)))

(defn- request-bytes ^bytes [path keep-alive?]
  (.getBytes (str "GET " path " HTTP/1.1\r\nHost: 127.0.0.1\r\nAccept: */*\r\n"
                  (when-not keep-alive? "Connection: close\r\n") "\r\n")
             "UTF-8"))

(defn- worker
  "Send requests until remaining runs out. Returns their latencies in ns, the
  failures and the connections opened."
  [port ^bytes request ^bytes expected keep-alive? ^AtomicLong remaining]
  (loop [socket nil, in nil, latencies (transient []), failures 0, connections 0]
    (if (neg? (.decrementAndGet remaining))
      (do (when socket (.close ^Socket socket))
          {:latencies (persistent! latencies) :failures failures :connections connections})
      (let [t0 (System/nanoTime)
            fresh? (nil? socket)
            [ok? socket in]
            (try
              (let [^Socket socket (or socket (connect port))
                    in (or in (BufferedInputStream. (.getInputStream socket) 16384))]
                (.write (.getOutputStream socket) request)
                (let [{:keys [status body close?]} (read-response in)
                      ok? (and (= 200 status) (Arrays/equals expected ^bytes body))]
                  (if (or close? (not keep-alive?))
                    (do (.close socket) [ok? nil nil])
                    [ok? socket in])))
              (catch java.io.IOException _
                (when socket (.close ^Socket socket))
                [false nil nil]))]
        (recur socket in
               (if ok? (conj! latencies (- (System/nanoTime) t0)) latencies)
               (if ok? failures (inc failures))
               (if fresh? (inc connections) connections))))))

(defn load!
  "Send n requests from concurrency connections. per-second counts only the
  requests that succeeded."
  [{:keys [port path n concurrency keep-alive?]}]
  (let [request (request-bytes path keep-alive?)
        expected (with-open [socket (connect port)]
                   (.write (.getOutputStream socket) (request-bytes path false))
                   (:body (read-response (BufferedInputStream. (.getInputStream socket)))))
        remaining (AtomicLong. n)
        start (CountDownLatch. 1)
        workers (doall (repeatedly concurrency
                                   #(future (.await start) (worker port request expected keep-alive? remaining))))
        t0 (System/nanoTime)
        _ (.countDown start)
        results (mapv deref workers)
        seconds (/ (- (System/nanoTime) t0) 1e9)
        latencies (long-array (sort (mapcat :latencies results)))
        succeeded (alength latencies)
        percentile (fn [p] (when (pos? succeeded)
                             (/ (aget latencies (min (dec succeeded) (int (* p succeeded)))) 1e6)))]
    {:n n :concurrency concurrency
     :per-second (/ succeeded seconds)
     :failed (reduce + (map :failures results))
     :connections (reduce + (map :connections results))
     :p50-ms (percentile 0.5) :p99-ms (percentile 0.99)}))

(defn -main [opts]
  (let [{:keys [port cases]} (edn/read-string opts)]
    (dotimes [_ 3] (load! {:port port :path "/text" :n 20000 :concurrency 8 :keep-alive? true}))
    (prn (mapv (fn [{:keys [benchmark] :as c}]
                 (assoc (load! (assoc c :port port)) :benchmark benchmark))
               cases))
    (shutdown-agents)))
