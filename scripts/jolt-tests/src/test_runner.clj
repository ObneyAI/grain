(ns test-runner
  "Runs the component tests on Jolt. Arguments, if any, are substrings that
  select namespaces. Exits non-zero when a test fails or a namespace does not
  load."
  (:require [clojure.string :as str]
            [clojure.test :as test]))

(def suites
  "Test namespaces to run, each with the vars to skip and why."
  '{ai.obney.grain.fressian-util.jolt-test {}
    ;; fressian-util.interface-test: tests the JVM codec's private functions;
    ;; jolt-test covers the Jolt codec.
    ai.obney.grain.schema-util.interface-test {}
    ai.obney.grain.webserver.interface-test {}
    ai.obney.grain.kv-store.interface-test {}
    ai.obney.grain.kv-store-lmdb.jolt-test {}
    ai.obney.grain.periodic-task.cron-test {}
    ai.obney.grain.periodic-task.core-test {}
    ai.obney.grain.event-store-v3.event-definition-test {}
    ai.obney.grain.event-store-v3.in-memory-test {}
    ai.obney.grain.event-store-v3.write-contention-test {}
    ai.obney.grain.event-store-v3.write-retry-test {}
    ai.obney.grain.event-store-sqlite-v3.integration-test {}
    ai.obney.grain.event-store-postgres-v3.jolt-datasource-test {}
    ai.obney.grain.event-store-postgres-v3.integration-test {}
    ai.obney.grain.event-store-postgres-v3.retry-test
    {append-rolls-back-and-releases-connection-before-retrying
     "reifies javax.sql.DataSource, which jolt-lang/db does not accept"
     append-rechecks-cas-after-a-lock-timeout
     "reifies javax.sql.DataSource, which jolt-lang/db does not accept"
     compaction-reacquires-locks-and-rechecks-policy-after-timeout
     "reifies javax.sql.DataSource, which jolt-lang/db does not accept"}
    ai.obney.grain.event-notifier-postgres.integration-test {}
    ai.obney.grain.event-retention.core-test {}
    ai.obney.grain.event-tailer.interface-test {}
    ai.obney.grain.command-processor-v2.interface-test {}
    ai.obney.grain.query-processor.interface-test {}
    ai.obney.grain.todo-processor-v2.checkpoint-efficiency-test {}
    ai.obney.grain.todo-processor-v2.checkpoint-initialization-test {}
    ai.obney.grain.todo-processor-v2.dynamic-tenant-replay-test {}
    ai.obney.grain.todo-processor-v2.interface-test {}
    ai.obney.grain.todo-processor-v2.poller-duplicate-test {}
    ai.obney.grain.todo-processor-v2.poller-skip-when-caught-up-test {}
    ai.obney.grain.todo-processor-v2.write-failure-test {}
    ai.obney.grain.read-model-processor-v2.fiber-test {}
    ai.obney.grain.read-model-processor-v2.process-test {}
    ai.obney.grain.read-model-processor-v2.roaring-bitmap-test {}
    ai.obney.grain.read-model-processor-v2.key-encoding-test {}
    ai.obney.grain.read-model-processor-v2.interface-test
    {unit-strings-cover-every-utf16-unit "a Jolt string cannot hold an unpaired surrogate"
     string-encoding-of-every-utf16-unit-is-frozen "a Jolt string cannot hold an unpaired surrogate"}
    ai.obney.grain.read-model-processor-v2.catch-up-batch-policy-test
    {map-full-batch-is-retried-in-halves-and-later-batches-stay-small "throws lmdbjava's MapFullException"
     map-full-at-min-events-and-fixed-size-are-not-retried "throws lmdbjava's MapFullException"}
    ai.obney.grain.read-model-processor-v2.cold-ranked-append-test {}
    ai.obney.grain.read-model-processor-v2.count-cache-test {}
    ai.obney.grain.read-model-processor-v2.declaration-reload-test {}
    ai.obney.grain.read-model-processor-v2.deferred-cold-build-test {}
    ai.obney.grain.read-model-processor-v2.desc-from-asc-test {}
    ai.obney.grain.read-model-processor-v2.empty-interval-test
    {source-replacement-and-cache-mutations-use-current-progress "writes through lmdbjava's Dbi"}
    ai.obney.grain.read-model-processor-v2.final-checkpoint-test {}
    ai.obney.grain.read-model-processor-v2.index-layout-test {}
    ai.obney.grain.read-model-processor-v2.index-names-test {}
    ai.obney.grain.read-model-processor-v2.key-cap-bound-test {}
    ai.obney.grain.read-model-processor-v2.l1-isolation-test {}
    ai.obney.grain.read-model-processor-v2.prepared-batch-test
    {map-full-during-a-prepared-write-backs-off "throws lmdbjava's MapFullException"}
    ai.obney.grain.read-model-processor-v2.promotion-hash-test {}
    ai.obney.grain.read-model-processor-v2.rank-levels-test {}
    ai.obney.grain.read-model-processor-v2.scoped-test {}
    ai.obney.grain.read-model-processor-v2.session-concurrency-test {}
    ai.obney.grain.read-model-processor-v2.start-after-test {}
    ai.obney.grain.read-model-processor-v2.telemetry-test {}})

(defn- run-suite [[ns-sym skips]]
  (println "\n==" (str ns-sym))
  (try
    (require ns-sym)
    (doseq [[test-name reason] skips]
      (if-let [v (ns-resolve ns-sym test-name)]
        (do (println "SKIP" (str test-name) "-" reason)
            (alter-meta! v dissoc :test))
        (throw (ex-info (str "Skipped test does not exist: " test-name) {}))))
    (let [started (System/currentTimeMillis)
          result (select-keys (test/run-tests ns-sym) [:test :pass :fail :error])]
      (println "NS" (str ns-sym) (pr-str result)
               (str (quot (- (System/currentTimeMillis) started) 1000) "s"))
      (flush)
      result)
    (catch Throwable t
      (println "LOAD-ERROR" (str ns-sym) (str t))
      (flush)
      {:error 1})))

(defn -main [& selectors]
  (let [selected (sort-by (comp str key)
                          (filter (fn [[ns-sym _]]
                                    (or (empty? selectors)
                                        (some #(str/includes? (str ns-sym) %) selectors)))
                                  suites))
        total (apply merge-with + {:test 0 :pass 0 :fail 0 :error 0} (map run-suite selected))]
    (println "\nTOTAL" (pr-str total))
    (flush)
    (System/exit (if (and (pos? (:test total)) (zero? (+ (:fail total) (:error total)))) 0 1))))
