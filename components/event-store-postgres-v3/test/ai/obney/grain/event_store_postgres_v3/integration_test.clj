(ns ai.obney.grain.event-store-postgres-v3.integration-test
  (:require [clojure.test :refer :all]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [ai.obney.grain.event-store-v3.interface.backend :as backend]
            [ai.obney.grain.event-store-postgres-v3.core :as pg-core]
            [ai.obney.grain.event-retention.interface :as retention]
            [ai.obney.grain.event-store-v3.interface.compaction :as compaction]
            [ai.obney.grain.fressian-util.interface :as fressian]
            [ai.obney.grain.time.interface :as time]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [cognitect.anomalies :as anom]
            [com.brunobonacci.mulog.core :as mulog-core]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [clj-uuid :as uuid])
  (:import [java.time OffsetDateTime ZoneOffset]
           [java.util UUID]))

;; -------------------- ;;
;; Schema Registration  ;;
;; -------------------- ;;

(defschemas test-event-schemas
  {:test/alpha [:map]
   :test/beta  [:map]
   :test/gamma [:map]
   :hello/world [:map]})

(es/defevent :postgres-test/ephemeral
  "Postgres retention integration event"
  {:schema [:map [:value :int]]
   :history {:retain-at-least "P1D"}})

(es/defevent :postgres-test/keyed
  "Postgres keyed retention integration event"
  {:schema [:map [:value :int]]
   :history {:retain-at-least "P1D"
             :keep-latest-per {:tags #{:node}}}})

(es/defevent :postgres-test/composite-keyed
  "Postgres composite-key retention integration event"
  {:schema [:map [:value :int]]
   :history {:retain-at-least "P1D"
             :keep-latest-per {:tags #{:node :region}}}})

;; -------------------- ;;
;; Config & Dynamic Var ;;
;; -------------------- ;;

(def ^:dynamic *event-store* nil)
(def ^:dynamic *tenant-id* nil)

(defn pg-config []
  {:conn {:type          :postgres
          :server-name   (or (System/getenv "PG_HOST") "localhost")
          :port-number   (or (System/getenv "PG_PORT") "5432")
          :username      (or (System/getenv "PG_USER") "postgres")
          :password      (or (System/getenv "PG_PASSWORD") "password")
          :database-name (or (System/getenv "PG_DATABASE") "obneyai")}})

(defn pg-pool []
  (get-in *event-store* [:state ::pg-core/connection-pool]))

;; ---------- ;;
;; Fixtures   ;;
;; ---------- ;;

(defn once-fixture [f]
  (if (= "true" (System/getenv "PG_EVENT_STORE_TESTS"))
    (let [store (es/start (pg-config))]
      (binding [*event-store* store]
        (try
          (f)
          (finally
            (es/stop store)))))
    (println "SKIPPING Postgres v3 integration tests (set PG_EVENT_STORE_TESTS=true to enable)")))

(defn each-fixture [f]
  (binding [*tenant-id* (uuid/v4)]
    ;; Clean slate per test — truncate cascades to events via FK
    (jdbc/execute! (pg-pool) ["TRUNCATE grain.tenants CASCADE"])
    (f)))

(use-fixtures :once once-fixture)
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

(deftest privileged-retention-compaction-is-durable
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        deleted (with-redefs [time/now (constantly old)]
                  (append-event! :postgres-test/ephemeral #{} {:value 1}))
        retained (append-event! :postgres-test/ephemeral #{} {:value 2})]
    (retention/activate! admin :postgres-test/ephemeral)
    (let [receipt (retention/compact! admin :postgres-test/ephemeral *tenant-id* 100)]
      (is (= #{(:event/id deleted)} (:retention/deleted-event-ids receipt)))
      (is (= [(:event/id retained)]
             (mapv :event/id
                   (read-events {:types #{:postgres-test/ephemeral}}))))
      (is (= 1 (count (read-events {:types #{compaction/compaction-receipt-type}})))))))

(deftest retention-selection-does-not-decode-unrelated-payloads
  (let [admin (retention/administration *event-store*)
        old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        targets (with-redefs [time/now (constantly old)]
                  (mapv #(append-event! :postgres-test/ephemeral #{} {:value %})
                        (range 25)))]
    (dotimes [n 200]
      (append-event! :test/alpha #{} {:unrelated n :payload (apply str (repeat 256 "x"))}))
    (retention/activate! admin :postgres-test/ephemeral)
    (let [decode-count (atom 0)
          original-decode fressian/decode
          estimate (with-redefs [fressian/decode
                                 (fn [bytes]
                                   (swap! decode-count inc)
                                   (original-decode bytes))]
                     (retention/estimate admin :postgres-test/ephemeral *tenant-id* 1))]
      (is (= [(:event/id (first targets))] (:eligible-event-ids estimate)))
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
          [(append-event! :postgres-test/keyed #{[:node node-a]} {:value 1})
           (append-event! :postgres-test/keyed #{[:node node-b]} {:value 2})])
        _new-a (append-event! :postgres-test/keyed #{[:node node-a]} {:value 4})
        _new-b (append-event! :postgres-test/keyed #{[:node node-b]} {:value 5})
        admin (retention/administration *event-store* {:clock (constantly now)})]
    (retention/activate! admin :postgres-test/keyed)
    (let [ambiguous (with-redefs [time/now (constantly old)]
                      (append-event! :postgres-test/keyed
                                     #{[:node ambiguous-a] [:node ambiguous-b]}
                                     {:value 3}))
          estimate (retention/estimate admin :postgres-test/keyed *tenant-id* 2)
          receipt (retention/compact! admin :postgres-test/keyed *tenant-id* 2)
          expected [(:event/id old-a) (:event/id old-b)]]
      (is (= expected (:eligible-event-ids estimate)))
      (is (= (set expected) (:retention/deleted-event-ids receipt)))
      (is (some #{(:event/id ambiguous)}
                (map :event/id (read-events {:types #{:postgres-test/keyed}})))))))

(deftest composite-retention-tags-form-one-key
  (let [now (OffsetDateTime/now ZoneOffset/UTC)
        old (.minusDays now 3)
        node (uuid/v4)
        east (uuid/v4)
        west (uuid/v4)
        [old-east old-west]
        (with-redefs [time/now (constantly old)]
          [(append-event! :postgres-test/composite-keyed
                          #{[:node node] [:region east]} {:value 1})
           (append-event! :postgres-test/composite-keyed
                          #{[:node node] [:region west]} {:value 2})])
        _new-east (append-event! :postgres-test/composite-keyed
                                 #{[:node node] [:region east]} {:value 3})
        _new-west (append-event! :postgres-test/composite-keyed
                                 #{[:node node] [:region west]} {:value 4})
        admin (retention/administration *event-store* {:clock (constantly now)})]
    (retention/activate! admin :postgres-test/composite-keyed)
    (is (= [(:event/id old-east) (:event/id old-west)]
           (:eligible-event-ids
            (retention/estimate admin :postgres-test/composite-keyed *tenant-id* 10))))))

;; ======================== ;;
;; A. Lifecycle (3 tests)   ;;
;; ======================== ;;

(defn pg-config-with-auth []
  {:conn {:type          :postgres
          :server-name   (or (System/getenv "PG_HOST") "localhost")
          :port-number   (or (System/getenv "PG_PORT") "5432")
          :database-name (or (System/getenv "PG_DATABASE") "obneyai")
          :auth {:type     :password
                 :username (or (System/getenv "PG_USER") "postgres")
                 :password (or (System/getenv "PG_PASSWORD") "password")}}})

(deftest start-and-stop-without-error
  (let [store (es/start (pg-config))]
    (try
      (is (some? store))
      (finally
        (es/stop store)))))

(deftest start-and-stop-with-auth-password
  (let [store (es/start (pg-config-with-auth))]
    (try
      (is (some? store))
      (let [tenant-id (uuid/v4)
            event (es/->event {:type :test/alpha :tags #{} :body {:val 1}})]
        (es/append store {:tenant-id tenant-id :events [event]})
        (let [events (into [] (es/read store {:tenant-id tenant-id}))]
          (is (pos? (count events)))))
      (finally
        (es/stop store)))))

(deftest idempotent-initialization
  (let [store (es/start (pg-config))]
    (try
      (let [tenant-id (uuid/v4)
            event (es/->event {:type :test/alpha :tags #{} :body {:from "second-store"}})]
        (es/append store {:tenant-id tenant-id :events [event]})
        (let [events (into [] (es/read store {:tenant-id tenant-id}))]
          (is (pos? (count events)))))
      (finally
        (es/stop store)))))

(deftest initialized-store-can-start-during-an-append
  (let [starting (jdbc/with-transaction [writer (pg-pool)]
                   (jdbc/execute! writer ["LOCK TABLE grain.tenants, grain.events IN ROW EXCLUSIVE MODE"])
                   (let [started (future (es/stop (es/start (pg-config))) :started)]
                     (is (= :started (deref started 5000 :blocked-on-writer)))
                     started))]
    @starting))

(deftest schema-tables-and-indexes-created
  (let [opts {:builder-fn rs/as-unqualified-maps}
        tables (jdbc/execute! (pg-pool)
                 ["SELECT table_name FROM information_schema.tables WHERE table_schema = 'grain'"]
                 opts)
        indexes (jdbc/execute! (pg-pool)
                  ["SELECT indexname FROM pg_indexes WHERE schemaname = 'grain'"]
                  opts)
        policies (jdbc/execute! (pg-pool)
                   ["SELECT policyname FROM pg_policies WHERE schemaname = 'grain'"]
                   opts)
        table-names (set (map :table_name tables))
        index-names (set (map :indexname indexes))
        policy-names (set (map :policyname policies))]
    (is (contains? table-names "events"))
    (is (contains? table-names "tenants"))
    (is (contains? index-names "idx_events_tenant_type"))
    (is (contains? index-names "idx_events_tenant_tags_gin"))
    (is (contains? index-names "idx_events_tenant_id_order"))
    (is (contains? policy-names "tenant_isolation"))))

;; ================================ ;;
;; B. Basic Append & Read (8 tests) ;;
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
  (let [event (append-event! :test/alpha #{}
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
  (let [odt (OffsetDateTime/now (java.time.ZoneOffset/of "-05:00"))
        inst (java.time.Instant/now)
        _event (append-event! :test/alpha #{}
                 {:started-at odt
                  :recorded-at inst
                  :nested {:deadlines [odt odt]}})
        read (first (non-tx-events (read-events {})))]
    (is (instance? OffsetDateTime (:started-at read)))
    (is (= odt (:started-at read)))
    (is (= (.getOffset odt) (.getOffset ^OffsetDateTime (:started-at read)))
        "Non-UTC offset is preserved, not normalized to UTC")
    (is (instance? java.time.Instant (:recorded-at read)))
    (is (= inst (:recorded-at read)))
    (is (= [odt odt] (get-in read [:nested :deadlines]))
        "java.time values round-trip inside nested Clojure collections too")))

(deftest events-with-multiple-tags
  (let [id1 (uuid/v4)
        id2 (uuid/v4)
        id3 (uuid/v4)
        event (append-event! :test/alpha #{[:user id1] [:org id2] [:team id3]})
        read (first (non-tx-events (read-events {})))]
    (is (= #{[:user id1] [:org id2] [:team id3]} (:event/tags read)))))

(deftest events-with-qualified-keyword-types
  (let [event (append-event! :hello/world #{} {:msg "hi"})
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
;; C. Read Filtering (9 tests)  ;;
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
;; D. Batch Read (7 tests)    ;;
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

(deftest commit-order-is-established-before-reversing-or-limiting-pg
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
;; E. CAS — Compare and Swap (5 tests)   ;;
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
;; F. Transaction Metadata (2 tests)      ;;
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
;; G. Reducible Behavior (5 tests)   ;;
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
                 (fn [a b] (update a :count (fnil inc 0)))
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
;; H. Edge Cases (5 tests)    ;;
;; ========================== ;;

(deftest empty-event-store-read
  (let [events (read-events {})]
    (is (empty? events))))

(deftest events-with-empty-tags-set
  (let [event (append-event! :test/alpha #{})
        read (first (non-tx-events (read-events {})))]
    (is (= #{} (:event/tags read)))))

(deftest large-number-of-events
  (let [events (mapv #(es/->event {:type :test/alpha :tags #{} :body {:n %}})
                     (range 150))]
    (es/append *event-store* {:tenant-id *tenant-id* :events events})
    (let [read (non-tx-events (read-events {:types #{:test/alpha}}))]
      (is (= 150 (count read))))))

;; Allium: store/ConnectionFailureIsDiagnostic, with a server that cannot be
;; reached rather than a constructed SQLException.
(deftest unreachable-server-records-a-connection-failure-at-start
  (let [metrics (atom [])]
    (with-redefs [mulog-core/log* (fn [_ event-name pairs]
                                    (swap! metrics conj (assoc (apply hash-map pairs)
                                                               :mulog/event-name event-name)))]
      (is (thrown? Exception
                   (es/start (update (pg-config) :conn assoc :port-number "1")))))
    (is (= [{:backend "postgres" :operation "start" :outcome "failed"}]
           (->> @metrics
                (filter #(= "EventStoreConnectionFailure" (:metric/name %)))
                (mapv :metric/dimensions))))))

;; Allium: PostgresTelemetry.PoolStateIsSampled, on HikariCP (JVM) and
;; jolt-lang/db's pool (Jolt) alike.
(deftest pool-state-is-sampled-and-saturation-recorded
  (let [store (es/start (update (pg-config) :conn assoc :maximum-pool-size 1))
        metrics (atom [])
        read! #(into [] (es/read store {:tenant-id *tenant-id*}))]
    (try
      (with-redefs [mulog-core/log* (fn [_ event-name pairs]
                                      (swap! metrics conj (assoc (apply hash-map pairs)
                                                                 :mulog/event-name event-name)))]
        (let [held (jdbc/get-connection (get-in store [:state ::pg-core/connection-pool]))]
          (try
            (let [waiting (future (read!))]
              (Thread/sleep 300)
              ;; This read samples while the first waits for the only connection.
              (let [sampling (future (read!))]
                (Thread/sleep 300)
                (.close held)
                (is (vector? (deref waiting 10000 ::timeout)))
                (is (vector? (deref sampling 10000 ::timeout)))))
            (finally (when-not (.isClosed held) (.close held))))))
      (let [names (set (keep :metric/name @metrics))]
        (is (every? names ["PostgresPoolActive" "PostgresPoolIdle" "PostgresPoolPending"])
            (str "gauges sampled: " (sort (filter #(re-find #"Pool" %) names))))
        (is (contains? names "PostgresPoolSaturated")))
      (finally (es/stop store)))))

;; Allium: store/WriteContention, with the server's own lock timeout (55P03)
;; rather than a constructed SQLException.
(deftest server-lock-timeouts-are-retried-then-reported-busy
  (let [store (es/start (update (pg-config) :conn assoc
                                :write-lock-timeout-ms 200 :write-max-retries 2
                                :write-retry-backoff-ms 50 :write-retry-max-backoff-ms 100))
        append! #(es/append store {:tenant-id *tenant-id*
                                   :events [(es/->event {:type :test/alpha :tags #{} :body {}})]})
        lock-key (pg-core/tenant-lock-key *tenant-id*)]
    (try
      (with-open [holder (jdbc/get-connection (pg-pool))]
        (jdbc/execute! holder ["SELECT pg_advisory_lock(?)" lock-key])
        (let [result (append!)]
          (is (= ::anom/busy (::anom/category result)))
          (is (= 3 (:event-store/attempts result))))
        (let [release (future (Thread/sleep 300)
                              (jdbc/execute! holder ["SELECT pg_advisory_unlock(?)" lock-key]))
              result (append!)]
          @release
          (is (nil? (::anom/category result)))
          (is (= 1 (count (non-tx-events (into [] (es/read store {:tenant-id *tenant-id*}))))))))
      (finally (es/stop store)))))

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
    (let [all (non-tx-events (read-events {:types #{:test/alpha}}))]
      (is (= 50 (count all))))))

(deftest read-empty-filter-returns-all
  (append-event! :test/alpha #{} {:n 1})
  (append-event! :test/beta #{} {:n 2})
  (let [all (read-events {})]
    ;; 2 user events + 2 tx events
    (is (= 4 (count all)))
    (is (= 2 (count (non-tx-events all))))
    (is (= 2 (count (tx-events all))))))

;; =============================== ;;
;; I. Data Integrity (5 tests)     ;;
;; =============================== ;;

(deftest tag-round-trip-with-qualified-keywords
  (let [id (uuid/v4)
        event (append-event! :test/alpha #{[:ns/entity-type id]})
        read (first (non-tx-events (read-events {})))]
    (is (= #{[:ns/entity-type id]} (:event/tags read)))))

(deftest tag-round-trip-with-simple-keywords
  (let [id (uuid/v4)
        event (append-event! :test/alpha #{[:user id]})
        read (first (non-tx-events (read-events {})))]
    (is (= #{[:user id]} (:event/tags read)))))

(deftest type-round-trip-keywords-preserved
  (let [event (append-event! :hello/world #{} {:msg "test"})
        read (first (non-tx-events (read-events {})))]
    (is (= :hello/world (:event/type read)))))

(deftest uuid-v7-ordering-preserved
  (let [evt1 (append-event! :test/alpha #{} {:n 1})
        evt2 (append-event! :test/alpha #{} {:n 2})
        evt3 (append-event! :test/alpha #{} {:n 3})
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
;; J. Tenant Isolation (5 tests)            ;;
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
    ;; Each tenant should see exactly their 10 events
    (doseq [tenant-id tenants]
      (let [events (non-tx-events (into [] (es/read store {:tenant-id tenant-id})))]
        (is (= 10 (count events)))))))

(deftest auto-tenant-registration
  (let [tenant-id (uuid/v4)
        event (es/->event {:type :test/alpha :tags #{} :body {:n 1}})]
    (es/append *event-store* {:tenant-id tenant-id :events [event]})
    (let [tenants (jdbc/execute! (pg-pool)
                    ["SELECT id FROM grain.tenants WHERE id = ?" tenant-id]
                    {:builder-fn rs/as-unqualified-maps})]
      (is (= 1 (count tenants)))
      (is (= tenant-id (:id (first tenants)))))))

(deftest fressian-data-stored-as-bytea
  (let [event (append-event! :test/alpha #{} {:val 99})]
    (let [raw-row (first (jdbc/execute! (pg-pool)
                           ["SELECT data FROM grain.events WHERE id = ?" (:event/id event)]
                           {:builder-fn rs/as-unqualified-maps}))]
      (is (some? (:data raw-row)) "data column should be non-NULL")
      (is (instance? (Class/forName "[B") (:data raw-row)) "data should be a byte array"))))

;; ===================================================== ;;
;; Reverse / Limit single-read primitive (parity)        ;;
;; ===================================================== ;;

(deftest reverse-returns-descending-by-id-pg
  (let [e1 (append-event! :test/alpha #{} {:n 1})
        e2 (append-event! :test/alpha #{} {:n 2})
        e3 (append-event! :test/alpha #{} {:n 3})
        events (non-tx-events (read-events {:types #{:test/alpha} :reverse? true}))]
    (is (= [(:event/id e3) (:event/id e2) (:event/id e1)]
           (mapv :event/id events)))))

(deftest reverse-limit-1-returns-single-newest-pg
  (let [_e1 (append-event! :test/alpha #{} {:n 1})
        _e2 (append-event! :test/alpha #{} {:n 2})
        e3 (append-event! :test/alpha #{} {:n 3})
        events (read-events {:types #{:test/alpha} :reverse? true :limit 1})]
    (is (= 1 (count events)))
    (is (= (:event/id e3) (:event/id (first events))))))

(deftest reverse-limit-1-with-type-and-tag-pg
  (let [pid (uuid/v4)
        _e1 (append-event! :test/alpha #{[:processor pid]} {:n 1})
        e2 (append-event! :test/alpha #{[:processor pid]} {:n 2})
        events (read-events {:types #{:test/alpha}
                             :tags #{[:processor pid]}
                             :reverse? true :limit 1})]
    (is (= 1 (count events)))
    (is (= (:event/id e2) (:event/id (first events))))))

(deftest limit-without-reverse-returns-oldest-pg
  (let [e1 (append-event! :test/alpha #{} {:n 1})
        _e2 (append-event! :test/alpha #{} {:n 2})
        events (read-events {:types #{:test/alpha} :limit 1})]
    (is (= 1 (count events)))
    (is (= (:event/id e1) (:event/id (first events))))))


(deftest committed-head-does-not-decode-the-latest-batch
  (let [other (uuid/v4)]
    (is (nil? (es/head *event-store* *tenant-id*)))
    (es/append *event-store*
               {:tenant-id *tenant-id*
                :events (mapv (fn [n] (es/->event {:type :test/alpha :body {:value n}})) (range 100))})
    (let [expected (:event/id (first (into [] (es/read *event-store*
                                                       {:tenant-id *tenant-id* :reverse? true :limit 1}))))
          unexpected (fn [& _] (throw (ex-info "Head must not decode events or enumerate tenants" {})))]
      (with-redefs [fressian/decode unexpected pg-core/read unexpected pg-core/tenants unexpected]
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
    (jdbc/with-transaction [tx (pg-pool) {:rollback-only true}]
      (jdbc/execute! tx ["UPDATE grain.tenants SET last_event_id = ? WHERE id = ?"
                         (uuid/v7) *tenant-id*])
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
        _ (append! *tenant-id* [(event :postgres-test/ephemeral #{} 0)
                              (event :test/alpha #{} 0)])
        members (append! *tenant-id* [(event :postgres-test/ephemeral #{} 1)
                                   (event :postgres-test/ephemeral #{} 2)
                                   (event :postgres-test/keyed #{[:node node]} 3)])
        marker (last (read-all *tenant-id*))
        _ (append! *tenant-id* [(event :postgres-test/keyed #{[:node node]} 4)])
        _ (append! other-tenant [(event :postgres-test/ephemeral #{} 5)])
        original-markers (filterv #(= :grain/tx (:event/type %)) (read-all *tenant-id*))
        other-before (read-all other-tenant)]
    (retention/activate! admin :postgres-test/ephemeral)
    (retention/activate! admin :postgres-test/keyed)
    (let [system-before (read-all compaction/system-tenant-id)]
      (testing "partial deletion preserves the original markers and metadata"
        (dotimes [_ 3]
          (is (zero? (:eligible-transaction-count
                      (retention/estimate admin :postgres-test/ephemeral *tenant-id* 1))))
          (is (= #{} (:retention/deleted-transaction-ids
                       (retention/compact! admin :postgres-test/ephemeral *tenant-id* 1))))
          (is (every? (set (read-all *tenant-id*)) original-markers))))
      (testing "another policy removes the last member and its marker together"
        (let [estimate (retention/estimate admin :postgres-test/keyed *tenant-id* 1)
              receipt (retention/compact! admin :postgres-test/keyed *tenant-id* 1)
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
          (is (= 1 (get-in (retention/status admin :postgres-test/keyed *tenant-id*)
                           [:latest-compaction :deleted-transaction-count])))
          (is (nil? (retention/compact! admin :postgres-test/keyed *tenant-id* 1)))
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
                    :events [(es/->event {:type :postgres-test/ephemeral :body {:value 1}})]}))
    (retention/activate! admin :postgres-test/ephemeral)
    (let [before (into [] (es/read *event-store* {:tenant-id *tenant-id*}))
          head (es/head *event-store* *tenant-id*)]
      (with-redefs [pg-core/insert-events (fn [& _] (throw (ex-info "injected receipt failure" {})))]
        (is (thrown-with-msg? Exception #"injected receipt failure"
              (retention/compact! admin :postgres-test/ephemeral *tenant-id* 10))))
      (is (= before (into [] (es/read *event-store* {:tenant-id *tenant-id*}))))
      (is (= head (es/head *event-store* *tenant-id*)))
      (let [receipt (retention/compact! admin :postgres-test/ephemeral *tenant-id* 10)]
        (is (= #{(:event/id (last before))} (:retention/deleted-transaction-ids receipt)))
        (is (= 2 (count (into [] (es/read *event-store* {:tenant-id *tenant-id*})))))))))

(deftest retention-removes-a-shared-marker-once-per-batch
  (let [old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        admin (retention/administration *event-store*)
        members (with-redefs [time/now (constantly old)]
                  (es/append *event-store*
                               {:tenant-id *tenant-id*
                                :events (mapv (fn [n]
                                                (es/->event {:type :postgres-test/ephemeral
                                                                :body {:value n}}))
                                              (range 3))}))
        marker-id (es/head *event-store* *tenant-id*)]
    (retention/activate! admin :postgres-test/ephemeral)
    (let [estimate (retention/estimate admin :postgres-test/ephemeral *tenant-id* 3)
          receipt (retention/compact! admin :postgres-test/ephemeral *tenant-id* 3)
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
                (append-event! :postgres-test/ephemeral #{} {:value 1}))
        marker-id (es/head *event-store* *tenant-id*)
        original @#'pg-core/removable-transaction-ids
        compacted? (atom false)]
    (retention/activate! admin :postgres-test/ephemeral)
    (let [estimate
          (with-redefs-fn
            {#'pg-core/removable-transaction-ids
             (fn [conn tenant-id eligible]
               ;; Commit a competing compaction after the estimate selects its
               ;; events but before it loads their markers, on another connection.
               (when (compare-and-set! compacted? false true)
                 (retention/compact! admin :postgres-test/ephemeral *tenant-id* 10))
               (original conn tenant-id eligible))}
            #(retention/estimate admin :postgres-test/ephemeral *tenant-id* 10))]
      (is @compacted?)
      (is (= [(:event/id event)] (:eligible-event-ids estimate)))
      (is (= [marker-id] (:eligible-transaction-ids estimate)))
      (is (nil? (retention/compact! admin :postgres-test/ephemeral *tenant-id* 10))))))

(deftest keyed-retention-matches-reference-selection-across-pages-and-tenants
  (let [now (OffsetDateTime/now ZoneOffset/UTC)
        old (.minusDays now 3)
        cutoff (.minusDays now 1)
        tenants [*tenant-id* (uuid/v4)]
        nodes (vec (repeatedly 71 uuid/v4))
        regions (vec (repeatedly 3 uuid/v4))]
    (doseq [tenant tenants
            type [:postgres-test/keyed :postgres-test/composite-keyed]
            n (range 320)]
      (let [node (nth nodes (mod n 71))
            region (nth regions (mod (quot n 7) 3))
            tags (cond-> #{[:node node] [:region region] [:unrelated (nth nodes (mod (inc n) 71))]}
                   (zero? (mod n 11)) (disj [:node node])
                   (zero? (mod n 13)) (conj [:node (nth nodes (mod (inc n) 71))])
                   (zero? (mod n 17)) (conj [:region (nth regions (mod (inc (quot n 7)) 3))]))]
        (with-redefs [time/now (constantly (if (zero? (mod n 5)) now old))]
          (es/append *event-store* {:tenant-id tenant
                                   :events [(es/->event {:type type :tags tags :body {:value n}})]}))))
    (doseq [tenant tenants
            type [:postgres-test/keyed :postgres-test/composite-keyed]
            limit [1 2 7 31 64 65 1000]]
      (let [events (into [] (es/read *event-store* {:tenant-id tenant :types #{type}}))
            policy (:history/normalized (es/event-definition type))
            expected (mapv :event/id (compaction/eligible-events events type policy cutoff limit))
            actual (jdbc/with-transaction [conn (pg-pool)]
                     (#'pg-core/eligible-event-metadata conn tenant type policy cutoff limit))]
        (is (= expected (mapv :event/id actual)) (str type " limit=" limit " tenant=" tenant))))))

(deftest keyed-retention-pages-past-protected-newest-events
  (let [old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        admin (retention/administration *event-store*)
        shared (uuid/v4)
        _ (with-redefs [time/now (constantly old)]
            (dotimes [n 20]
              (append-event! :postgres-test/keyed #{[:node (uuid/v4)]} {:value n})))
        targets (with-redefs [time/now (constantly old)]
                  (mapv #(append-event! :postgres-test/keyed #{[:node shared]} {:value %}) (range 3)))]
    (retention/activate! admin :postgres-test/keyed)
    (let [estimate (retention/estimate admin :postgres-test/keyed *tenant-id* 2)
          receipt (retention/compact! admin :postgres-test/keyed *tenant-id* 2)]
      (is (= (mapv :event/id (take 2 targets)) (:eligible-event-ids estimate)))
      (is (= (set (:eligible-event-ids estimate)) (:retention/deleted-event-ids receipt)))
      (is (= 2 (count (:retention/deleted-transaction-ids receipt))))
      (is (zero? (:eligible-count (retention/estimate admin :postgres-test/keyed *tenant-id* 2))))
      (is (nil? (retention/compact! admin :postgres-test/keyed *tenant-id* 2)))
      (is (= 21 (count (read-events {:types #{:postgres-test/keyed}})))))))

(deftest batched-marker-lookup-rejects-missing-ownership
  (let [old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        admin (retention/administration *event-store*)
        target (with-redefs [time/now (constantly old)]
                 (append-event! :postgres-test/ephemeral #{} {:value 1}))
        marker-id (es/head *event-store* *tenant-id*)]
    ;; There is a following marker, but it does not own the selected event.
    (append-event! :test/alpha #{} {:value 2})
    (retention/activate! admin :postgres-test/ephemeral)
    (jdbc/execute! (pg-pool) ["DELETE FROM grain.events WHERE tenant_id=? AND id=?" *tenant-id* marker-id])
    (let [before (read-events {}) head (es/head *event-store* *tenant-id*)]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no matching transaction marker"
            (retention/compact! admin :postgres-test/ephemeral *tenant-id* 100)))
      (is (= before (read-events {})))
      (is (= head (es/head *event-store* *tenant-id*)))
      (is (some #(= (:event/id target) (:event/id %)) (read-events {}))))))

(deftest marker-membership-checks-span-large-append-batches
  (let [old (.minusDays (OffsetDateTime/now ZoneOffset/UTC) 3)
        admin (retention/administration *event-store*)
        members (with-redefs [time/now (constantly old)]
                  (append-events! (into [{:type :postgres-test/ephemeral :body {:value 1}}]
                                        (map (fn [n] {:type :test/alpha :body {:value n}}))
                                        (range 5001))))
        marker (last (read-events {}))]
    (retention/activate! admin :postgres-test/ephemeral)
    (let [receipt (retention/compact! admin :postgres-test/ephemeral *tenant-id* 100)]
      (is (= #{(:event/id (first members))} (:retention/deleted-event-ids receipt)))
      (is (= #{} (:retention/deleted-transaction-ids receipt)))
      (is (some #{marker} (read-events {:types #{:grain/tx}})))
      (is (= 5001 (count (read-events {:types #{:test/alpha}})))))))
