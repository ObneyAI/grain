(ns bench.kv-lmdb
  "kv-store-lmdb, the read-model cache: 1M writes in batched transactions,
  single-key writes, random point reads, and a full ordered scan."
  (:require [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [bench.util :as u]))

(defn key-bytes
  "8-byte big-endian keys, so byte order is numeric order."
  ^bytes [^long i]
  (let [b (byte-array 8)]
    (dotimes [j 8]
      (aset b j (unchecked-byte (bit-shift-right i (* 8 (- 7 j))))))
    b))

(defn value-bytes ^bytes [^long i]
  (let [b (byte-array 100)]
    (aset b 0 (unchecked-byte i))
    b))

(defn run
  [{:keys [dir entries batch-size point-reads single-writes]
    :or {entries 1000000 batch-size 1000 point-reads 200000 single-writes 10000}}]
  (u/delete-tree! dir)
  (let [store (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "bench"
                                               :map-size (* 4 1024 1024 1024)}))]
    (try
      (let [ms (reduce (fn [ms start]
                         (let [batch (mapv (fn [i] {:k (key-bytes i) :v (value-bytes i)})
                                           (range start (min entries (+ start batch-size))))
                               [_ t] (u/timed (kv/put-batch! store {:entries batch}))]
                           (+ ms t)))
                       0.0
                       (range 0 entries batch-size))]
        (u/throughput! :kv-lmdb :put-batched entries ms :batch-size batch-size :value-bytes 100))

      (let [ks (mapv #(key-bytes (+ entries %)) (range single-writes))
            v (value-bytes 1)]
        (u/latency! :kv-lmdb :put-single single-writes
                    (fn [i] (kv/put! store {:k (nth ks i) :v v}))
                    :store-size entries))

      (let [rng (java.util.Random. 11)
            ks (mapv (fn [_] (key-bytes (.nextInt rng (int entries)))) (range point-reads))]
        (u/latency! :kv-lmdb :get-random point-reads
                    (fn [i] (kv/get! store {:k (nth ks i)}))
                    :store-size entries))

      (let [[n ms] (u/timed (kv/transact store :read
                                         (fn [tx] ((:reduce tx) {} (fn [n _] (inc n)) 0))))]
        (u/throughput! :kv-lmdb :scan-all n ms))
      (finally (kv/stop store)))))
