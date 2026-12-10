(ns bench.todo-processor
  "todo-processor-v2's polling processor over the seeded store's 1M events:
  every event through a handler that records nothing, with one checkpoint per
  batch, from the first event to the last."
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.todo-processor-v2.interface :as todo]
            [bench.events :as ev]
            [bench.read-model :refer [seed-tenant]]
            [bench.util :as u]))

(defn run
  [{:keys [sqlite-file events batch-size poll-interval-ms]
    :or {events 1000000 batch-size 1000 poll-interval-ms 1}}]
  (let [store (es/start {:conn {:type :sqlite :database-file sqlite-file}})
        handled (java.util.concurrent.atomic.AtomicLong.)
        done (promise)
        handler (fn [_]
                  (when (= events (.incrementAndGet handled)) (deliver done true))
                  nil)]
    (try
      (let [[[r poller] ms]
            (u/timed
             (let [p (todo/start-polling {:event-store store :tenant-id seed-tenant
                                          :processor-name :bench/todo
                                          :topics (set ev/event-types)
                                          :handler-fn handler
                                          :batch-size batch-size
                                          :poll-interval-ms poll-interval-ms})]
               [(deref done 3600000 :timeout) p]))]
        (todo/stop-polling poller)
        (when (= :timeout r)
          (throw (ex-info "processor did not handle every event" {:handled (.get handled)})))
        (u/throughput! :todo-processor :process-all events ms
                       :batch-size batch-size :poll-interval-ms poll-interval-ms :backend :sqlite))
      (finally (es/stop store)))))
