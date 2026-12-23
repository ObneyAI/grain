#!/usr/bin/env bb
;; Run every benchmark on the JVM and on Jolt, one fresh process each, and
;; collect the results in one EDN file (one map per line).
;;
;;   bb run.bb --out results.edn [--events 1000000] [--commands N] [--work DIR]
;;             [--only event-store,read-model] [--runtimes jvm,jolt]
;;
;; Needs Docker (a PostgreSQL 16 container on 127.0.0.1:5436, started here if
;; absent), Jolt with the native libraries docs/jolt.md lists, and on
;; macOS DYLD_FALLBACK_LIBRARY_PATH covering Homebrew's keg-only libpq.
(require '[babashka.process :as p]
         '[babashka.fs :as fs]
         '[clojure.string :as str]
         '[clojure.edn :as edn])

(def here (str (fs/parent (fs/absolutize *file*))))
(def opts (into {} (map (fn [[k v]] [(keyword (subs k 2)) v])) (partition 2 *command-line-args*)))
(def events (parse-long (get opts :events "1000000")))
;; Commands run one at a time and each does the same work, so a latency
;; sample far smaller than the event count measures the same thing.
(def commands (or (some-> (:commands opts) parse-long) events))
(def out (str (fs/absolutize (or (:out opts) (throw (ex-info "--out is required" {}))))))
(def work (str (fs/absolutize (get opts :work (str (fs/create-temp-dir {:prefix "grain-bench"}))))))
(def runtimes (mapv keyword (str/split (get opts :runtimes "jvm,jolt") #",")))
(def only (some-> (:only opts) (str/split #",") set))
(def backends (some->> (:backends opts) (#(str/split % #",")) (map keyword) set))
(fs/create-dirs work)

(defn log [& xs] (binding [*out* *err*] (apply println (str "[" (java.time.LocalTime/now) "]") xs)))

(defn record! [m]
  (let [m (assoc m :recorded-at (str (java.time.Instant/now)))]
    (spit out (str (pr-str m) "\n") :append true)
    (log (pr-str m))))

(def jolt-env
  (merge (into {} (System/getenv))
         ;; Pedestal logs every request at INFO. The JVM side has no SLF4J
         ;; provider and discards those lines, so Jolt must not print them.
         {"GRAIN_LOG_LEVEL" "WARN"
          "BENCH_DYLD" (str/join ":" (remove str/blank? ["/opt/homebrew/opt/libpq/lib"
                                                          (System/getenv "DYLD_FALLBACK_LIBRARY_PATH")]))}))

(defn command [runtime bench bench-opts]
  (case runtime
    :jvm ["clojure" "-M:jvm" "-m" "bench.main" bench (pr-str bench-opts) out]
    ;; Through sh: macOS drops DYLD_* variables from the environment of
    ;; system binaries such as /usr/bin/time, so set it after them.
    :jolt ["/bin/sh" "-c" "export DYLD_FALLBACK_LIBRARY_PATH=\"$BENCH_DYLD\"; exec jolt \"$@\"" "jolt"
           "-M:jolt" "-m" "bench.main" bench (pr-str bench-opts) out]))

(defn rss-mb [stderr]
  (some->> (re-find #"(\d+)\s+maximum resident set size" stderr) second parse-long
           (#(/ % 1048576.0))))

(defn run-bench!
  "Run one benchmark in a fresh process under /usr/bin/time, recording the
  process's wall time and peak memory alongside the benchmark's own results."
  [runtime bench bench-opts]
  (log "running" (name runtime) bench (pr-str bench-opts))
  (let [t0 (System/nanoTime)
        r @(p/process (into ["/usr/bin/time" "-l"] (command runtime bench bench-opts))
                      {:dir here :out :string :err :string :env jolt-env})
        wall-s (/ (- (System/nanoTime) t0) 1e9)]
    (record! {:component :process :benchmark (keyword bench) :runtime runtime
              :options bench-opts :exit (:exit r) :wall-s wall-s :max-rss-mb (rss-mb (:err r))})
    (when-not (zero? (:exit r))
      (log "FAILED" (name runtime) bench)
      (log (str/join "\n" (take-last 40 (str/split-lines (str (:out r) (:err r)))))))
    r))

(defn reset-postgres! []
  (when-not (str/includes? (:out (p/sh "docker" "ps" "--format" "{{.Names}}")) "grain-bench-pg")
    (p/sh "docker" "rm" "-f" "grain-bench-pg")
    (p/check (p/process ["docker" "run" "-d" "--name" "grain-bench-pg" "-e" "POSTGRES_PASSWORD=password"
                         "-e" "POSTGRES_DB=bench" "-p" "127.0.0.1:5436:5432" "postgres:16-alpine"]))
    (Thread/sleep 8000))
  (p/check (p/process ["docker" "exec" "grain-bench-pg" "psql" "-U" "postgres" "-q"
                       "-c" "DROP DATABASE IF EXISTS bench WITH (FORCE)" "-c" "CREATE DATABASE bench"])))

(def seed-file (str work "/seed-" events ".db"))

(defn ensure-seed! []
  (when-not (fs/exists? seed-file)
    (log "seeding" events "events into" seed-file)
    (run-bench! :jvm "seed" {:sqlite-file seed-file :events events})))

(defn seed-copy [runtime]
  (ensure-seed!)
  (let [copy (str work "/copy-" (name runtime) ".db")]
    (doseq [suffix ["" "-wal" "-shm"]]
      (fs/delete-if-exists (str copy suffix))
      (when (fs/exists? (str seed-file suffix))
        (fs/copy (str seed-file suffix) (str copy suffix))))
    copy))

(defn fresh-file [runtime tag]
  (let [f (str work "/" tag "-" (name runtime) ".db")]
    (doseq [suffix ["" "-wal" "-shm"]] (fs/delete-if-exists (str f suffix)))
    f))

(defn wait-ready [proc]
  (let [rdr (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))]
    (loop []
      (when-let [line (.readLine rdr)]
        (if (str/starts-with? line "READY") true (recur))))))

(def web-cases
  [{:benchmark :text-c1-keepalive :path "/text" :concurrency 1 :keep-alive? true :n 20000}
   {:benchmark :text-c32-keepalive :path "/text" :concurrency 32 :keep-alive? true :n 200000}
   {:benchmark :text-c32-new-connections :path "/text" :concurrency 32 :keep-alive? false :n 20000}
   {:benchmark :edn-c32-keepalive :path "/edn" :concurrency 32 :keep-alive? true :n 100000}])

(defn run-webserver!
  "Load one server, with extra more routes than the two the cases use."
  [runtime extra cases]
  (let [port 18080
        proc (p/process (into ["/usr/bin/time" "-l"] (command runtime "webserver" {:port port :extra extra}))
                        {:dir here :env jolt-env :err :string})]
    (try
      (when-not (wait-ready proc) (throw (ex-info "webserver did not start" {})))
      ;; One JVM client loads either server; it warms itself and the server up
      ;; before the first recorded case.
      (doseq [m (edn/read-string
                 (:out (p/check (p/process ["clojure" "-M:jvm" "-m" "bench.load" (pr-str {:port port :cases cases})]
                                           {:dir here :out :string :err :inherit}))))]
        (record! (merge {:component :webserver :kind :http :runtime runtime} m)))
      (finally
        (p/destroy-tree proc)))))

(def plan
  [["probe" (fn [_] {})]
   ["codec" (fn [_] {:events events})]
   ["kv-lmdb" (fn [rt] {:dir (str work "/lmdb-" (name rt)) :entries events})]
   ["pubsub" (fn [_] {:events events})]
   ["cron" (fn [_] {})]
   ["event-store" (fn [rt] {:backend :sqlite :sqlite-file (fresh-file rt "es") :events events}) :sqlite]
   ["event-store" (fn [_] (reset-postgres!) {:backend :postgres :events events}) :postgres]
   ["read-model" (fn [rt] {:sqlite-file (seed-copy rt) :cache-dir (str work "/rm-" (name rt))})]
   ["tailer" (fn [rt] {:sqlite-file (seed-copy rt) :events events})]
   ["todo-processor" (fn [rt] {:sqlite-file (seed-copy rt) :events events})]
   ["webserver" nil]
   ["command-processor" (fn [rt] {:backend :sqlite :sqlite-file (fresh-file rt "cmd") :commands commands}) :sqlite]
   ["command-processor" (fn [_] (reset-postgres!) {:backend :postgres :commands commands}) :postgres]])

(log "results ->" out "| work dir" work "| events" events "| commands" commands)

;; A Mac that sleeps mid-run corrupts the results: Jolt's clock counts the
;; time asleep and the JVM's does not. Keep the system awake until this exits.
(when (str/includes? (str/lower-case (System/getProperty "os.name")) "mac")
  (p/process ["caffeinate" "-i" "-s" "-w" (str (.pid (java.lang.ProcessHandle/current)))]))
(doseq [[bench opts-fn backend] plan
        :when (or (nil? only) (only bench))
        :when (or (nil? backends) (nil? backend) (backends backend))
        rt runtimes]
  (if (= bench "webserver")
    (do (run-webserver! rt 0 web-cases)
        (run-webserver! rt 100 [{:benchmark :text-c32-keepalive-100-routes :path "/text"
                                 :concurrency 32 :keep-alive? true :n 200000}]))
    (run-bench! rt bench (opts-fn rt))))
(log "done")
