(ns bench.read-model
  "read-model-processor-v2 over a SQLite store holding the seeded events:
  cold builds of a keyed model (with an index) and of an ordinary model, warm
  reads, catching up after new appends, and a restart that reads from LMDB."
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp :refer [defreadmodel]]
            [ai.obney.grain.query-processor.interface :as qp]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [bench.event-store :as bes]
            [bench.events :as ev]
            [bench.util :as u]))

(def seed-tenant #uuid "00000000-0000-0000-0000-00000000be0c")

(defreadmodel :bench items
  {:events (set ev/event-types)
   :version 1
   :key :item-id
   :state-schema [:map [:item-id :uuid] [:name :string] [:count :int]
                  [:total-cents :int] [:last-seq :int]]
   ;; Index keys are integers, strings, UUIDs, keywords or vectors of them:
   ;; the index orders by a total kept in cents.
   :indexes {:by-total (rmp/order-key [:total-cents])}}
  "One item per :item-id."
  [item event]
  (-> item
      (assoc :item-id (:item-id event) :name (:name event) :last-seq (:seq event))
      (update :count (fnil inc 0))
      (update :total-cents (fnil + 0) (long (* 100 (:amount event))))))

(defreadmodel :bench totals
  {:events (set ev/event-types)
   :version 1}
  "Counts and sums over every event, by type."
  [state event]
  (-> state
      (update-in [(:event/type event) :count] (fnil inc 0))
      (update-in [(:event/type event) :amount] (fnil + 0.0) (:amount event))))

(defschemas bench-queries
  {:bench/item [:map [:item-id :uuid]]
   :bench/constant [:map]})

(def query-registry
  {:bench/item {:handler-fn (fn [{:keys [query] :as ctx}]
                              {:query/result (rmp/value ctx :bench/items (:item-id query))})}
   :bench/constant {:handler-fn (fn [_] {:query/result {:ok true}})}})

(defn- query [ctx query-name extra]
  (let [r (qp/process-query (assoc ctx
                                   :query (merge {:query/name query-name
                                                  :query/id (random-uuid)
                                                  :query/timestamp (java.time.OffsetDateTime/now)}
                                                 extra)
                                   :query-registry query-registry))]
    (when (:cognitect.anomalies/category r) (throw (ex-info "query failed" {:result r})))
    r))

(defn seed
  "Append the seeded events to a SQLite file, for the read-model and
  processor benchmarks to copy."
  [{:keys [sqlite-file events items batch-size] :or {events 1000000 items 100000 batch-size 1000}}]
  (let [store (es/start {:conn {:type :sqlite :database-file sqlite-file}})]
    (try
      (let [ms (bes/append-bulk! store seed-tenant (ev/item-ids items) events batch-size)]
        (u/record! {:seeded sqlite-file :events events :items items :ms ms}))
      (finally (es/stop store)))))

(defn- cache [dir]
  (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "read-models"
                                   :map-size (* 8 1024 1024 1024)})))

(defn run
  [{:keys [sqlite-file cache-dir items value-reads page-reads catch-up-events]
    :or {items 100000 value-reads 100000 page-reads 2000 catch-up-events 10000}}]
  (u/delete-tree! cache-dir)
  (let [store (es/start {:conn {:type :sqlite :database-file sqlite-file}})
        item-ids (ev/item-ids items)
        store-size (bes/count-events (es/read store {:tenant-id seed-tenant}))
        c (cache cache-dir)
        ctx {:event-store store :cache c :tenant-id seed-tenant}
        rng (java.util.Random. 7)
        rand-item #(nth item-ids (.nextInt rng (int items)))]
    (try
      ;; Cold builds: fold every event, then write states, results and the index.
      (let [[_ ms] (u/timed (rmp/page ctx :bench/items {:index :by-total :page 1 :limit 25}))]
        (u/throughput! :read-model :cold-build-keyed store-size ms :keys items))
      (let [[_ ms] (u/timed (rmp/project ctx :bench/totals))]
        (u/throughput! :read-model :cold-build-ordinary store-size ms))

      ;; Warm reads: no new events, so these read L1 or LMDB.
      (u/latency! :read-model :value-warm value-reads
                  (fn [_] (rmp/value ctx :bench/items (rand-item)))
                  :keys items)
      (u/latency! :read-model :page-warm page-reads
                  (fn [i] (rmp/page ctx :bench/items {:index :by-total :page (inc (mod i 100)) :limit 25}))
                  :keys items :page-size 25)
      (u/latency! :read-model :project-warm 10000
                  (fn [_] (rmp/project ctx :bench/totals)))

      ;; query-processor: dispatch and validation alone, then a query that
      ;; reads one item from the warm model.
      (u/latency! :query-processor :process-query-constant 100000
                  (fn [_] (query ctx :bench/constant {})))
      (u/latency! :query-processor :process-query-read-model 100000
                  (fn [_] (query ctx :bench/item {:item-id (rand-item)}))
                  :keys items)

      ;; New events: the next read of each model folds only those.
      (let [batch-size 1000]
        (doseq [batch (ev/batches item-ids catch-up-events batch-size)]
          (bes/check! (es/append store {:tenant-id seed-tenant :events batch}))))
      (let [[_ ms] (u/timed (rmp/value ctx :bench/items (rand-item)))]
        (u/throughput! :read-model :catch-up-keyed catch-up-events ms :store-size store-size))
      (let [[_ ms] (u/timed (rmp/project ctx :bench/totals))]
        (u/throughput! :read-model :catch-up-ordinary catch-up-events ms :store-size store-size))

      ;; Restart: a new cache over the same LMDB files, with L1 empty.
      (kv/stop c)
      (rmp/l1-clear!)
      (let [c2 (cache cache-dir)
            ctx2 (assoc ctx :cache c2)]
        (try
          (let [[_ ms] (u/timed (rmp/page ctx2 :bench/items {:index :by-total :page 1 :limit 25}))]
            (u/record! {:component :read-model :benchmark :restart-first-page :kind :single
                        :ms ms :store-size (+ store-size catch-up-events)}))
          (let [[_ ms] (u/timed (rmp/project ctx2 :bench/totals))]
            (u/record! {:component :read-model :benchmark :restart-first-project :kind :single
                        :ms ms :store-size (+ store-size catch-up-events)}))
          (finally (kv/stop c2))))
      (finally (es/stop store)))))
