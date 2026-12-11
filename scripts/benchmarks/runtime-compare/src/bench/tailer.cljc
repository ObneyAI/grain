(ns bench.tailer
  "event-tailer: publish the seeded store's 1M events to local pubsub, from
  the first event, measured until the tailer has published the last of them.

  Timed to the tailer's watermark, not to delivery: pubsub's input is a
  sliding buffer, so when the tailer outruns pubsub some events are dropped
  by design. The number the subscribers received is recorded beside the rate."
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
        last-id (:event/id (reduce (fn [_ e] e) nil
                                   (es/read store {:tenant-id seed-tenant
                                                   :types (set ev/event-types)})))
        t (tailer/start {:event-store store :event-pubsub ps
                         :poll-interval-ms poll-interval-ms :batch-size batch-size})]
    (try
      (doseq [c chans]
        (async/thread
          (loop []
            (when (async/<!! c)
              (.incrementAndGet received)
              (recur)))))
      (let [[r ms] (u/timed
                    ;; Start from the beginning, not the head the tailer would
                    ;; otherwise take on first subscribing.
                    (swap! (:watermarks t) assoc seed-tenant nil)
                    (tailer/subscribe! t seed-tenant (set ev/event-types))
                    (let [deadline (+ (System/currentTimeMillis) 1800000)]
                      (loop []
                        (cond
                          (= last-id (get @(:watermarks t) seed-tenant)) :published
                          (> (System/currentTimeMillis) deadline) :timeout
                          :else (do (Thread/sleep 1) (recur))))))]
        (when (= :timeout r)
          (throw (ex-info "tailer did not publish every event" {:received (.get received)})))
        ;; Let the subscribers drain what pubsub kept.
        (loop [seen -1]
          (let [now (.get received)]
            (when (and (< now events) (not= now seen))
              (Thread/sleep 500)
              (recur now))))
        (u/throughput! :event-tailer :tail-to-pubsub events ms
                       :delivered (.get received)
                       :batch-size batch-size :poll-interval-ms poll-interval-ms :backend :sqlite))
      (finally
        (tailer/stop t)
        (pubsub/stop ps)
        (es/stop store)))))
