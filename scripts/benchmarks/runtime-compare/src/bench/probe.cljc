(ns bench.probe
  "Loads every component the benchmarks use."
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.grain.command-processor-v2.interface]
            [ai.obney.grain.query-processor.interface]
            [ai.obney.grain.todo-processor-v2.interface]
            [ai.obney.grain.event-tailer.interface]
            [ai.obney.grain.pubsub.interface]
            [ai.obney.grain.webserver.interface]
            [ai.obney.grain.periodic-task.interface]
            [ai.obney.grain.fressian-util.interface]
            [ai.obney.grain.event-store-postgres-v3.interface]))
(defn run
  "Nothing: the runner times this process, which loads every benchmarked
  component, from start to exit."
  [_]
  nil)
