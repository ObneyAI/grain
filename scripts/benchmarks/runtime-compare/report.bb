#!/usr/bin/env bb
;; Pair each JVM result with its Jolt counterpart and print a Markdown table.
;;
;;   bb report.bb results.edn
(require '[clojure.edn :as edn]
         '[clojure.string :as str])

(def rows
  (with-open [r (java.io.PushbackReader. (clojure.java.io/reader (first *command-line-args*)))]
    (loop [acc []]
      (let [x (edn/read {:eof ::eof :readers {'object (fn [_] nil)}} r)]
        (if (= ::eof x) acc (recur (conj acc x)))))))

(defn identity-key [{:keys [component benchmark options] :as m}]
  ;; A process row is told apart by the backend it ran.
  [component benchmark (:backend options)])

(def results
  (->> rows
       (filter :component)
       (group-by identity-key)
       (map (fn [[k ms]] [k (into {} (map (fn [m] [(:runtime m) m])) ms)]))
       (sort-by (comp str first))))

(defn fmt [x]
  (cond (nil? x) "–"
        (>= x 1000) (format "%,.0f" (double x))
        (>= x 10) (format "%.1f" (double x))
        :else (format "%.2f" (double x))))

(defn ratio
  "How many times faster the JVM is: above 1, the JVM is faster."
  [jvm jolt higher-better?]
  (when (and jvm jolt (pos? jvm) (pos? jolt))
    (format "%.1f×" (double (if higher-better? (/ jvm jolt) (/ jolt jvm))))))

(defn metric [{:keys [kind component]}]
  (cond
    (= component :process) [:wall-s "wall s" false]
    (= kind :micro) [:ns-per-op "ns/op" false]
    (= kind :single) [:ms "ms" false]
    :else [:per-second "/s" true]))

(println "| Component | Benchmark | n | JVM | Jolt | Unit | JVM faster by | JVM p50 / p99 | Jolt p50 / p99 |")
(println "| --- | --- | ---: | ---: | ---: | --- | ---: | ---: | ---: |")
(doseq [[[component benchmark backend] {:keys [jvm jolt]}] results
        :when (not= :process component)
        :let [any (or jvm jolt)
              [k unit higher?] (metric any)
              pcts (fn [m] (cond (:p50-us m) (str (fmt (:p50-us m)) " / " (fmt (:p99-us m)) " µs")
                                 (:p50-ms m) (str (fmt (:p50-ms m)) " / " (fmt (:p99-ms m)) " ms")
                                 :else ""))]]
  (println (str "| " (name component) (when backend (str " (" (name backend) ")"))
                " | " (name benchmark)
                " | " (some-> (:n any) fmt)
                " | " (fmt (get jvm k)) " | " (fmt (get jolt k)) " | " unit
                " | " (or (ratio (get jvm k) (get jolt k) higher?) "–")
                " | " (pcts jvm) " | " (pcts jolt) " |")))

(println)
(println "| Benchmark process | JVM wall s | Jolt wall s | JVM peak RSS MB | Jolt peak RSS MB |")
(println "| --- | ---: | ---: | ---: | ---: |")
(doseq [[[_ benchmark backend] {:keys [jvm jolt]}] results
        :when (= :process (:component (or jvm jolt)))]
  (println (str "| " (name benchmark) (when backend (str " (" (name backend) ")"))
                " | " (fmt (:wall-s jvm)) " | " (fmt (:wall-s jolt))
                " | " (fmt (:max-rss-mb jvm)) " | " (fmt (:max-rss-mb jolt)) " |")))

(let [failed (filter :benchmark-failed rows)]
  (when (seq failed)
    (println)
    (println "Failed:")
    (doseq [f failed] (println "-" (name (:runtime f)) (:benchmark-failed f) (:error f)))))
