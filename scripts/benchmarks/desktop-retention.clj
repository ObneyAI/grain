;; Invoke from the Grain root as documented in docs/desktop-retention-benchmark.md.
(ns desktop-retention-benchmark
  (:require [ai.obney.grain.event-retention.interface :as retention]
            [ai.obney.grain.event-store-postgres-v3.core :as pg]
            [ai.obney.grain.event-store-sqlite-v3.core :as sqlite]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [clojure.java.io :as io]
            [clojure.pprint :refer [pprint]]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [statekeeper.desktop-service.core.logic :as desktop]
            [statekeeper.desktop-service.core.read-models]
            [statekeeper.desktop-service.interface.schemas :as schema])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]
           [java.util UUID]
           [java.util.concurrent CountDownLatch]))

(def backend (keyword (nth *command-line-args* 0)))
(def shape (keyword (nth *command-line-args* 1)))
(def interactions (parse-long (nth *command-line-args* 2)))
(def result-file (nth *command-line-args* 3))
(assert (#{:sqlite :postgres} backend))
(assert (#{:operation :layout :combined} shape))
(assert (and (>= interactions 2000) (zero? (mod interactions 100))))
(def account-count 100)
(def warmup 1000)
(def compact-limit 500)
(def split (- interactions (quot interactions 20)))
(def tenant (UUID. 1 0))
(defn uid [i] (UUID. 2 (inc i)))

(es/defevent :desktop/layout-committed "A benchmark account committed its resulting layout."
  {:schema (cond-> [:map [:user-id :uuid] [:format :int] [:layout schema/layout]]
             (= :combined shape) (conj [:change schema/change]))
   :history {:retain-at-least "P1D" :keep-latest-per {:tags #{:user}}}})
(rmp/defreadmodel :desktop committed-layouts
  {:version 1 :initial desktop/initial :key :user-id
   :events #{:desktop/layout-committed} :state-schema schema/layout}
  [_ event]
  (when-not (= 1 (:format event)) (throw (ex-info "Unknown layout format" {})))
  (:layout event))

(def event-type (if (= shape :operation) :desktop/layout-changed :desktop/layout-committed))
(def model (if (= shape :operation) :desktop/layouts :desktop/committed-layouts))
(defn ms [start] (/ (- (System/nanoTime) start) 1e6))
(defn quantile [sorted p] (nth sorted (dec (long (Math/ceil (* p (count sorted)))))))
(defn stats [samples]
  (let [xs (vec (sort samples))]
    {:n (count xs) :p50-ms (quantile xs 0.50) :p95-ms (quantile xs 0.95) :p99-ms (quantile xs 0.99)}))
(defn require! [pred msg data] (when-not pred (throw (ex-info msg data))))
(defn ok [v]
  (when (:cognitect.anomalies/category v) (throw (ex-info "Grain anomaly" v)))
  v)

(defn change-for [account round]
  (let [n (+ (* 17 round) account)
        point {:x (mod (* n 13) 900) :y (mod (* n 7) 600)}]
    (case (mod (+ round account) 8)
      0 {:kind "open" :app "notes"}
      1 {:kind "move" :app "notes" :point point}
      2 {:kind "resize" :app "notes" :size {:w (+ 200 (mod n 400)) :h (+ 180 (mod n 330))}}
      3 {:kind "open" :app "pomodoro"}
      4 {:kind "drop" :app "pomodoro" :point point}
      5 {:kind "focus" :app "notes"}
      6 {:kind "move" :app "pomodoro" :point point}
      7 {:kind "minimize" :app "pomodoro"})))

(defn advance [layout change] (-> layout (desktop/apply-change change) (update :revision inc)))

(defn write-one! [store tenant user change]
  (let [tags #{[:user user]}
        query {:types #{event-type} :tags tags :reverse? true :limit 1}
        stateful? (not= shape :operation)]
    (loop [conflicts 0]
      (let [prior (when stateful?
                    (first (into [] (ok (es/read store (assoc query :tenant-id tenant))))))
            body (cond-> {:user-id user}
                   (not= shape :layout) (assoc :change change)
                   stateful? (assoc :format 1 :layout (advance (get prior :layout desktop/initial) change)))
            event (es/->event {:type event-type :tags tags :body body})
            cas (when stateful?
                  (assoc query :predicate-fn
                         (fn [matches]
                           (= (:event/id prior) (first (into [] (map :event/id) matches))))))
            result (es/append store (cond-> {:tenant-id tenant :events [event]} cas (assoc :cas cas)))]
        (if (= :cognitect.anomalies/conflict (:cognitect.anomalies/category result))
          (recur (inc conflicts))
          {:event (first (ok result)) :conflicts conflicts})))))

(defn fixture []
  (mapv (fn [i]
          (let [recent? (>= i split)
                j (if recent? (- i split) i)
                width (if recent? 80 account-count)
                account (mod j width)
                round (+ (if recent? (quot split account-count) 0) (quot j width))]
            [(uid account) (change-for account round)]))
        (range interactions)))

(defn load! [store rows]
  (let [samples (double-array (- interactions warmup))
        cutoff (volatile! nil)
        start (volatile! nil)]
    (dotimes [i interactions]
      (when (= i warmup) (vreset! start (System/nanoTime)))
      (let [[user change] (nth rows i)
            t (System/nanoTime)
            {:keys [event conflicts]} (write-one! store tenant user change)
            latency (ms t)]
        (require! (zero? conflicts) "Unexpected single-writer conflict" {:i i})
        (when (= i split) (vreset! cutoff (:event/timestamp event)))
        (when (>= i warmup) (aset samples (- i warmup) latency))
        (when (zero? (mod (inc i) 5000)) (println :committed (inc i)) (flush))))
    (let [elapsed (ms @start)]
      {:write (assoc (stats samples) :elapsed-ms elapsed :per-second (/ (* 1000 (alength samples)) elapsed))
       :cutoff @cutoff})))

(defn write-partition! [store rows ^doubles samples indices]
  (reduce (fn [first-time i]
            (let [[user change] (rows i)
                  t (System/nanoTime)
                  {:keys [event conflicts]} (write-one! store tenant user change)]
              (aset samples i (ms t))
              (require! (zero? conflicts) "Disjoint accounts conflicted" {:i i})
              (or first-time (:event/timestamp event))))
          nil indices))

(defn load-four-writers! [store rows]
  ;; Each writer owns a disjoint set of accounts and preserves its input order.
  (let [samples (double-array interactions)
        owner (fn [i] (let [[^UUID user] (rows i)] (mod (.getLeastSignificantBits user) 4)))
        partitions (fn [from to] (vals (group-by owner (range from to))))
        warm (partitions 0 warmup)
        historical (partitions warmup split)
        recent (partitions split interactions)
        phase! (fn [groups]
                 (let [go (CountDownLatch. 1)
                       workers (mapv (fn [indices]
                                       (future (.await go) (write-partition! store rows samples indices)))
                                     groups)]
                   (.countDown go)
                   (mapv deref workers)))]
    (phase! warm)
    (let [t (System/nanoTime)
          ;; The barrier keeps every historical commit strictly before the recent window.
          _ (phase! historical)
          cutoff (first (sort (phase! recent)))
          elapsed (ms t)]
      {:write (assoc (stats (drop warmup samples)) :elapsed-ms elapsed
                     :per-second (/ (* 1000 (- interactions warmup)) elapsed))
       :cutoff cutoff})))

(defn recover! [dir store tenant expected]
  (let [cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir (str (io/file dir (str (random-uuid))))
                                                :db-name "layouts"}))
        ctx {:event-store store :tenant-id tenant :cache cache}]
    (try
      (let [start (System/nanoTime)
            samples (mapv
                     (fn [[user layout]]
                       (let [t (System/nanoTime)
                             account (rmp/scoped-context ctx {:tags #{[:user user]}})
                             before (when (not= shape :operation) (ok (es/head store tenant)))
                             actual (rmp/read-session account [model] #(rmp/value % model user))
                             after (when (not= shape :operation) (ok (es/head store tenant)))
                             elapsed (ms t)]
                         (require! (= before after) "Write during recovery measurement" {})
                         (require! (= layout actual) "Recovered layout diverged" {:user user :expected layout :actual actual})
                         elapsed))
                     (sort-by key expected))]
        (assoc (stats samples) :elapsed-ms (ms start)))
      (finally (kv/stop cache)))))

(defn scalar [pool sql & params]
  (-> (jdbc/execute-one! pool (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps}) vals first))
(defn storage [store]
  (let [pg? (= backend :postgres)
        pool (get-in store [:state (if pg? ::pg/connection-pool ::sqlite/connection-pool)])
        table (if pg? "grain.events" "events")
        measure (fn [expr & params] (apply scalar pool (str "select " expr " from " table
                                                           (when (seq params) " where type = ?")) params))]
    {:event-count (measure "count(*)" (str event-type))
     :event-data-bytes (measure "sum(length(data))" (str event-type))
     :all-data-bytes (measure "sum(length(data))")
     :allocated-bytes (if pg?
                        (scalar pool "select pg_total_relation_size('grain.events') + pg_total_relation_size('grain.tenants')")
                        (* (scalar pool "pragma page_count") (scalar pool "pragma page_size")))}))

(defn compact! [store cutoff]
  (let [admin (retention/administration store {:clock (constantly (.plusDays cutoff 1))})
        t (System/nanoTime)
        _ (ok (retention/activate! admin event-type))
        activation-ms (ms t)
        start (System/nanoTime)]
    (loop [deleted 0 batches []]
      (let [t (System/nanoTime)
            receipt (ok (retention/compact! admin event-type tenant compact-limit))
            elapsed (ms t)]
        (if receipt
          (let [n (count (:retention/deleted-event-ids receipt))]
            (require! (= n (count (:retention/deleted-transaction-ids receipt))) "Expected one marker per event" {})
            (recur (+ deleted n) (conj batches elapsed)))
          (do
            (require! (= (- split 20) deleted) "Incorrect retained population" {:deleted deleted})
            {:activation-ms activation-ms :elapsed-ms (ms start) :deleted deleted :batches (stats batches)}))))))

(defn hot-account! [dir store]
  (let [hot-tenant (UUID. 3 0) user (uid 0)
        ready (CountDownLatch. 4) go (CountDownLatch. 1)
        writers (mapv (fn [worker]
                        (future
                          (.countDown ready) (.await go)
                          (mapv (fn [i]
                                  (let [change (change-for worker i)
                                        t (System/nanoTime)
                                        {:keys [event conflicts]} (write-one! store hot-tenant user change)]
                                    {:id (:event/id event) :change change :conflicts conflicts :ms (ms t)}))
                                (range 100))))
                      (range 4))]
    (.await ready)
    (let [start (System/nanoTime)
          _ (.countDown go)
          committed (vec (mapcat deref writers))
          elapsed (ms start)
          expected (reduce advance desktop/initial (map :change (sort-by :id committed)))]
      (recover! dir store hot-tenant {user expected})
      (assoc (stats (map :ms committed)) :conflicts (reduce + (map :conflicts committed))
             :per-second (/ (* 1000 (count committed)) elapsed)))))

(defn benchmark! [dir]
  (let [config (if (= backend :sqlite)
                 {:type :sqlite :database-file (str (io/file dir "store.sqlite"))}
                 {:type :postgres :server-name "127.0.0.1" :port-number (nth *command-line-args* 4)
                  :database-name (str "desktop_bench_" (name shape)) :username "postgres" :password "desktopbench"})
        store (es/start {:conn config})]
    (try
      (require! (empty? (es/tenants store)) "Expected an empty disposable store" {})
      (let [rows (fixture)
            expected (reduce (fn [m [user change]] (update m user (fnil advance desktop/initial) change)) {} rows)
            writers (if (some #{"--four-writers"} *command-line-args*) 4 1)
            {:keys [write cutoff]} (if (= writers 4) (load-four-writers! store rows) (load! store rows))
            before (storage store)
            cold #(mapv (fn [_] (recover! dir store tenant expected)) (range 3))
            before-cold (cold)
            bounded? (not= shape :operation)
            compacted (when bounded? (compact! store cutoff))
            after (storage store)]
        (require! (= interactions (:event-count before)) "Initial row count" before)
        (require! (= (- interactions (get compacted :deleted 0)) (:event-count after)) "Retained row count" after)
        {:backend backend :shape shape :interactions interactions :accounts account-count :writers writers
         :warmup warmup :batch-limit compact-limit :write write :storage-before before
         :recovery-before before-cold :compaction compacted :storage-after after
         :recovery-after (when bounded? (cold)) :four-writers-one-account (hot-account! dir store)
         :verified true})
      (finally (es/stop store)))))

(let [dir (.toFile (Files/createTempDirectory "desktop-retention-bench-" (make-array FileAttribute 0)))]
  (try
    (let [result (benchmark! dir)]
      (spit result-file (with-out-str (pprint result)))
      (prn :verified backend shape result-file))
    (finally (shutdown-agents) (run! io/delete-file (reverse (file-seq dir))))))
