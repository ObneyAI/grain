(ns ai.obney.grain.event-store-sqlite-v3.integration-test
  (:require [ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
            [clojure.test :refer :all]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [ai.obney.grain.event-store-v3.interface.backend :as backend]
            [ai.obney.grain.event-store-v3.interface.write-retry :as retry]
            [ai.obney.grain.event-store-sqlite-v3.core :as sqlite-core]
            [ai.obney.grain.event-store-sqlite-v3.interface]
            [ai.obney.grain.event-retention.interface :as retention]
            [ai.obney.grain.event-store-v3.interface.compaction :as compaction]
            [ai.obney.grain.fressian-util.interface :as fressian]
            [ai.obney.grain.time.interface :as time]
            [ai.obney.grain.pubsub.interface :as pubsub]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [clojure.java.io :as io]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [cognitect.anomalies :as anom]
            [clojure.core.async :as async]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [clojure.string]
            [clj-uuid :as uuid])
  (:import [java.time OffsetDateTime ZoneOffset Instant]
           [java.io File]
           [java.util UUID]))

;; -------------------- ;;
;; Schema Registration  ;;
;; -------------------- ;;

(defschemas test-event-schemas
  {:test/alpha  [:map]
   :test/beta   [:map]
   :test/gamma  [:map]
   :hello/world [:map]})

(es/defevent :sqlite-test/ephemeral
  "SQLite retention integration event"
  {:schema [:map [:value :int]]
   :history {:retain-at-least "P1D"}})

(es/defevent :sqlite-test/keyed
  "SQLite keyed retention integration event"
  {:schema [:map [:value :int]]
   :history {:retain-at-least "P1D"
             :keep-latest-per {:tags #{:node}}}})

(es/defevent :sqlite-test/composite-keyed
  "SQLite composite-key retention integration event"
  {:schema [:map [:value :int]]
   :history {:retain-at-least "P1D"
             :keep-latest-per {:tags #{:node :region}}}})

;; -------------------- ;;
;; Config & Dynamic Var ;;
;; -------------------- ;;

(def ^:dynamic *event-store* nil)
(def ^:dynamic *tenant-id* nil)
(def ^:dynamic *db-file* nil)

(defn pool []
  (get-in *event-store* [:state ::sqlite-core/connection-pool]))

(defn- delete-sidecar-files [^String path]
  (doseq [suffix ["-wal" "-shm" "-journal"]]
    (let [f (File. (str path suffix))]
      (when (.exists f) (.delete f)))))

;; ---------- ;;
;; Fixtures   ;;
;; ---------- ;;

(defn each-fixture [f]
  (let [tmp (File/createTempFile "grain-sqlite-test-" ".sqlite")]
    ;; Hikari/sqlite-jdbc will recreate the file with correct WAL setup;
    ;; remove the empty placeholder so init-idempotently starts fresh.
    (.delete tmp)
    (binding [*db-file* (.getAbsolutePath tmp)
              *tenant-id* (uuid/v4)]
      (let [store (es/start {:conn {:type :sqlite :database-file *db-file*}})]
        (binding [*event-store* store]
          (try
            (f)
            (finally
              (es/stop store)
              (.delete (File. ^String *db-file*))
              (delete-sidecar-files *db-file*))))))))

(use-fixtures :each each-fixture)

;; ---------- ;;
;; Helpers    ;;
;; ---------- ;;

(defn append-event!
  ([type tags] (append-event! type tags nil))
  ([type tags body]
   (let [event (es/->event (cond-> {:type type :tags tags}
                             body (assoc :body body)))]
     (first (es/append *event-store* {:tenant-id *tenant-id* :events [event]})))))

(defn append-events! [events-data]
  (let [events (mapv es/->event events-data)]
    (es/append *event-store* {:tenant-id *tenant-id* :events events})))

(defn read-events [args]
  (into [] (es/read *event-store* (if (vector? args)
                                    (mapv #(assoc % :tenant-id *tenant-id*) args)
                                    (assoc args :tenant-id *tenant-id*)))))

(defn non-tx-events [events]
  (filterv #(not= :grain/tx (:event/type %)) events))

(defn tx-events [events]
  (filterv #(= :grain/tx (:event/type %)) events))

(deftest background-controller-observes-the-started-pool
  (let [c (::acc/controller *event-store*)
        size (.getMaximumPoolSize (pool))]
    (is (some? c))
    (when c
      (is (= (min size (+ 2 (.availableProcessors (Runtime/getRuntime)))) (acc/limit c)))
      (let [connections (repeatedly size #(.getConnection (pool)))]
        (try
          (dorun connections)
          (is (acc/acquire! c (constantly true)))
          (is (<= (acc/limit c) (max 1 (quot size 2))))
          (acc/release! c)
          (finally (run! #(.close %) connections)))))))

(deftest queued-writes-reduce-background-concurrency
  (let [c (::acc/controller *event-store*)
        writer (get-in *event-store* [:state ::sqlite-core/write-coordinator])
        resume (promise)]
    (try
      (.execute writer ^Runnable (fn [] (deref resume 5000 nil)))
      (.execute writer ^Runnable (fn [] nil))
      (let [before (acc/limit c)]
        (is (acc/acquire! c (constantly true)))
        (is (< (acc/limit c) before))
        (acc/release! c))
      (finally (deliver resume true)))))

(deftest privileged-retention-compaction-is-durable
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        deleted (with-redefs [time/now (constantly old)]
                  (append-event! :sqlite-test/ephemeral #{} {:value 1}))
        retained (append-event! :sqlite-test/ephemeral #{} {:value 2})]
    (retention/activate! admin :sqlite-test/ephemeral)
    (let [receipt (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 100)]
      (is (= #{(:event/id deleted)} (:retention/deleted-event-ids receipt)))
      (is (= [(:event/id retained)]
             (mapv :event/id
                   (read-events {:types #{:sqlite-test/ephemeral}}))))
      (is (= 1 (count (read-events {:types #{compaction/compaction-receipt-type}})))))))

(deftest retention-selection-does-not-decode-unrelated-payloads
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        targets (with-redefs [time/now (constantly old)]
                  (mapv #(append-event! :sqlite-test/ephemeral #{} {:value %})
                        (range 25)))]
    (dotimes [n 200]
      (append-event! :test/alpha #{} {:unrelated n :payload (apply str (repeat 256 "x"))}))
    (retention/activate! admin :sqlite-test/ephemeral)
    (let [decode-count (atom 0)
          original-decode fressian/decode
          estimate (with-redefs [fressian/decode
                                 (fn [bytes]
                                   (swap! decode-count inc)
                                   (original-decode bytes))]
                     (retention/estimate admin :sqlite-test/ephemeral *tenant-id* 1))]
      (is (= [(:event/id (first targets))] (:eligible-event-ids estimate)))
      ;; One lifecycle decode in the administration layer and one independent
      ;; authorization decode in the backend, plus the affected marker only.
      (is (= 3 @decode-count)))))

(deftest keyed-estimate-and-compact-share-the-metadata-selector
  (let [now (OffsetDateTime/now ZoneOffset/UTC)
        old (.minusDays now 3)
        node-a (uuid/v4)
        node-b (uuid/v4)
        ambiguous-a (uuid/v4)
        ambiguous-b (uuid/v4)
        [old-a old-b]
        (with-redefs [time/now (constantly old)]
          [(append-event! :sqlite-test/keyed #{[:node node-a]} {:value 1})
           (append-event! :sqlite-test/keyed #{[:node node-b]} {:value 2})])
        _new-a (append-event! :sqlite-test/keyed #{[:node node-a]} {:value 4})
        _new-b (append-event! :sqlite-test/keyed #{[:node node-b]} {:value 5})
        admin (retention/administration *event-store* {:clock (constantly now)})]
    (retention/activate! admin :sqlite-test/keyed)
    (let [ambiguous (with-redefs [time/now (constantly old)]
                      (append-event! :sqlite-test/keyed
                                     #{[:node ambiguous-a] [:node ambiguous-b]}
                                     {:value 3}))
          estimate (retention/estimate admin :sqlite-test/keyed *tenant-id* 2)
          receipt (retention/compact! admin :sqlite-test/keyed *tenant-id* 2)
          expected [(:event/id old-a) (:event/id old-b)]]
      (is (= expected (:eligible-event-ids estimate)))
      (is (= (set expected) (:retention/deleted-event-ids receipt)))
      (is (some #{(:event/id ambiguous)}
                (map :event/id (read-events {:types #{:sqlite-test/keyed}})))))))

(deftest composite-retention-tags-form-one-key
  (let [now (OffsetDateTime/now ZoneOffset/UTC)
        old (.minusDays now 3)
        node (uuid/v4)
        east (uuid/v4)
        west (uuid/v4)
        [old-east old-west]
        (with-redefs [time/now (constantly old)]
          [(append-event! :sqlite-test/composite-keyed
                          #{[:node node] [:region east]} {:value 1})
           (append-event! :sqlite-test/composite-keyed
                          #{[:node node] [:region west]} {:value 2})])
        _new-east (append-event! :sqlite-test/composite-keyed
                                 #{[:node node] [:region east]} {:value 3})
        _new-west (append-event! :sqlite-test/composite-keyed
                                 #{[:node node] [:region west]} {:value 4})
        admin (retention/administration *event-store* {:clock (constantly now)})]
    (retention/activate! admin :sqlite-test/composite-keyed)
    (is (= [(:event/id old-east) (:event/id old-west)]
           (:eligible-event-ids
            (retention/estimate admin :sqlite-test/composite-keyed *tenant-id* 10))))))

(defn- with-configured-store [config f]
  (let [tmp (File/createTempFile "grain-sqlite-policy-" ".sqlite")
        _ (.delete tmp)
        path (.getAbsolutePath tmp)
        store (es/start {:conn (merge {:type :sqlite :database-file path} config)})]
    (try
      (f store)
      (finally
        (es/stop store)
        (.delete (File. path))
        (delete-sidecar-files path)))))

;; ======================== ;;
;; A. Lifecycle             ;;
;; ======================== ;;

(deftest start-and-stop-without-error
  (let [tmp (File/createTempFile "grain-life-" ".sqlite")
        _ (.delete tmp)
        path (.getAbsolutePath tmp)]
    (try
      (let [store (es/start {:conn {:type :sqlite :database-file path}})]
        (try
          (is (some? store))
          (finally
            (es/stop store))))
      (finally
        (.delete tmp)
        (delete-sidecar-files path)))))

(deftest start-returns-functional-store
  (let [tmp (File/createTempFile "grain-life-" ".sqlite")
        _ (.delete tmp)
        path (.getAbsolutePath tmp)]
    (try
      (let [store (es/start {:conn {:type :sqlite :database-file path}})
            tenant-id (uuid/v4)
            event (es/->event {:type :test/alpha :tags #{} :body {:val 1}})]
        (try
          (es/append store {:tenant-id tenant-id :events [event]})
          (let [events (into [] (es/read store {:tenant-id tenant-id}))]
            (is (pos? (count events))))
          (finally
            (es/stop store))))
      (finally
        (.delete tmp)
        (delete-sidecar-files path)))))

(deftest idempotent-initialization
  ;; Start a second store on the *same* db file — schema migration must be a no-op.
  (let [store2 (es/start {:conn {:type :sqlite :database-file *db-file*}})]
    (try
      (let [event (es/->event {:type :test/alpha :tags #{} :body {:from "second-store"}})]
        (es/append store2 {:tenant-id *tenant-id* :events [event]})
        (let [events (into [] (es/read store2 {:tenant-id *tenant-id*}))]
          (is (pos? (count events)))))
      (finally
        (es/stop store2)))))

(deftest schema-objects-created
  (let [opts {:builder-fn rs/as-unqualified-maps}
        tables (jdbc/execute! (pool)
                              ["SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'"]
                              opts)
        indexes (jdbc/execute! (pool)
                               ["SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%'"]
                               opts)
        table-names (set (map :name tables))
        index-names (set (map :name indexes))]
    (is (contains? table-names "tenants"))
    (is (contains? table-names "events"))
    (is (contains? table-names "event_tags"))
    (is (not (contains? index-names "idx_events_tenant_type")))
    (is (contains? index-names "idx_events_tenant_type_id"))
    (is (not (contains? index-names "idx_events_tenant_id_order")))
    (is (contains? index-names "idx_event_tags_event"))))

;; ================================ ;;
;; B. Basic Append & Read           ;;
;; ================================ ;;

(deftest append-single-event-and-read-back
  (let [event (append-event! :test/alpha #{} {:val 1})
        events (non-tx-events (read-events {}))]
    (is (= 1 (count events)))
    (is (= (:event/id event) (:event/id (first events))))))

(deftest append-multiple-events-and-read-all
  (let [events (append-events! [{:type :test/alpha :tags #{} :body {:n 1}}
                                {:type :test/beta  :tags #{} :body {:n 2}}
                                {:type :test/gamma :tags #{} :body {:n 3}}])
        read (non-tx-events (read-events {}))]
    (is (= 3 (count read)))
    (is (= (set (map :event/id events))
           (set (map :event/id read))))))

(deftest event-fields-round-trip-correctly
  (let [tag-id (uuid/v4)
        event (append-event! :test/alpha #{[:user tag-id]} {:val 42})
        read (first (non-tx-events (read-events {})))]
    (is (= (:event/id event) (:event/id read)))
    (is (= :test/alpha (:event/type read)))
    (is (= #{[:user tag-id]} (:event/tags read)))
    (is (= 42 (:val read)))
    (is (instance? OffsetDateTime (:event/timestamp read)))))

(deftest body-data-with-various-types
  (let [_ (append-event! :test/alpha #{}
                         {:string-val "hello"
                          :int-val 42
                          :float-val 3.14
                          :keyword-val :some-kw
                          :nested-map {:a 1 :b {:c 2}}
                          :vector-val [1 2 3]
                          :nil-val nil
                          :bool-true true
                          :bool-false false})
        read (first (non-tx-events (read-events {})))]
    (is (= "hello" (:string-val read)))
    (is (= 42 (:int-val read)))
    (is (= 3.14 (:float-val read)))
    (is (= :some-kw (:keyword-val read)))
    (is (= {:a 1 :b {:c 2}} (:nested-map read)))
    (is (= [1 2 3] (:vector-val read)))
    (is (nil? (:nil-val read)))
    (is (true? (:bool-true read)))
    (is (false? (:bool-false read)))))

(deftest body-data-with-java-time-values
  (let [odt (OffsetDateTime/now (ZoneOffset/of "-05:00"))
        inst (Instant/now)
        _ (append-event! :test/alpha #{}
                         {:started-at odt
                          :recorded-at inst
                          :nested {:deadlines [odt odt]}})
        read (first (non-tx-events (read-events {})))]
    (is (instance? OffsetDateTime (:started-at read)))
    (is (= odt (:started-at read)))
    (is (= (.getOffset odt) (.getOffset ^OffsetDateTime (:started-at read)))
        "Non-UTC offset is preserved, not normalized to UTC")
    (is (instance? Instant (:recorded-at read)))
    (is (= inst (:recorded-at read)))
    (is (= [odt odt] (get-in read [:nested :deadlines]))
        "java.time values round-trip inside nested Clojure collections too")))

(deftest events-with-multiple-tags
  (let [id1 (uuid/v4)
        id2 (uuid/v4)
        id3 (uuid/v4)
        _ (append-event! :test/alpha #{[:user id1] [:org id2] [:team id3]})
        read (first (non-tx-events (read-events {})))]
    (is (= #{[:user id1] [:org id2] [:team id3]} (:event/tags read)))))

(deftest events-with-qualified-keyword-types
  (let [_ (append-event! :hello/world #{} {:msg "hi"})
        read (first (non-tx-events (read-events {})))]
    (is (= :hello/world (:event/type read)))
    (is (= "hi" (:msg read)))))

(deftest grain-tx-event-created-automatically
  (let [events (append-events! [{:type :test/alpha :tags #{} :body {:n 1}}
                                {:type :test/beta  :tags #{} :body {:n 2}}])
        all (read-events {})
        txs (tx-events all)]
    (is (= 1 (count txs)))
    (let [tx (first txs)]
      (is (= :grain/tx (:event/type tx)))
      (is (= (set (map :event/id events)) (:event-ids tx))))))

(deftest events-with-empty-body
  (let [event (es/->event {:type :test/alpha :tags #{}})
        [persisted] (es/append *event-store* {:tenant-id *tenant-id* :events [event]})
        read (first (non-tx-events (read-events {})))]
    (is (= (:event/id persisted) (:event/id read)))
    (is (= :test/alpha (:event/type read)))))

;; ============================ ;;
;; C. Read Filtering            ;;
;; ============================ ;;

(deftest filter-by-single-tag
  (let [id1 (uuid/v4)
        id2 (uuid/v4)
        evt1 (append-event! :test/alpha #{[:user id1]} {:from "a"})
        _evt2 (append-event! :test/alpha #{[:user id2]} {:from "b"})
        events (non-tx-events (read-events {:tags #{[:user id1]}}))]
    (is (= 1 (count events)))
    (is (= (:event/id evt1) (:event/id (first events))))))

(deftest filter-by-multiple-tags
  (let [id1 (uuid/v4)
        id2 (uuid/v4)
        evt1 (append-event! :test/alpha #{[:user id1] [:org id2]} {:both true})
        _evt2 (append-event! :test/alpha #{[:user id1]} {:only-user true})
        events (non-tx-events (read-events {:tags #{[:user id1] [:org id2]}}))]
    (is (= 1 (count events)))
    (is (= (:event/id evt1) (:event/id (first events))))))

(deftest filter-by-single-type
  (let [_evt-a (append-event! :test/alpha #{} {:n 1})
        evt-b (append-event! :test/beta #{} {:n 2})
        events (non-tx-events (read-events {:types #{:test/beta}}))]
    (is (= 1 (count events)))
    (is (= (:event/id evt-b) (:event/id (first events))))))

(deftest filter-by-multiple-types
  (let [evt-a (append-event! :test/alpha #{} {:n 1})
        evt-b (append-event! :test/beta #{} {:n 2})
        _evt-c (append-event! :test/gamma #{} {:n 3})
        events (non-tx-events (read-events {:types #{:test/alpha :test/beta}}))]
    (is (= 2 (count events)))
    (is (= #{(:event/id evt-a) (:event/id evt-b)}
           (set (map :event/id events))))))

(deftest multi-type-reads-preserve-global-order-bounds-and-limit
  (let [events (append-events! (mapv #(hash-map :type % :body {})
                                    [:test/beta :test/alpha :test/gamma :test/beta :test/alpha]))
        ids (mapv :event/id events)
        query {:types #{:test/alpha :test/beta}}
        read-ids #(mapv :event/id (read-events (merge query %)))]
    (is (= (mapv ids [0 1 3 4]) (read-ids {})))
    (is (= (mapv ids [3 4]) (read-ids {:after (ids 1)})))
    (is (= (mapv ids [0 1 3]) (read-ids {:as-of (ids 3)})))
    (is (= (mapv ids [4 3]) (read-ids {:reverse? true :limit 2})))
    (is (= (mapv ids [0 1]) (read-ids {:limit 2})))
    (is (= (mapv ids [3 1]) (read-ids {:as-of (ids 3) :reverse? true :limit 2})))
    (is (empty? (read-ids {:after (ids 4)})))
    (is (= (mapv ids [0 1 3 4])
           (mapv :event/id (read-events [query {:types #{:test/beta}}]))))))

(deftest multi-type-reads-isolate-tenants
  (let [types #{:test/alpha :test/beta}
        mine (append-events! [{:type :test/alpha} {:type :test/beta}])
        other (uuid/v4)]
    (es/append *event-store* {:tenant-id other
                             :events [(es/->event {:type :test/alpha})
                                      (es/->event {:type :test/beta})]})
    (is (= (mapv :event/id mine) (mapv :event/id (read-events {:types types}))))
    (is (empty? (into [] (es/read *event-store* {:tenant-id (uuid/v4) :types types}))))))

(deftest type-filter-edge-cases-remain-compatible
  (let [event (append-event! :test/alpha #{})
        id (:event/id event)]
    ;; Exercise backend normalization independently of the public set schema.
    (doseq [types [[] [:test/alpha :test/alpha :test/beta]
                   (into [:test/alpha] (map #(keyword "absent" (str %)) (range 499)))
                   (into [:test/alpha] (map #(keyword "absent" (str %)) (range 500)))]]
      (let [{:keys [sql params]} (#'sqlite-core/build-single-query
                                 {:tenant-id *tenant-id* :types types})
            rows (jdbc/execute! (pool) (into [sql] params)
                                {:builder-fn rs/as-unqualified-maps})]
        (is (= (if (empty? types) [] [(str id)]) (mapv :id rows)))))))

(deftest existing-database-gains-type-id-index-idempotently
  (let [event (append-event! :test/alpha #{})]
    (jdbc/execute! (pool) ["DROP INDEX idx_events_tenant_type_id"])
    (jdbc/execute! (pool) ["CREATE INDEX idx_events_tenant_type ON events(tenant_id, type)"])
    (jdbc/execute! (pool) ["CREATE INDEX idx_events_tenant_id_order ON events(tenant_id, id)"])
    (dotimes [_ 2]
      (sqlite-core/init-idempotently {::sqlite-core/connection-pool (pool)}))
    (is (empty? (jdbc/execute! (pool)
                              ["SELECT name FROM sqlite_master WHERE name IN ('idx_events_tenant_type', 'idx_events_tenant_id_order')"])))
    (is (= ["tenant_id" "type" "id"]
           (mapv :name (jdbc/execute! (pool) ["PRAGMA index_info(idx_events_tenant_type_id)"]
                                      {:builder-fn rs/as-unqualified-maps}))))
    (is (= [(:event/id event)] (mapv :event/id (read-events {:types #{:test/alpha}}))))))

(deftest sparse-multi-type-freshness-seeks-past-watermark
  (let [old (append-event! :test/alpha #{})
        query {:tenant-id *tenant-id* :types #{:test/alpha :test/beta}
               :after (:event/id old)}]
    (append-events! (vec (repeat 2000 {:type :test/gamma})))
    ;; Match the existing-database startup statistics policy.
    (sqlite-core/init-idempotently {::sqlite-core/connection-pool (pool)})
    (let [{:keys [sql params]} (#'sqlite-core/build-single-query query)
          details (mapv :detail (jdbc/execute! (pool) (into [(str "EXPLAIN QUERY PLAN " sql)] params)
                                               {:builder-fn rs/as-unqualified-maps}))]
      (is (= 2 (count (filter #(re-find #"tenant_id=\? AND type=\? AND id>\?" %) details)))
          (str details))
      (is (not-any? #(re-find #"TEMP B-TREE|SCAN events" %) details) (str details)))
    (is (empty? (read-events query)))
    (let [new (append-event! :test/beta #{})]
      (is (= [(:event/id new)] (mapv :event/id (read-events query)))))))

(deftest sqlite-warm-projection-remains-immediately-fresh
  (let [dir (str *db-file* "-cache")
        cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "test"}))
        context {:event-store *event-store* :cache cache :tenant-id *tenant-id*}
        args {:name :sqlite-test/sparse :version 1 :l1-ttl-ms 0
              :query {:types #{:test/alpha :test/beta}}
              :f (fn [state event] (update state :ids (fnil conj []) (:event/id event)))}]
    (try
      (rmp/l1-clear!)
      (let [first-event (append-event! :test/alpha #{})
            expected {:ids [(:event/id first-event)]}]
        (is (= expected (rmp/p context args)))
        (append-events! (vec (repeat 100 {:type :test/gamma})))
        (dotimes [_ 3] (is (= expected (rmp/p context args))))
        (let [second-event (append-event! :test/beta #{})]
          (is (= {:ids [(:event/id first-event) (:event/id second-event)]}
                 (rmp/p context args)))))
      (finally
        (rmp/l1-clear!)
        (kv/stop cache)
        (doseq [file (reverse (file-seq (io/file dir)))] (io/delete-file file true))))))

(deftest multi-type-cas-serializes-across-store-instances
  (let [store *event-store*
        other-store (es/start {:conn {:type :sqlite :database-file *db-file*}})
        tenant *tenant-id*
        old (append-event! :test/gamma #{})
        gate (promise)
        append (fn [store type]
                 @gate
                 (es/append store {:tenant-id tenant :events [(es/->event {:type type})]
                                   :cas {:types #{:test/alpha :test/beta}
                                         :after (:event/id old)
                                         :predicate-fn #(empty? (into [] %))}}))]
    (try
      (let [a (future (append store :test/alpha))
            b (future (append other-store :test/beta))]
        (deliver gate true)
        (let [results [(deref a 10000 ::timeout) (deref b 10000 ::timeout)]]
          (is (not-any? #{::timeout} results))
          (is (= 1 (count (filter vector? results))))
          (is (= 1 (count (filter #(= ::anom/conflict (::anom/category %)) results)))))
        (is (= 1 (count (read-events {:types #{:test/alpha :test/beta}})))))
      (finally (es/stop other-store)))))

(deftest filter-by-after
  (let [evt1 (append-event! :test/alpha #{} {:n 1})
        evt2 (append-event! :test/alpha #{} {:n 2})
        evt3 (append-event! :test/alpha #{} {:n 3})
        events (non-tx-events (read-events {:types #{:test/alpha}
                                            :after (:event/id evt1)}))]
    (is (= 2 (count events)))
    (is (= #{(:event/id evt2) (:event/id evt3)}
           (set (map :event/id events))))))

(deftest filter-by-as-of
  (let [evt1 (append-event! :test/alpha #{} {:n 1})
        evt2 (append-event! :test/alpha #{} {:n 2})
        _evt3 (append-event! :test/alpha #{} {:n 3})
        events (non-tx-events (read-events {:types #{:test/alpha}
                                            :as-of (:event/id evt2)}))]
    (is (= 2 (count events)))
    (is (= #{(:event/id evt1) (:event/id evt2)}
           (set (map :event/id events))))))

(deftest combined-filter-tags-and-types
  (let [id (uuid/v4)
        evt1 (append-event! :test/alpha #{[:user id]} {:n 1})
        _evt2 (append-event! :test/beta #{[:user id]} {:n 2})
        _evt3 (append-event! :test/alpha #{} {:n 3})
        events (non-tx-events (read-events {:tags #{[:user id]}
                                            :types #{:test/alpha}}))]
    (is (= 1 (count events)))
    (is (= (:event/id evt1) (:event/id (first events))))))

(deftest combined-filter-tags-and-after
  (let [id (uuid/v4)
        evt1 (append-event! :test/alpha #{[:user id]} {:n 1})
        evt2 (append-event! :test/alpha #{[:user id]} {:n 2})
        events (non-tx-events (read-events {:tags #{[:user id]}
                                            :after (:event/id evt1)}))]
    (is (= 1 (count events)))
    (is (= (:event/id evt2) (:event/id (first events))))))

(deftest filter-matching-nothing-returns-empty
  (append-event! :test/alpha #{} {:n 1})
  (let [events (read-events {:types #{:test/nonexistent}})]
    (is (empty? events))))

;; ========================== ;;
;; D. Batch Read              ;;
;; ========================== ;;

(deftest batch-single-query-equals-map-form
  (let [id (uuid/v4)
        _evt1 (append-event! :test/alpha #{[:thing id]} {:val 1})
        _evt2 (append-event! :test/beta #{[:thing id]} {:val 2})
        map-result (non-tx-events (read-events {:types #{:test/alpha}}))
        vec-result (non-tx-events (read-events [{:types #{:test/alpha}}]))]
    (is (= (count map-result) (count vec-result)))
    (is (= (mapv :event/id map-result)
           (mapv :event/id vec-result)))))

(deftest batch-multiple-queries-different-tags
  (let [id-a (uuid/v4)
        id-b (uuid/v4)
        evt-a (append-event! :test/alpha #{[:foo id-a]} {:from "a"})
        evt-b (append-event! :test/alpha #{[:bar id-b]} {:from "b"})
        events (non-tx-events
                (read-events [{:tags #{[:foo id-a]}}
                              {:tags #{[:bar id-b]}}]))]
    (is (= 2 (count events)))
    (is (= #{(:event/id evt-a) (:event/id evt-b)}
           (set (map :event/id events))))))

(deftest batch-multiple-queries-different-types
  (let [evt-a (append-event! :test/alpha #{} {:n 1})
        evt-b (append-event! :test/beta #{} {:n 2})
        _evt-c (append-event! :test/gamma #{} {:n 3})
        events (non-tx-events
                (read-events [{:types #{:test/alpha}}
                              {:types #{:test/beta}}]))]
    (is (= 2 (count events)))
    (is (= #{:test/alpha :test/beta}
           (set (map :event/type events))))))

(deftest batch-deduplication-across-queries
  (let [id-a (uuid/v4)
        id-b (uuid/v4)
        evt (append-event! :test/alpha #{[:foo id-a] [:bar id-b]} {:shared true})
        events (non-tx-events
                (read-events [{:tags #{[:foo id-a]}}
                              {:tags #{[:bar id-b]}}]))]
    (is (= 1 (count events)))
    (is (= (:event/id evt) (:event/id (first events))))))

(deftest batch-per-query-after-filter
  (let [id-a (uuid/v4)
        id-b (uuid/v4)
        evt1 (append-event! :test/alpha #{[:foo id-a]} {:n 1})
        evt2 (append-event! :test/alpha #{[:foo id-a]} {:n 2})
        evt3 (append-event! :test/alpha #{[:bar id-b]} {:n 3})
        events (non-tx-events
                (read-events [{:tags #{[:foo id-a]} :after (:event/id evt1)}
                              {:tags #{[:bar id-b]}}]))]
    (is (= 2 (count events)))
    (is (= #{(:event/id evt2) (:event/id evt3)}
           (set (map :event/id events))))))

(deftest batch-ordering-by-event-id-preserved
  (let [id-a (uuid/v4)
        id-b (uuid/v4)
        _evt1 (append-event! :test/alpha #{[:foo id-a]} {:n 1})
        _evt2 (append-event! :test/beta #{[:bar id-b]} {:n 2})
        _evt3 (append-event! :test/alpha #{[:foo id-a]} {:n 3})
        events (non-tx-events
                (read-events [{:tags #{[:foo id-a]}}
                              {:tags #{[:bar id-b]}}]))
        ids (mapv :event/id events)]
    (is (= ids (sort (fn [a b]
                       (cond (uuid/< a b) -1
                             (uuid/= a b) 0
                             :else 1))
                     ids)))))

(deftest commit-order-is-established-before-reversing-or-limiting-sqlite
  (let [tag-id (uuid/v4)
        first-event (es/->event {:type :test/alpha :tags #{[:order tag-id]} :body {:n 2}})
        second-event (es/->event {:type :test/alpha :tags #{[:order tag-id]} :body {:n 1}})]
    (let [[persisted-first] (es/append *event-store* {:tenant-id *tenant-id* :events [first-event]})
          [persisted-second] (es/append *event-store* {:tenant-id *tenant-id* :events [second-event]})
          expected [(:event/id persisted-first) (:event/id persisted-second)]
          ids #(mapv :event/id (read-events %))]
      (is (= expected (ids {:types #{:test/alpha}})))
      (is (= expected
             (ids [{:types #{:test/alpha}}
                   {:tags #{[:order tag-id]}}])))
      (is (= (vec (reverse expected))
             (ids {:types #{:test/alpha} :reverse? true})))
      (is (= [(:event/id persisted-first)]
             (ids {:types #{:test/alpha} :limit 1})))
      (is (= [(:event/id persisted-second)]
             (ids {:types #{:test/alpha} :reverse? true :limit 1}))))))

(deftest batch-empty-result
  (let [events (non-tx-events
                (read-events [{:types #{:test/nonexistent}}
                              {:tags #{[:nope (uuid/v4)]}}]))]
    (is (empty? events))))

;; ===================================== ;;
;; E. CAS                                ;;
;; ===================================== ;;

(deftest cas-predicate-true-stores-events
  (let [event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})
        result (es/append *event-store*
                          {:tenant-id *tenant-id*
                           :events [event]
                           :cas {:types #{:test/alpha}
                                 :predicate-fn (constantly true)}})]
    (is (not (::anom/category result)))
    (is (= 1 (count (non-tx-events (read-events {:types #{:test/alpha}})))))))

(deftest cas-predicate-false-returns-conflict-anomaly
  (let [event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})
        result (es/append *event-store*
                          {:tenant-id *tenant-id*
                           :events [event]
                           :cas {:types #{:test/alpha}
                                 :predicate-fn (constantly false)}})]
    (is (= ::anom/conflict (::anom/category result)))
    (is (empty? (non-tx-events (read-events {:types #{:test/alpha}}))))))

(deftest cas-reads-correct-subset-based-on-types
  (append-event! :test/alpha #{} {:n 1})
  (append-event! :test/beta #{} {:n 2})
  (let [captured (atom nil)
        event (es/->event {:type :test/alpha :tags #{} :body {:n 3}})
        _ (es/append *event-store*
                     {:tenant-id *tenant-id*
                      :events [event]
                      :cas {:types #{:test/alpha}
                            :predicate-fn (fn [events]
                                            (reset! captured (into [] events))
                                            true)}})]
    (is (every? #(= :test/alpha (:event/type %)) @captured))
    (is (= 1 (count @captured)))))

(deftest cas-predicate-receives-correct-events-with-tags
  (let [id (uuid/v4)
        other-id (uuid/v4)]
    (append-event! :test/alpha #{[:user id]} {:n 1})
    (append-event! :test/alpha #{[:user other-id]} {:n 2})
    (let [captured (atom nil)
          event (es/->event {:type :test/alpha :tags #{[:user id]} :body {:n 3}})
          _ (es/append *event-store*
                       {:tenant-id *tenant-id*
                        :events [event]
                        :cas {:tags #{[:user id]}
                              :predicate-fn (fn [events]
                                              (reset! captured (into [] events))
                                              true)}})]
      (is (= 1 (count @captured)))
      (is (every? #(contains? (:event/tags %) [:user id]) @captured)))))

(deftest cas-with-empty-predicate-match
  (append-event! :test/alpha #{} {:n 1})
  (let [event (es/->event {:type :test/beta :tags #{} :body {:n 2}})
        result (es/append *event-store*
                          {:tenant-id *tenant-id*
                           :events [event]
                           :cas {:types #{:test/beta}
                                 :predicate-fn (fn [events]
                                                 (empty? (into [] events)))}})]
    (is (not (::anom/category result)))
    (is (= 1 (count (non-tx-events (read-events {:types #{:test/beta}})))))))

;; ====================================== ;;
;; F. Transaction Metadata                ;;
;; ====================================== ;;

(deftest tx-metadata-included-in-grain-tx-event
  (let [event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})]
    (es/append *event-store* {:tenant-id *tenant-id*
                              :events [event]
                              :tx-metadata {:user-id "u123" :reason "test"}})
    (let [tx (first (tx-events (read-events {})))]
      (is (= {:user-id "u123" :reason "test"} (:metadata tx))))))

(deftest tx-metadata-absent-when-not-provided
  (append-event! :test/alpha #{} {:n 1})
  (let [tx (first (tx-events (read-events {})))]
    (is (not (contains? tx :metadata)))))

;; ================================= ;;
;; G. Reducible Behavior             ;;
;; ================================= ;;

(deftest reduce-with-init-value
  (append-event! :test/alpha #{} {:n 1})
  (append-event! :test/alpha #{} {:n 2})
  (let [result (reduce
                (fn [acc event] (conj acc (:event/type event)))
                []
                (es/read *event-store* {:tenant-id *tenant-id*
                                        :types #{:test/alpha}}))]
    (is (= [:test/alpha :test/alpha] result))))

(deftest reduce-without-init-value
  (append-event! :test/alpha #{} {:n 1})
  (append-event! :test/alpha #{} {:n 2})
  (let [result (reduce
                (fn [a _b] (update a :count (fnil inc 0)))
                (es/read *event-store* {:tenant-id *tenant-id*
                                        :types #{:test/alpha}}))]
    (is (map? result))
    (is (= 1 (:count result)))))

(deftest transduce-works
  (append-event! :test/alpha #{} {:n 1})
  (append-event! :test/beta #{} {:n 2})
  (append-event! :test/alpha #{} {:n 3})
  (let [result (transduce
                (filter #(= :test/alpha (:event/type %)))
                conj
                []
                (es/read *event-store* {:tenant-id *tenant-id*}))]
    (is (= 2 (count result)))
    (is (every? #(= :test/alpha (:event/type %)) result))))

(deftest into-works
  (append-event! :test/alpha #{} {:n 1})
  (append-event! :test/alpha #{} {:n 2})
  (let [result (into [] (es/read *event-store* {:tenant-id *tenant-id*
                                                :types #{:test/alpha}}))]
    (is (vector? result))
    (is (= 2 (count result)))))

(deftest early-termination-with-reduced
  (dotimes [_ 5]
    (append-event! :test/alpha #{} {:n 1}))
  (let [result (reduce
                (fn [acc event]
                  (if (>= (count acc) 3)
                    (reduced acc)
                    (conj acc event)))
                []
                (es/read *event-store* {:tenant-id *tenant-id*}))]
    (is (= 3 (count result)))))

;; ========================== ;;
;; H. Edge Cases              ;;
;; ========================== ;;

(deftest empty-event-store-read
  (let [events (read-events {})]
    (is (empty? events))))

(deftest events-with-empty-tags-set
  (let [_ (append-event! :test/alpha #{})
        read (first (non-tx-events (read-events {})))]
    (is (= #{} (:event/tags read)))))

(deftest large-number-of-events
  (let [events (mapv #(es/->event {:type :test/alpha :tags #{} :body {:n %}})
                     (range 150))]
    (es/append *event-store* {:tenant-id *tenant-id* :events events})
    (let [read (non-tx-events (read-events {:types #{:test/alpha}}))]
      (is (= 150 (count read))))))

(deftest concurrent-appends
  (let [store *event-store*
        tenant-id *tenant-id*
        futures (doall
                 (for [i (range 10)]
                   (future
                     (let [events (mapv #(es/->event {:type :test/alpha :tags #{}
                                                      :body {:thread i :n %}})
                                        (range 5))]
                       (es/append store {:tenant-id tenant-id :events events})))))]
    (run! deref futures)
    (let [all (non-tx-events (into [] (es/read store {:tenant-id tenant-id
                                                      :types #{:test/alpha}})))]
      (is (= 50 (count all))))))

(deftest read-empty-filter-returns-all
  (append-event! :test/alpha #{} {:n 1})
  (append-event! :test/beta #{} {:n 2})
  (let [all (read-events {})]
    (is (= 4 (count all)))
    (is (= 2 (count (non-tx-events all))))
    (is (= 2 (count (tx-events all))))))

;; =============================== ;;
;; I. Data Integrity               ;;
;; =============================== ;;

(deftest tag-round-trip-with-qualified-keywords
  (let [id (uuid/v4)
        _ (append-event! :test/alpha #{[:ns/entity-type id]})
        read (first (non-tx-events (read-events {})))]
    (is (= #{[:ns/entity-type id]} (:event/tags read)))))

(deftest tag-round-trip-with-simple-keywords
  (let [id (uuid/v4)
        _ (append-event! :test/alpha #{[:user id]})
        read (first (non-tx-events (read-events {})))]
    (is (= #{[:user id]} (:event/tags read)))))

(deftest type-round-trip-keywords-preserved
  (let [_ (append-event! :hello/world #{} {:msg "test"})
        read (first (non-tx-events (read-events {})))]
    (is (= :hello/world (:event/type read)))))

(deftest uuid-v7-ordering-preserved
  (let [_evt1 (append-event! :test/alpha #{} {:n 1})
        _evt2 (append-event! :test/alpha #{} {:n 2})
        _evt3 (append-event! :test/alpha #{} {:n 3})
        events (non-tx-events (read-events {:types #{:test/alpha}}))
        ids (mapv :event/id events)]
    (is (= 3 (count ids)))
    (is (uuid/< (nth ids 0) (nth ids 1)))
    (is (uuid/< (nth ids 1) (nth ids 2)))))

(deftest timestamp-preserved-as-offsetdatetime
  (let [before (OffsetDateTime/now)
        submitted [(es/->event {:type :test/alpha :tags #{} :body {:n 1}})
                   (es/->event {:type :test/beta :tags #{} :body {:n 2}})]
        returned (es/append *event-store* {:tenant-id *tenant-id* :events submitted})
        after (OffsetDateTime/now)
        stored (read-events {})
        timestamps (mapv :event/timestamp stored)
        ts (first timestamps)]
    (is (instance? OffsetDateTime ts))
    (is (not (.isBefore ts before)))
    (is (not (.isAfter ts after)))
    (is (apply = timestamps))
    (is (= (mapv :event/timestamp returned)
           (mapv :event/timestamp (non-tx-events stored))))))

;; ======================================== ;;
;; J. Tenant Isolation                      ;;
;; ======================================== ;;

(deftest tenant-a-cannot-read-tenant-b-events
  (let [tenant-a (uuid/v4)
        tenant-b (uuid/v4)
        event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})]
    (es/append *event-store* {:tenant-id tenant-a :events [event]})
    (let [a-events (into [] (es/read *event-store* {:tenant-id tenant-a}))
          b-events (into [] (es/read *event-store* {:tenant-id tenant-b}))]
      (is (pos? (count a-events)))
      (is (empty? b-events)))))

(deftest tenant-events-do-not-leak-in-filtered-reads
  (let [tenant-a (uuid/v4)
        tenant-b (uuid/v4)
        id (uuid/v4)]
    (es/append *event-store*
               {:tenant-id tenant-a
                :events [(es/->event {:type :test/alpha :tags #{[:user id]} :body {:from "a"}})]})
    (es/append *event-store*
               {:tenant-id tenant-b
                :events [(es/->event {:type :test/alpha :tags #{[:user id]} :body {:from "b"}})]})
    (let [a-events (non-tx-events (into [] (es/read *event-store* {:tenant-id tenant-a :tags #{[:user id]}})))
          b-events (non-tx-events (into [] (es/read *event-store* {:tenant-id tenant-b :tags #{[:user id]}})))]
      (is (= 1 (count a-events)))
      (is (= "a" (:from (first a-events))))
      (is (= 1 (count b-events)))
      (is (= "b" (:from (first b-events)))))))

(deftest tenant-isolation-in-batch-reads
  (let [tenant-a (uuid/v4)
        tenant-b (uuid/v4)
        id-a (uuid/v4)
        id-b (uuid/v4)]
    (es/append *event-store*
               {:tenant-id tenant-a
                :events [(es/->event {:type :test/alpha :tags #{[:foo id-a]} :body {:from "a"}})]})
    (es/append *event-store*
               {:tenant-id tenant-b
                :events [(es/->event {:type :test/alpha :tags #{[:bar id-b]} :body {:from "b"}})]})
    (let [events (non-tx-events
                  (into [] (es/read *event-store*
                                    [{:tenant-id tenant-a :tags #{[:foo id-a]}}
                                     {:tenant-id tenant-a :tags #{[:bar id-b]}}])))]
      (is (= 1 (count events)))
      (is (= "a" (:from (first events)))))))

(deftest read-events-do-not-contain-internal-tenant-key
  (let [_ (append-event! :test/alpha #{} {:n 1})
        read (first (non-tx-events (read-events {})))]
    (is (not (contains? read :grain/tenant-id)))))

(deftest concurrent-appends-different-tenants
  (let [store *event-store*
        tenants (repeatedly 5 uuid/v4)
        futures (doall
                 (for [tenant-id tenants]
                   (future
                     (let [events (mapv #(es/->event {:type :test/alpha :tags #{}
                                                      :body {:n %}})
                                        (range 10))]
                       (es/append store {:tenant-id tenant-id :events events})))))]
    (run! deref futures)
    (doseq [tenant-id tenants]
      (let [events (non-tx-events (into [] (es/read store {:tenant-id tenant-id})))]
        (is (= 10 (count events)))))))

(deftest auto-tenant-registration
  (let [tenant-id (uuid/v4)
        event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})]
    (es/append *event-store* {:tenant-id tenant-id :events [event]})
    (let [rows (jdbc/execute! (pool)
                              ["SELECT id FROM tenants WHERE id = ?" (str tenant-id)]
                              {:builder-fn rs/as-unqualified-maps})]
      (is (= 1 (count rows)))
      (is (= (str tenant-id) (:id (first rows)))))))

(deftest fressian-data-stored-as-blob
  (let [event (append-event! :test/alpha #{} {:val 99})]
    (let [raw-row (first (jdbc/execute! (pool)
                                        ["SELECT data FROM events WHERE id = ?" (str (:event/id event))]
                                        {:builder-fn rs/as-unqualified-maps}))]
      (is (some? (:data raw-row)) "data column should be non-NULL")
      (is (instance? (Class/forName "[B") (:data raw-row)) "data should be a byte array"))))

;; ============================================ ;;
;; K. Pubsub Tenant-ID Propagation              ;;
;; ============================================ ;;

(deftest published-events-contain-tenant-id
  (let [tmp (File/createTempFile "grain-pubsub-" ".sqlite")
        _ (.delete tmp)
        path (.getAbsolutePath tmp)
        tenant-id (uuid/v4)
        published (atom [])
        ps (pubsub/start {:type :core-async :topic-fn :event/type})
        sub-ch (async/chan 10)
        store (es/start {:conn {:type :sqlite :database-file path}
                         :event-pubsub ps})]
    (pubsub/sub ps {:topic :test/alpha :sub-chan sub-ch})
    (async/go-loop []
      (when-let [evt (async/<! sub-ch)]
        (swap! published conj evt)
        (recur)))
    (try
      (let [event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})]
        (es/append store {:tenant-id tenant-id :events [event]})
        (Thread/sleep 100)
        (is (= 1 (count @published)))
        (is (= tenant-id (:grain/tenant-id (first @published)))))
      (finally
        (async/close! sub-ch)
        (es/stop store)
        (pubsub/stop ps)
        (.delete (File. path))
        (delete-sidecar-files path)))))

(deftest stored-events-do-not-contain-tenant-id-with-pubsub
  (let [tmp (File/createTempFile "grain-pubsub-" ".sqlite")
        _ (.delete tmp)
        path (.getAbsolutePath tmp)
        tenant-id (uuid/v4)
        ps (pubsub/start {:type :core-async :topic-fn :event/type})
        store (es/start {:conn {:type :sqlite :database-file path}
                         :event-pubsub ps})]
    (try
      (let [event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})]
        (es/append store {:tenant-id tenant-id :events [event]})
        (let [read (into [] (es/read store {:tenant-id tenant-id :types #{:test/alpha}}))]
          (is (not-any? :grain/tenant-id read))))
      (finally
        (es/stop store)
        (pubsub/stop ps)
        (.delete (File. path))
        (delete-sidecar-files path)))))

;; ============================================ ;;
;; SQLite-specific durability & concurrency     ;;
;; ============================================ ;;

(deftest wal-mode-enabled
  (let [row (jdbc/execute-one! (pool)
                               ["PRAGMA journal_mode"]
                               {:builder-fn rs/as-unqualified-maps})]
    (is (= "wal" (:journal_mode row)))))

(deftest foreign-keys-enforced
  (let [row (jdbc/execute-one! (pool)
                               ["PRAGMA foreign_keys"]
                               {:builder-fn rs/as-unqualified-maps})]
    (is (= 1 (:foreign_keys row))))
  ;; Inserting an event_tags row referencing a non-existent event must fail.
  (is (thrown? Exception
               (jdbc/execute! (pool)
                              ["INSERT INTO event_tags (tenant_id, event_id, tag) VALUES (?, ?, ?)"
                               (str (uuid/v4)) (str (uuid/v4)) "user:abc"]))))

(deftest persistence-across-restart
  (let [tmp (File/createTempFile "grain-persist-" ".sqlite")
        _ (.delete tmp)
        path (.getAbsolutePath tmp)
        tenant-id (uuid/v4)]
    (try
      (let [store1 (es/start {:conn {:type :sqlite :database-file path}})
            event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})]
        (es/append store1 {:tenant-id tenant-id :events [event]})
        (es/stop store1))
      (let [store2 (es/start {:conn {:type :sqlite :database-file path}})]
        (try
          (let [events (non-tx-events (into [] (es/read store2 {:tenant-id tenant-id})))]
            (is (= 1 (count events)))
            (is (= 1 (:n (first events)))))
          (finally
            (es/stop store2))))
      (finally
        (.delete (File. path))
        (delete-sidecar-files path)))))

(deftest cas-rollback-leaves-no-orphan-tags
  ;; Append an event with tags whose insert is then rolled back via failed CAS.
  (let [tag-id (uuid/v4)
        event (es/->event {:type :test/alpha :tags #{[:user tag-id]} :body {:n 1}})
        result (es/append *event-store*
                          {:tenant-id *tenant-id*
                           :events [event]
                           :cas {:types #{:test/alpha}
                                 :predicate-fn (constantly false)}})]
    (is (= ::anom/conflict (::anom/category result)))
    (let [n-events (-> (jdbc/execute-one! (pool)
                                          ["SELECT COUNT(*) AS n FROM events"]
                                          {:builder-fn rs/as-unqualified-maps})
                       :n)
          n-tags (-> (jdbc/execute-one! (pool)
                                        ["SELECT COUNT(*) AS n FROM event_tags"]
                                        {:builder-fn rs/as-unqualified-maps})
                     :n)]
      (is (zero? n-events))
      (is (zero? n-tags)))))

(deftest begin-immediate-serializes-writers
  ;; Two concurrent CAS appends with overlapping predicates: the read-then-write
  ;; window must be serialized so that the *second* writer sees the first
  ;; writer's event when evaluating its CAS predicate. Without BEGIN IMMEDIATE
  ;; the two transactions could overlap and both see the empty pre-state.
  (let [store *event-store*
        tenant-id *tenant-id*
        only-if-empty (fn [events] (empty? (into [] events)))
        f1 (future
             (es/append store
                        {:tenant-id tenant-id
                         :events [(es/->event {:type :test/alpha :body {:n 1}})]
                         :cas {:types #{:test/alpha} :predicate-fn only-if-empty}}))
        f2 (future
             (es/append store
                        {:tenant-id tenant-id
                         :events [(es/->event {:type :test/alpha :body {:n 2}})]
                         :cas {:types #{:test/alpha} :predicate-fn only-if-empty}}))
        results [@f1 @f2]
        successes (filter #(not (::anom/category %)) results)
        conflicts (filter #(= ::anom/conflict (::anom/category %)) results)]
    (is (= 1 (count successes)))
    (is (= 1 (count conflicts)))
    (is (= 1 (count (non-tx-events (into [] (es/read store {:tenant-id tenant-id
                                                            :types #{:test/alpha}}))))))))

(deftest transient-external-writer-contention-is-retried
  (with-configured-store
    {:busy-timeout-ms 20 :busy-max-retries 10
     :busy-retry-backoff-ms 5 :busy-retry-max-backoff-ms 20}
    (fn [store]
      (let [pool (get-in store [:state ::sqlite-core/connection-pool])
            tenant-id (uuid/v4)
            event (es/->event {:type :test/alpha :body {:n 1}})]
        (with-open [lock-conn (jdbc/get-connection pool)]
          (jdbc/execute! lock-conn ["BEGIN IMMEDIATE"])
          (let [result (future (es/append store {:tenant-id tenant-id :events [event]}))]
            (Thread/sleep 100)
            (jdbc/execute! lock-conn ["ROLLBACK"])
            (is (= 1 (count (deref result 5000 ::timeout))))))
        (is (= 1 (count (non-tx-events
                         (into [] (es/read store {:tenant-id tenant-id}))))))))))

;; Allium: EventLog.LegacyImmediateLockAttempt / store/WriteContention.SharedConfiguration.
(deftest legacy-zero-timeout-preserves-immediate-contention-and-recovery
  (with-configured-store
    {:busy-timeout-ms 0 :busy-max-retries 1
     :busy-retry-backoff-ms 0 :busy-retry-max-backoff-ms 0}
    (fn [store]
      (let [pool (get-in store [:state ::sqlite-core/connection-pool])
            tenant-id (uuid/v4)
            event (es/->event {:type :test/alpha :body {:n 1}})]
        (with-open [lock-conn (jdbc/get-connection pool)]
          (jdbc/execute! lock-conn ["BEGIN IMMEDIATE"])
          (try
            (let [result (deref (future (es/append store {:tenant-id tenant-id :events [event]}))
                                2000 ::timeout)]
              (is (not= ::timeout result) "Zero timeout must not wait for the held lock")
              (is (= ::anom/busy (::anom/category result)))
              (is (= 2 (:event-store/attempts result)))
              (is (= 2 (::sqlite-core/busy-attempts result)))
              (is (empty? (into [] (es/read store {:tenant-id tenant-id})))))
            (finally (jdbc/execute! lock-conn ["ROLLBACK"]))))
        (is (= 1 (count (es/append store {:tenant-id tenant-id :events [event]}))))))))

(deftest exhausted-external-writer-contention-is-bounded
  (with-configured-store
    {:busy-timeout-ms 10 :busy-max-retries 1
     :busy-retry-backoff-ms 1 :busy-retry-max-backoff-ms 1}
    (fn [store]
      (let [pool (get-in store [:state ::sqlite-core/connection-pool])
            tenant-id (uuid/v4)
            event (es/->event {:type :test/alpha :body {:n 1}})]
        (with-open [lock-conn (jdbc/get-connection pool)]
          (jdbc/execute! lock-conn ["BEGIN IMMEDIATE"])
          (let [started (System/nanoTime)
                result (es/append store {:tenant-id tenant-id :events [event]})
                elapsed-ms (/ (- (System/nanoTime) started) 1e6)]
            (is (= ::anom/busy (::anom/category result)))
            (is (= 2 (::sqlite-core/busy-attempts result)))
            (is (< elapsed-ms 1000))
            (jdbc/execute! lock-conn ["ROLLBACK"])))
        (is (empty? (into [] (es/read store {:tenant-id tenant-id}))))))))

;; Allium: store/WriteContention.BoundedRecovery; compaction uses the same budget.
(deftest compaction-contention-returns-busy-without-changing-history
  (let [admin (retention/administration *event-store*)
        activation (retention/activate! admin :sqlite-test/ephemeral)
        execute! jdbc/execute!
        attempts (atom 0)
        head (es/head *event-store* *tenant-id*)]
    (with-redefs [jdbc/execute!
                  (fn [conn sql & opts]
                    (if (= ["BEGIN IMMEDIATE"] sql)
                      (do (swap! attempts inc)
                          (throw (java.sql.SQLException. "busy" "" 5)))
                      (apply execute! conn sql opts)))]
      (let [result (compaction/compact!
                     *event-store* {:activation activation :tenant-id *tenant-id*
                                    :limit 10})]
        (is (= ::anom/busy (::anom/category result)))
        (is (= 4 (:event-store/attempts result)))
        (is (= 4 @attempts))))
    (is (= head (es/head *event-store* *tenant-id*)))))

;; Allium: WriteContention.FreshAtomicAttempt / RetryScope. Fail after actual
;; inserts/deletes, then assert the database contains only the committed attempt.
(deftest retry-rolls-back-partial-appends-and-publishes-only-the-commit
  (let [insert! @#'sqlite-core/insert-events!
        attempts (atom 0)
        published (atom [])
        store (assoc-in *event-store* [:config :event-pubsub] ::test-bus)]
    (with-redefs [sqlite-core/insert-events!
                  (fn [& args]
                    (apply insert! args)
                    (when (= 1 (swap! attempts inc))
                      (throw (java.sql.SQLException. "busy" "" 5))))
                  retry/pause! (constantly nil)
                  pubsub/pub (fn [_ message] (swap! published conj message))]
      (is (= 1 (count (es/append store {:tenant-id *tenant-id*
                                        :events [(es/->event {:type :test/alpha})]})))))
    (let [stored (into [] (es/read store {:tenant-id *tenant-id*}))]
      (is (= 2 @attempts))
      (is (= 1 (count @published)))
      (is (= 1 (count (non-tx-events stored))))
      (is (= 1 (count (tx-events stored))))
      (is (= (:event/id (last stored)) (es/head store *tenant-id*))))))

(deftest retry-rolls-back-compaction-and-emits-one-receipt
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        event (with-redefs [time/now (constantly old)]
                (append-event! :sqlite-test/ephemeral #{} {:value 1}))
        _ (retention/activate! admin :sqlite-test/ephemeral)
        insert! @#'sqlite-core/insert-events!
        attempts (atom 0)]
    (with-redefs [sqlite-core/insert-events!
                  (fn [& args]
                    (apply insert! args)
                    (when (= 1 (swap! attempts inc))
                      (throw (java.sql.SQLException. "busy" "" 5))))
                  retry/pause! (constantly nil)]
      (let [receipt (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 10)]
        (is (= #{(:event/id event)} (:retention/deleted-event-ids receipt)))))
    (is (= 2 @attempts))
    (let [stored (into [] (es/read *event-store* {:tenant-id *tenant-id*}))]
      (is (empty? (filter #(= :sqlite-test/ephemeral (:event/type %)) stored)))
      (is (= 1 (count (filter #(= compaction/compaction-receipt-type (:event/type %)) stored))))
      (is (= 1 (count (tx-events stored)))))))

(deftest wal-read-continues-while-writer-lock-is-held
  (with-configured-store
    {:busy-timeout-ms 20}
    (fn [store]
      (let [pool (get-in store [:state ::sqlite-core/connection-pool])
            tenant-id (uuid/v4)
            event (es/->event {:type :test/alpha :body {:n 1}})]
        (es/append store {:tenant-id tenant-id :events [event]})
        (with-open [lock-conn (jdbc/get-connection pool)]
          (jdbc/execute! lock-conn ["BEGIN IMMEDIATE"])
          (try
            (let [read-result (future (into [] (es/read store {:tenant-id tenant-id})))]
              (is (= 1 (count (non-tx-events
                               (deref read-result 1000 ::timeout))))))
            (finally
              (jdbc/execute! lock-conn ["ROLLBACK"]))))))))

(deftest saturated-write-queue-rejects-deterministically
  (with-configured-store
    {:write-queue-capacity 1}
    (fn [store]
      (let [tenant-id (uuid/v4)
            entered (promise)
            release (promise)
            blocking-cas {:predicate-fn (fn [_] (deliver entered true) @release true)}
            event #(es/->event {:type :test/alpha :body {:n %}})
            active (future (es/append store {:tenant-id tenant-id :events [(event 1)]
                                             :cas blocking-cas}))]
        (is (= true (deref entered 5000 ::timeout)))
        (let [queued (future (es/append store {:tenant-id tenant-id :events [(event 2)]}))
              coordinator (get-in store [:state ::sqlite-core/write-coordinator])]
          (loop [remaining 100]
            (when (and (zero? (.size (.getQueue coordinator))) (pos? remaining))
              (Thread/sleep 5)
              (recur (dec remaining))))
          (let [rejected (es/append store {:tenant-id tenant-id :events [(event 3)]})]
            (is (= ::anom/busy (::anom/category rejected))))
          (deliver release true)
          (is (= 1 (count (deref active 5000 ::timeout))))
          (is (= 1 (count (deref queued 5000 ::timeout))))
          (is (= 2 (count (non-tx-events
                           (into [] (es/read store {:tenant-id tenant-id})))))))))))

;; ===================================================== ;;
;; Reverse / Limit single-read primitive + EXPLAIN       ;;
;; ===================================================== ;;

(deftest reverse-returns-descending-by-id-sqlite
  (let [e1 (append-event! :test/alpha #{} {:n 1})
        e2 (append-event! :test/alpha #{} {:n 2})
        e3 (append-event! :test/alpha #{} {:n 3})
        events (non-tx-events (read-events {:types #{:test/alpha} :reverse? true}))]
    (is (= [(:event/id e3) (:event/id e2) (:event/id e1)]
           (mapv :event/id events)))))

(deftest reverse-limit-1-returns-single-newest-sqlite
  (let [_e1 (append-event! :test/alpha #{} {:n 1})
        _e2 (append-event! :test/alpha #{} {:n 2})
        e3 (append-event! :test/alpha #{} {:n 3})
        events (read-events {:types #{:test/alpha} :reverse? true :limit 1})]
    (is (= 1 (count events)))
    (is (= (:event/id e3) (:event/id (first events))))))

(deftest reverse-limit-1-with-type-and-tag-sqlite
  ;; Mirrors the checkpoint read shape: type + processor tag, newest only.
  (let [pid (uuid/v4)
        _e1 (append-event! :test/alpha #{[:processor pid]} {:n 1})
        e2 (append-event! :test/alpha #{[:processor pid]} {:n 2})
        events (read-events {:types #{:test/alpha}
                             :tags #{[:processor pid]}
                             :reverse? true :limit 1})]
    (is (= 1 (count events)))
    (is (= (:event/id e2) (:event/id (first events))))))

(deftest limit-without-reverse-returns-oldest-sqlite
  (let [e1 (append-event! :test/alpha #{} {:n 1})
        _e2 (append-event! :test/alpha #{} {:n 2})
        events (read-events {:types #{:test/alpha} :limit 1})]
    (is (= 1 (count events)))
    (is (= (:event/id e1) (:event/id (first events))))))

(deftest checkpoint-read-uses-index-not-full-scan
  ;; The field-relevant proof: the checkpoint-shaped reverse+limit-1 query plans
  ;; as an index SEARCH (seek), never a full TABLE SCAN of events.
  (let [pid (uuid/v4)]
    (dotimes [n 50] (append-event! :test/alpha #{[:processor pid]} {:n n}))
    (let [{:keys [sql params]} (#'sqlite-core/build-single-query
                                {:tenant-id *tenant-id*
                                 :types #{:test/alpha}
                                 :tags #{[:processor pid]}
                                 :reverse? true :limit 1})
          plan-rows (jdbc/execute! (pool)
                                   (into [(str "EXPLAIN QUERY PLAN " sql)] params)
                                   {:builder-fn rs/as-unqualified-maps})
          details (mapv :detail plan-rows)
          joined (clojure.string/join " | " details)]
      (testing (str "query plan: " joined)
        ;; Every access path the planner picks must be an index SEARCH, not a
        ;; full SCAN of the events table.
        (is (some #(re-find #"(?i)SEARCH" %) details)
            "plan uses an index SEARCH/seek")
        (is (not (some #(re-find #"(?i)SCAN .*\bevents\b" %) details))
            "plan does NOT full-scan the events table")))))

(deftest tag-read-drives-from-tag-index
  ;; A tag-scoped read must drive the join from the event_tags PK so its cost
  ;; tracks the tag's match set, never the tenant's whole stream. On a fresh
  ;; database with no statistics the planner would otherwise drive from events
  ;; (SEARCH on tenant_id alone = full tenant scan); CROSS JOIN pins the order.
  (let [eid (uuid/v4)]
    (dotimes [n 20] (append-event! :test/alpha #{[:entity eid]} {:n n}))
    (let [{:keys [sql params]} (#'sqlite-core/build-single-query
                                {:tenant-id *tenant-id*
                                 :tags #{[:entity eid]}})
          plan-rows (jdbc/execute! (pool)
                                   (into [(str "EXPLAIN QUERY PLAN " sql)] params)
                                   {:builder-fn rs/as-unqualified-maps})
          details (mapv :detail plan-rows)
          joined (clojure.string/join " | " details)]
      (testing (str "query plan: " joined)
        ;; The outermost (first) access path must be the tag table, seeked on
        ;; tenant AND tag — not the events table.
        (is (re-find #"(?i)SEARCH t\b" (first details))
            "plan drives from event_tags")
        (is (re-find #"(?i)tag" (first details))
            "event_tags access seeks on the tag column")
        ;; events must be probed per tag row on both PK columns, never walked
        ;; on tenant_id alone (which would visit the whole tenant stream).
        (is (some #(re-find #"(?i)SEARCH e\b.*\(tenant_id=\? AND id=\?\)" %) details)
            "events is probed by full (tenant_id, id) key")))))


(deftest committed-head-does-not-decode-the-latest-batch
  (let [other (uuid/v4)]
    (is (nil? (es/head *event-store* *tenant-id*)))
    (es/append *event-store*
               {:tenant-id *tenant-id*
                :events (mapv (fn [n] (es/->event {:type :test/alpha :body {:value n}})) (range 100))})
    (let [expected (:event/id (first (into [] (es/read *event-store*
                                                       {:tenant-id *tenant-id* :reverse? true :limit 1}))))
          unexpected (fn [& _] (throw (ex-info "Head must not decode events or enumerate tenants" {})))]
      (with-redefs [fressian/decode unexpected sqlite-core/read unexpected sqlite-core/tenants unexpected]
        (dotimes [_ 3] (is (= expected (es/head *event-store* *tenant-id*))))
        (is (nil? (es/head *event-store* other))))
      (is (= ::anom/conflict
             (::anom/category (es/append *event-store*
                                {:tenant-id *tenant-id*
                                 :events [(es/->event {:type :test/beta})]
                                 :cas {:predicate-fn (constantly false)}}))))
      (is (= expected (es/head *event-store* *tenant-id*)))
      (es/append *event-store* {:tenant-id other :events [(es/->event {:type :test/beta})]})
      (is (= expected (es/head *event-store* *tenant-id*)))
      (is (uuid? (es/head *event-store* other)))
      (append-event! :test/beta #{})
      (is (pos? (compare (es/head *event-store* *tenant-id*) expected))))))


(deftest committed-head-excludes-uncommitted-watermarks
  (append-event! :test/alpha #{})
  (let [committed (es/head *event-store* *tenant-id*)]
    (jdbc/with-transaction [tx (pool) {:rollback-only true}]
      (jdbc/execute! tx ["UPDATE tenants SET last_event_id = ? WHERE id = ?"
                         (str (uuid/v7)) (str *tenant-id*)])
      ;; This lookup uses a separate connection while the writer is uncommitted.
      (is (= committed (es/head *event-store* *tenant-id*))))
    (is (= committed (es/head *event-store* *tenant-id*)))))


(deftest singleton-tag-batches-preserve-union-semantics
  (let [a [:member (uuid/v4)] b [:member (uuid/v4)] c [:group (uuid/v4)]
        ids (mapv :event/id
                  [(append-event! :test/alpha #{a})
                   (append-event! :test/beta #{b})
                   (append-event! :test/alpha #{a b})
                   (append-event! :test/beta #{a c})
                   (append-event! :test/gamma #{c})])
        other-tenant (uuid/v4)
        _ (es/append *event-store* {:tenant-id other-tenant
                                    :events [(es/->event {:type :test/alpha :tags #{a b}})]})
        cases (concat
                (for [filter [{} {:types #{:test/alpha}} {:types #{:test/alpha :test/beta}}
                              {:types #{}} {:after (ids 1)} {:as-of (ids 2)}
                              {:types #{:test/alpha} :after (ids 2)}]]
                  (mapv #(assoc filter :tags #{%}) [a b a]))
                [[{:tags #{a b}} {:tags #{c}}]
                 [{:tags #{a} :types #{:test/alpha}} {:tags #{b} :types #{:test/beta}}]
                 [{:tags #{a} :after (ids 2)} {:tags #{b}}]
                 [{:tags #{}} {:tags #{a}}]])]
    (doseq [queries cases]
      (let [expected (with-redefs [backend/single-tag-union (constantly nil)]
                       (read-events queries))]
        (is (= expected (read-events queries)) (pr-str queries))))
    (is (= [(ids 2)] (mapv :event/id (read-events {:tags #{a b}})))
        "A normal multi-tag query remains conjunctive")
    (is (= (subvec ids 0 4)
           (mapv :event/id (read-events [{:tags #{a}} {:tags #{b}}]))))
    (let [queries (into [{:tags #{a}} {:tags #{b}}]
                        (map (fn [_] {:tags #{[:missing (uuid/v4)]}}) (range 600)))]
      (is (= (subvec ids 0 4) (mapv :event/id (read-events queries)))
          "Many alternatives do not require one SQL compound branch per tag"))
    (is (nil? (backend/single-tag-union [{:tags #{a} :limit 1} {:tags #{b} :limit 1}])))
    (is (nil? (backend/single-tag-union [{:tags #{a} :reverse? true} {:tags #{b} :reverse? true}])))))

(deftest singleton-tag-batch-keeps-indexed-tag-access
  (let [a [:member (uuid/v4)] b [:member (uuid/v4)]
        _ (append-event! :test/alpha #{a b})
        query (backend/single-tag-union
                [{:tenant-id *tenant-id* :tags #{a} :types #{:test/alpha}}
                 {:tenant-id *tenant-id* :tags #{b} :types #{:test/alpha}}])
        {:keys [sql params]} (#'sqlite-core/build-single-query query true)
        details (mapv :detail (jdbc/execute! (pool) (into [(str "EXPLAIN QUERY PLAN " sql)] params)
                                           {:builder-fn rs/as-unqualified-lower-maps}))]
    (is (not (clojure.string/includes? sql "UNION")))
    (is (some #(re-find #"SEARCH t USING" %) details) (pr-str details))
    (is (not-any? #(re-find #"SCAN [te](?: |$)" %) details) (pr-str details))))

(deftest singleton-tag-reads-preserve-filter-order-and-bound-semantics
  (let [processor (uuid/v4)
        other-tag (uuid/v4)
        other-tenant (uuid/v4)
        absent-tenant (uuid/v4)
        rows (mapv (fn [[type tags]] (append-event! type tags {}))
                   [[:test/alpha #{[:processor processor]}]
                    [:test/beta #{[:processor processor] [:other other-tag]}]
                    [:test/alpha #{[:other other-tag]}]
                    [:test/alpha #{[:processor processor]}]
                    [:test/gamma #{[:processor processor]}]
                    [:test/beta #{[:processor processor]}]])
        foreign (first (es/append *event-store*
                                 {:tenant-id other-tenant
                                  :events [(es/->event {:type :test/alpha
                                                       :tags #{[:processor processor]}})]}))
        ids (mapv :event/id rows)]
    (doseq [tenant [*tenant-id* other-tenant absent-tenant]
            types [nil #{} #{:test/alpha} #{:test/beta} #{:test/alpha :test/beta}]
            after [nil (ids 0) (ids 2) (ids 5)]
            as-of [nil (ids 0) (ids 3) (ids 5)]
            reverse? [false true]
            limit [nil 1 3]]
      (let [query (cond-> {:tenant-id tenant :tags #{[:processor processor]} :reverse? reverse?}
                    (some? types) (assoc :types types)
                    after (assoc :after after)
                    as-of (assoc :as-of as-of)
                    limit (assoc :limit limit))
            source (cond (= tenant *tenant-id*) rows (= tenant other-tenant) [foreign] :else [])
            eligible (filter (fn [event]
                               (and (contains? (:event/tags event) [:processor processor])
                                    (or (nil? types) (contains? types (:event/type event)))
                                    (or (nil? after) (uuid/< after (:event/id event)))
                                    (or (nil? as-of) (not (uuid/< as-of (:event/id event)))))) source)
            ordered (if reverse? (reverse eligible) eligible)
            expected (mapv :event/id (if limit (take limit ordered) ordered))]
        (let [actual (es/read *event-store* query)]
          (if (and after as-of)
            (is (= ::anom/incorrect (::anom/category actual)) (str query))
            (is (= expected (mapv :event/id (into [] actual))) (str query))))))))

(deftest singleton-tag-checkpoint-cas-streams-newest-without-aggregation
  (let [processor (uuid/v4)
        tag [:processor processor]
        rows (mapv #(append-event! :test/alpha #{tag} {:n %}) (range 50))
        _other-type (append-event! :test/beta #{tag} {})
        query {:tenant-id *tenant-id* :types #{:test/alpha}
               :tags #{tag} :reverse? true :limit 1}
        observed (atom nil)]
    (doseq [any-tag? [false true]]
      (let [{:keys [sql params]} (#'sqlite-core/build-single-query query any-tag?)
            details (mapv :detail (jdbc/execute! (pool)
                                                (into [(str "EXPLAIN QUERY PLAN " sql)] params)
                                                {:builder-fn rs/as-unqualified-maps}))]
        (is (re-find #"(?i)SEARCH t.*tenant_id=\? AND tag=\?" (first details)) (str details))
        (is (not-any? #(re-find #"(?i)TEMP B-TREE|SCAN " %) details) (str details))
        (is (= [(str (:event/id (peek rows)))]
               (mapv :id (jdbc/execute! (pool) (into [sql] params)
                                       {:builder-fn rs/as-unqualified-maps}))))))
    (let [result (es/append *event-store*
                            {:tenant-id *tenant-id*
                             :events [(es/->event {:type :test/alpha :tags #{tag}})]
                             :cas (assoc (dissoc query :tenant-id)
                                         :predicate-fn (fn [events]
                                                         (reset! observed (mapv :event/id (into [] events)))
                                                         false))})]
      (is (= ::anom/conflict (::anom/category result)))
      (is (= [(:event/id (peek rows))] @observed)))))

(deftest processor-checkpoint-initialization-is-atomic-and-durable
  (let [processor :test/initialized-processor
        first-event (first (es/append *event-store*
                                     {:tenant-id *tenant-id*
                                      :events [(es/->event {:type :test/alpha})]}))
        boundary (es/head *event-store* *tenant-id*)
        release (promise)
        attempts (mapv (fn [_]
                         (future
                           @release
                           (tp/initialize-checkpoint! *event-store* *tenant-id* processor boundary)))
                       (range 4))]
    (deliver release true)
    (let [results (mapv #(deref % 10000 :timeout) attempts)]
      (is (= 1 (count (filter #(= :initialized (:checkpoint/status %)) results))))
      (is (= 3 (count (filter #(= :already-initialized (:checkpoint/status %)) results)))))
    (let [head (es/head *event-store* *tenant-id*)
          checkpoints (into [] (es/read *event-store*
                                       {:tenant-id *tenant-id*
                                        :types #{:grain/todo-processor-checkpoint}}))]
      (is (= 1 (count checkpoints)))
      (is (= boundary (:triggered-by (first checkpoints))))
      (is (= :initial (:checkpoint/kind (first checkpoints))))
      (is (= ::anom/conflict
             (::anom/category (tp/initialize-checkpoint! *event-store* *tenant-id* processor
                                                        (:event/id first-event)))))
      (is (= ::anom/conflict
             (::anom/category (tp/initialize-checkpoint! *event-store* *tenant-id* processor head))))
      (is (= head (es/head *event-store* *tenant-id*))))))

(deftest retention-removes-transactions-only-after-the-last-member
  (let [old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        admin (retention/administration *event-store*)
        other-tenant (uuid/v4)
        node (uuid/v4)
        event (fn [type tags value]
                (es/->event {:type type :tags tags :body {:value value}}))
        append! (fn [tenant events]
                  (with-redefs [time/now (constantly old)]
                    (es/append *event-store* {:tenant-id tenant :events events
                                          :tx-metadata {:source "retention-test"}})))
        read-all (fn [tenant]
                   (into [] (es/read *event-store* {:tenant-id tenant})))
        _ (append! *tenant-id* [])
        _ (append! *tenant-id* [(event :sqlite-test/ephemeral #{} 0)
                              (event :test/alpha #{} 0)])
        members (append! *tenant-id* [(event :sqlite-test/ephemeral #{} 1)
                                   (event :sqlite-test/ephemeral #{} 2)
                                   (event :sqlite-test/keyed #{[:node node]} 3)])
        marker (last (read-all *tenant-id*))
        _ (append! *tenant-id* [(event :sqlite-test/keyed #{[:node node]} 4)])
        _ (append! other-tenant [(event :sqlite-test/ephemeral #{} 5)])
        original-markers (filterv #(= :grain/tx (:event/type %)) (read-all *tenant-id*))
        other-before (read-all other-tenant)]
    (retention/activate! admin :sqlite-test/ephemeral)
    (retention/activate! admin :sqlite-test/keyed)
    (let [system-before (read-all compaction/system-tenant-id)]
      (testing "partial deletion preserves the original markers and metadata"
        (dotimes [_ 3]
          (is (zero? (:eligible-transaction-count
                      (retention/estimate admin :sqlite-test/ephemeral *tenant-id* 1))))
          (is (= #{} (:retention/deleted-transaction-ids
                       (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 1))))
          (is (every? (set (read-all *tenant-id*)) original-markers))))
      (testing "another policy removes the last member and its marker together"
        (let [estimate (retention/estimate admin :sqlite-test/keyed *tenant-id* 1)
              receipt (retention/compact! admin :sqlite-test/keyed *tenant-id* 1)
              remaining (read-all *tenant-id*)
              receipt-tx (last remaining)]
          (is (= [(:event/id marker)] (:eligible-transaction-ids estimate)))
          (is (= 1 (:eligible-transaction-count estimate)))
          (is (= #{(:event/id (last members))} (:retention/deleted-event-ids receipt)))
          (is (= #{(:event/id marker)} (:retention/deleted-transaction-ids receipt)))
          (is (not-any? #(= (:event/id marker) (:event/id %)) remaining))
          (is (every? (set remaining) (remove #{marker} original-markers)))
          (is (= #{(:event/id receipt)} (:event-ids receipt-tx)))
          (is (= (:event/id receipt-tx) (es/head *event-store* *tenant-id*)))
          (is (= 1 (get-in (retention/status admin :sqlite-test/keyed *tenant-id*)
                           [:latest-compaction :deleted-transaction-count])))
          (is (nil? (retention/compact! admin :sqlite-test/keyed *tenant-id* 1)))
          (is (= remaining (read-all *tenant-id*)))
          ;; Every permanent receipt, including earlier batches, retains its tx.
          (doseq [r (filter #(= compaction/compaction-receipt-type (:event/type %)) remaining)]
            (is (some #(contains? (:event-ids %) (:event/id r)) remaining)))))
      (is (= other-before (read-all other-tenant)))
      (is (= system-before (read-all compaction/system-tenant-id))))))

(deftest retention-failure-preserves-events-markers-and-watermark
  (let [old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        admin (retention/administration *event-store*)]
    (with-redefs [time/now (constantly old)]
      (es/append *event-store*
                   {:tenant-id *tenant-id*
                    :events [(es/->event {:type :sqlite-test/ephemeral :body {:value 1}})]}))
    (retention/activate! admin :sqlite-test/ephemeral)
    (let [before (into [] (es/read *event-store* {:tenant-id *tenant-id*}))
          head (es/head *event-store* *tenant-id*)]
      (with-redefs [sqlite-core/insert-events! (fn [& _] (throw (ex-info "injected receipt failure" {})))]
        (is (thrown-with-msg? Exception #"injected receipt failure"
              (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 10))))
      (is (= before (into [] (es/read *event-store* {:tenant-id *tenant-id*}))))
      (is (= head (es/head *event-store* *tenant-id*)))
      (let [receipt (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 10)]
        (is (= #{(:event/id (last before))} (:retention/deleted-transaction-ids receipt)))
        (is (= 2 (count (into [] (es/read *event-store* {:tenant-id *tenant-id*})))))))))

(deftest retention-removes-a-shared-marker-once-per-batch
  (let [old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        admin (retention/administration *event-store*)
        members (with-redefs [time/now (constantly old)]
                  (es/append *event-store*
                               {:tenant-id *tenant-id*
                                :events (mapv (fn [n]
                                                (es/->event {:type :sqlite-test/ephemeral
                                                                :body {:value n}}))
                                              (range 3))}))
        marker-id (es/head *event-store* *tenant-id*)]
    (retention/activate! admin :sqlite-test/ephemeral)
    (let [estimate (retention/estimate admin :sqlite-test/ephemeral *tenant-id* 3)
          receipt (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 3)
          remaining (into [] (es/read *event-store* {:tenant-id *tenant-id*}))]
      (is (= 3 (:eligible-count estimate)))
      (is (= 1 (:eligible-transaction-count estimate)))
      (is (= [marker-id] (:eligible-transaction-ids estimate)))
      (is (= (set (map :event/id members)) (:retention/deleted-event-ids receipt)))
      (is (= #{marker-id} (:retention/deleted-transaction-ids receipt)))
      (is (= [compaction/compaction-receipt-type :grain/tx] (mapv :event/type remaining)))
      (is (uuid/> (es/head *event-store* *tenant-id*) marker-id)))))

(deftest retention-estimate-keeps-a-snapshot-during-concurrent-compaction
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        event (with-redefs [time/now (constantly old)]
                (append-event! :sqlite-test/ephemeral #{} {:value 1}))
        marker-id (es/head *event-store* *tenant-id*)
        original @#'sqlite-core/removable-transaction-ids
        compacted? (atom false)]
    (retention/activate! admin :sqlite-test/ephemeral)
    (let [estimate
          (with-redefs-fn
            {#'sqlite-core/removable-transaction-ids
             (fn [conn tenant-id eligible]
               ;; Commit a competing compaction after the estimate selects its
               ;; events but before it loads their markers, on another connection.
               (when (compare-and-set! compacted? false true)
                 (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 10))
               (original conn tenant-id eligible))}
            #(retention/estimate admin :sqlite-test/ephemeral *tenant-id* 10))]
      (is @compacted?)
      (is (= [(:event/id event)] (:eligible-event-ids estimate)))
      (is (= [marker-id] (:eligible-transaction-ids estimate)))
      (is (nil? (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 10))))))

(deftest keyed-retention-probes-tags-by-event-without-planner-statistics
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        node (uuid/v4)
        _ (with-redefs [time/now (constantly old)]
            (dotimes [n 3]
              (append-event! :sqlite-test/keyed #{[:node node]} {:value n})))
        execute! jdbc/execute!
        plan (atom nil)]
    (retention/activate! admin :sqlite-test/keyed)
    ;; The store was initialized empty, as in a fresh million-event load. Do not
    ;; let ANALYZE hide a plan that scans tenant-wide ranges for each tag lookup.
    (with-redefs [jdbc/execute!
                  (fn [conn sql & [opts]]
                    (when (clojure.string/includes? (first sql) "ROW_NUMBER()")
                      (reset! plan (execute! conn
                                             (into [(str "EXPLAIN QUERY PLAN " (first sql))]
                                                   (rest sql)) opts)))
                    (execute! conn sql opts))]
      (is (= 2 (:eligible-count
                (retention/estimate admin :sqlite-test/keyed *tenant-id* 10)))))
    (is (seq @plan))
    (doseq [alias ["k0" "c0"]]
      (is (some #(and (clojure.string/includes? (:detail %) (str "SEARCH " alias " "))
                      (clojure.string/includes? (:detail %) "tenant_id=? AND event_id=?"))
                @plan)
          (str alias " must probe tags for one event, not scan the tenant")))))

(deftest compaction-yields-to-an-append-already-in-the-write-queue
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        entered (promise) release (promise)
        order (atom [])
        first? (atom true)
        compact-direct @#'sqlite-core/compact-events-direct!
        append-direct @#'sqlite-core/append-direct
        coordinator (get-in *event-store* [:state ::sqlite-core/write-coordinator])]
    (with-redefs [time/now (constantly old)]
      (dotimes [n 2] (append-event! :sqlite-test/ephemeral #{} {:value n})))
    (retention/activate! admin :sqlite-test/ephemeral)
    (with-redefs-fn
      {#'sqlite-core/compact-events-direct!
       (fn [store request]
         (when (compare-and-set! first? true false)
           (deliver entered true)
           @release)
         (swap! order conj :compact)
         (compact-direct store request))
       #'sqlite-core/append-direct
       (fn [store args]
         (swap! order conj :append)
         (append-direct store args))}
      (fn []
        (let [first-batch (future (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 1))]
          (try
            (is (= true (deref entered 5000 ::timeout)))
            (let [appended (future (append-event! :test/alpha #{} {:live true}))]
              (loop [remaining 1000]
                (when (and (zero? (.size (.getQueue coordinator))) (pos? remaining))
                  (Thread/sleep 5)
                  (recur (dec remaining))))
              (is (= 1 (.size (.getQueue coordinator))))
              (let [second-batch (future (retention/compact! admin :sqlite-test/ephemeral *tenant-id* 1))]
                (deliver release true)
                (is (map? (deref first-batch 5000 ::timeout)))
                (is (= :test/alpha (:event/type (deref appended 5000 ::timeout))))
                (is (map? (deref second-batch 5000 ::timeout)))
                (is (= [:compact :append :compact] @order))))
            (finally (deliver release true))))))))
