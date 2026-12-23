(ns bench.event-store
  "event-store-v3 on SQLite and PostgreSQL: bulk appends, single-event appends on top of
  the bulk data, and reads of everything, by type, by tag and after a
  position."
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.anomalies.interface :refer [anomaly?]]
            [bench.events :as ev]
            [bench.util :as u]))

(defn check! [r]
  (when (anomaly? r) (throw (ex-info "event store anomaly" {:anomaly r})))
  r)

(defn pg-conn []
  {:type :postgres
   :server-name (or (System/getenv "PG_HOST") "127.0.0.1")
   :port-number (or (System/getenv "PG_PORT") "5436")
   :username "postgres"
   :password "password"
   :database-name (or (System/getenv "PG_DATABASE") "bench")})

(defn conn [{:keys [backend sqlite-file]}]
  (case backend
    :sqlite {:type :sqlite :database-file sqlite-file}
    :postgres (pg-conn)))

(defn count-events [reducible]
  (reduce (fn [n _] (inc n)) 0 reducible))

(defn append-bulk!
  "Append n events in batches; answer the milliseconds spent in append.
  Events are built outside the timer: building them (->event validates its
  arguments) is measured on its own, in the codec benchmark."
  [store tenant items n batch-size]
  (reduce (fn [ms batch]
            (let [[r t] (u/timed (es/append store {:tenant-id tenant :events batch}))]
              (check! r)
              (+ ms t)))
          0.0
          (ev/batches items n batch-size)))

(defn run
  [{:keys [backend events batch-size items single-appends tag-reads tail-reads]
    :or {events 1000000 batch-size 1000 items 100000
         single-appends 10000 tag-reads 2000 tail-reads 200}
    :as opts}]
  (let [component (keyword (str "event-store-" (name backend)))
        store (es/start {:conn (conn opts)})
        tenant (random-uuid)
        item-ids (ev/item-ids items)]
    (try
      ;; Bulk appends: the store's write path at volume.
      (let [ms (append-bulk! store tenant item-ids events batch-size)]
        (u/throughput! component :append-batched events ms :batch-size batch-size))

      ;; One event per append, on top of the bulk data: a command's write.
      (let [singles (mapv #(ev/event item-ids (+ events %)) (range single-appends))]
        (u/latency! component :append-single single-appends
                    (fn [i] (check! (es/append store {:tenant-id tenant :events [(nth singles i)]})))
                    :store-size events))

      (let [total (+ events single-appends)]
        ;; Everything, in order: a cold read-model build or a replay.
        (let [[n ms] (u/timed (count-events (es/read store {:tenant-id tenant})))]
          (u/throughput! component :read-all n ms :store-size total))

        ;; One type in ten.
        (let [[n ms] (u/timed (count-events (es/read store {:tenant-id tenant
                                                            :types #{(first ev/event-types)}})))]
          (u/throughput! component :read-by-type n ms :store-size total))

        ;; One item's events by tag: an aggregate load in a command handler.
        (let [rng (java.util.Random. 42)]
          (u/latency! component :read-by-tag tag-reads
                      (fn [_] (count-events
                               (es/read store {:tenant-id tenant
                                               :tags #{[:item (nth item-ids (.nextInt rng (int items)))]}})))
                      :store-size total :events-per-read (quot total items)))

        ;; The newest 100 events after a position: a poller's catch-up read.
        (let [ids (into [] (map :event/id) (es/read store {:tenant-id tenant}))
              after (nth ids (- (count ids) 101))]
          (u/latency! component :read-after-position tail-reads
                      (fn [_] (count-events (es/read store {:tenant-id tenant :after after})))
                      :store-size total :events-per-read 100))

        (u/latency! component :head 10000 (fn [_] (es/head store tenant))
                    :store-size total))
      (finally (es/stop store)))))
