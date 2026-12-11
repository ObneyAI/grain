(ns bench.util
  "Timing and recording shared by every benchmark. The same code runs on the
  JVM and on Jolt; each result records which runtime produced it."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]))

(def runtime #?(:jolt :jolt :clj :jvm))

(def ^:dynamic *out-file*
  "Results are appended to this file, one EDN map per line, as they are
  measured, so a benchmark that fails later keeps what it already measured."
  nil)

(defn record!
  [m]
  (let [m (assoc m :runtime runtime)]
    (prn m)
    (flush)
    (when *out-file*
      (spit *out-file* (str (pr-str m) "\n") :append true))
    m))

(defn now-ns ^long [] (System/nanoTime))

(defn elapsed-ms [^long t0] (/ (- (System/nanoTime) t0) 1e6))

(defmacro timed
  "Evaluate body; answer [result elapsed-ms]."
  [& body]
  `(let [t0# (System/nanoTime)
         r# (do ~@body)]
     [r# (elapsed-ms t0#)]))

(defn throughput!
  "Record a bulk run: n units of work in ms milliseconds."
  [component benchmark n ms & {:as extra}]
  (record! (merge {:component component :benchmark benchmark :kind :throughput
                   :n n :ms ms :per-second (/ n (/ ms 1000.0))}
                  extra)))

(defn- median [xs]
  (let [v (vec (sort xs))] (nth v (quot (count v) 2))))

(defn micro!
  "Call f repeatedly: warm up for warmup-ms, then take samples of about
  sample-ms each. Record the median sample's nanoseconds per call."
  [component benchmark f & {:keys [warmup-ms sample-ms samples]
                            :or {warmup-ms 3000 sample-ms 1000 samples 5}}]
  (let [deadline (+ (now-ns) (* warmup-ms 1000000))]
    (while (< (now-ns) deadline) (f)))
  (let [per-call
        (vec (for [_ (range samples)]
               (let [t0 (now-ns)
                     end (+ t0 (* sample-ms 1000000))]
                 (loop [calls 0]
                   (if (< (now-ns) end)
                     (do (f) (recur (inc calls)))
                     (/ (double (- (now-ns) t0)) (max 1 calls)))))))]
    (record! {:component component :benchmark benchmark :kind :micro
              :ns-per-op (median per-call) :samples per-call})))

(defn percentile [sorted-v p]
  (nth sorted-v (min (dec (count sorted-v))
                     (int (Math/floor (* p (count sorted-v)))))))

(defn latency!
  "Call f n times, timing each call. Record calls per second and the p50, p99
  and maximum latency in microseconds."
  [component benchmark n f & {:as extra}]
  (let [t0 (now-ns)
        lat (long-array n)]
    (dotimes [i n]
      (let [s (now-ns)]
        (f i)
        (aset lat i (- (now-ns) s))))
    (let [ms (elapsed-ms t0)
          v (vec (sort (seq lat)))]
      (record! (merge {:component component :benchmark benchmark :kind :latency
                       :n n :ms ms :per-second (/ n (/ ms 1000.0))
                       :p50-us (/ (percentile v 0.50) 1e3)
                       :p99-us (/ (percentile v 0.99) 1e3)
                       :max-us (/ (peek v) 1e3)}
                      extra)))))

(defn delete-tree! [path]
  (let [f (io/file path)]
    (when (.exists f)
      (doseq [child (reverse (file-seq f))]
        (.delete ^java.io.File child)))))

(defn read-results [path]
  (with-open [r (java.io.PushbackReader. (io/reader path))]
    (loop [acc []]
      (let [x (edn/read {:eof ::eof} r)]
        (if (= ::eof x) acc (recur (conj acc x)))))))
