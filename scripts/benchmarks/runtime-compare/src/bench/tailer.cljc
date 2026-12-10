(ns bench.tailer
  "event-tailer: publish the seeded store's 1M events to local pubsub, from
  the first event, measured until the subscriber has received all of them."
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.event-tailer.interface :as tailer]
            [ai.obney.grain.pubsub.interface :as pubsub]
            [clojure.core.async :as async]
            [bench.events :as ev]
            [bench.read-model :refer [seed-tenant]]
            [bench.util :as u]))

(defn run
  [{:keys [sqlite-file events batch-size poll-interval-ms]
    :or {events 1000000 batch-size 1000 poll-interval-ms 1}}]
  (let [store (es/start {:conn {:type :sqlite :database-file sqlite-file}})
        ps (pubsub/start {:type :core-async :topic-fn :event/type})
        ;; Room for every event: the subscriber never holds up pubsub, so
        ;; nothing is dropped from pubsub's sliding input buffer.
        chans (mapv (fn [t] (let [c (async/chan (inc events))]
                              (pubsub/sub ps {:topic t :sub-chan c})
                              c))
                    ev/event-types)
        received (java.util.concurrent.atomic.AtomicLong.)
        done (promise)
        t (tailer/start {:event-store store :event-pubsub ps
                         :poll-interval-ms poll-interval-ms :batch-size batch-size})]
    (try
      (doseq [c chans]
        (async/thread
          (loop []
            (when (async/<!! c)
              (when (= events (.incrementAndGet received)) (deliver done true))
              (recur)))))
      (let [[r ms] (u/timed
                    ;; Start from the beginning, not the head the tailer would
                    ;; otherwise take on first subscribing.
                    (swap! (:watermarks t) assoc seed-tenant nil)
                    (tailer/subscribe! t seed-tenant (set ev/event-types))
                    (deref done 1800000 :timeout))]
        (when (= :timeout r)
          (throw (ex-info "tailer did not deliver every event" {:received (.get received)})))
        (u/throughput! :event-tailer :tail-to-pubsub events ms
                       :batch-size batch-size :poll-interval-ms poll-interval-ms :backend :sqlite))
      (finally
        (tailer/stop t)
        (pubsub/stop ps)
        (es/stop store)))))
