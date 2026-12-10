(ns bench.main
  "Run one benchmark in this process:

     <runtime command> -m bench.main <benchmark> '<options edn>' <results-file>

  Each benchmark runs in a fresh process, so one cannot warm up or slow down
  another. Results are appended to results-file, one EDN map per line."
  (:require [clojure.edn :as edn]
            [bench.util :as u]))

(def benchmarks
  {"event-store" 'bench.event-store/run
   "read-model" 'bench.read-model/run
   "codec" 'bench.codec/run
   "kv-lmdb" 'bench.kv-lmdb/run
   "pubsub" 'bench.pubsub/run
   "tailer" 'bench.tailer/run
   "todo-processor" 'bench.todo-processor/run
   "command-processor" 'bench.command-processor/run
   "cron" 'bench.cron/run
   "webserver" 'bench.webserver/run
   "probe" 'bench.probe/run
   "seed" 'bench.read-model/seed})

(defn -main [benchmark & [opts out-file]]
  (let [sym (or (get benchmarks benchmark)
                (throw (ex-info (str "Unknown benchmark " benchmark) {:known (keys benchmarks)})))
        opts (if opts (edn/read-string opts) {})]
    (require (symbol (namespace sym)))
    (binding [u/*out-file* out-file]
      (try
        ((resolve sym) opts)
        (catch Throwable t
          (u/record! {:benchmark-failed benchmark :options opts
                      :error (str (.getName (class t)) ": " (.getMessage t))})
          (.printStackTrace t)
          (System/exit 1))))
    (shutdown-agents)
    (System/exit 0)))
