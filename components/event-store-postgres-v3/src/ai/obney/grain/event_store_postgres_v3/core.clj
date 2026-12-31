(ns ai.obney.grain.event-store-postgres-v3.core
  (:refer-clojure :exclude [read])
  (:require [ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
            [ai.obney.grain.event-store-v3.interface.protocol :as p :refer [EventStore start-event-store]]
            [ai.obney.grain.event-store-v3.interface.compaction :as compaction]
            [ai.obney.grain.event-store-v3.interface.backend :refer [prepare-append single-tag-union]]
            [ai.obney.grain.time.interface :as time]
            [ai.obney.grain.event-store-postgres-v3.interface.datasource :as datasource]
            [ai.obney.grain.event-store-v3.interface.write-retry :as retry]
            [ai.obney.grain.fressian-util.interface :as fressian-util]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [com.brunobonacci.mulog :as u]
            [integrant.core :as ig]
            [hikari-cp.core :as hikari]
            [cognitect.anomalies :as anom]
            [clojure.string :as string]))

;; --------------------- ;;
;; Advisory Lock Mapping  ;;
;; --------------------- ;;

(defn tenant-lock-key
  "Maps a tenant UUID to a bigint for use with pg_advisory_xact_lock.
   Uses the most significant 64 bits of the UUID."
  [^java.util.UUID tenant-id]
  (.getMostSignificantBits tenant-id))

;; -------------------------- ;;
;; Event Store Initialization ;;
;; -------------------------- ;;

(defn init-idempotently
  [{::keys [connection-pool] :as _event-store}]
  (u/trace
   ::initializing-event-store-idempotently
   []
   (jdbc/with-transaction [conn connection-pool]
     ;; Serialize initializers in the two-integer advisory lock space. Appends
     ;; use bigint keys and never take this lock.
     (jdbc/execute! conn ["SELECT pg_advisory_xact_lock(hashtext('grain'), hashtext('events-schema'))"])
     (doseq [statement ["CREATE SCHEMA IF NOT EXISTS grain;"

                        "CREATE TABLE IF NOT EXISTS grain.tenants (
                          id UUID PRIMARY KEY
                         );"

                        "CREATE TABLE IF NOT EXISTS grain.events (
                          tenant_id UUID         NOT NULL REFERENCES grain.tenants(id),
                          id        UUID         NOT NULL,
                          time      TIMESTAMPTZ  NOT NULL,
                          type      TEXT         NOT NULL,
                          tags      TEXT[]       NOT NULL,
                          data      BYTEA        NOT NULL,
                          PRIMARY KEY (tenant_id, id)
                         );"

                        "DO $$ BEGIN
                          IF NOT (SELECT relrowsecurity FROM pg_class WHERE oid = 'grain.events'::regclass) THEN
                            ALTER TABLE grain.events ENABLE ROW LEVEL SECURITY;
                          END IF;
                          IF NOT EXISTS (
                            SELECT 1 FROM pg_policies
                            WHERE tablename = 'events' AND schemaname = 'grain' AND policyname = 'tenant_isolation'
                          ) THEN
                            CREATE POLICY tenant_isolation ON grain.events
                              USING (tenant_id = current_setting('app.tenant_id', true)::uuid)
                              WITH CHECK (tenant_id = current_setting('app.tenant_id', true)::uuid);
                          END IF;
                          IF NOT EXISTS (
                            SELECT 1 FROM pg_attribute WHERE attrelid = 'grain.tenants'::regclass
                              AND attname = 'last_event_id' AND NOT attisdropped
                          ) THEN
                            ALTER TABLE grain.tenants ADD COLUMN last_event_id UUID;
                          END IF;
                         END $$;"]]
       (jdbc/execute! conn [statement]))
     ;; CREATE INDEX IF NOT EXISTS still takes a table lock that conflicts with writers.
     (let [existing (into #{} (map :indexname)
                          (jdbc/execute! conn ["SELECT indexname FROM pg_indexes
                                                WHERE schemaname = 'grain' AND tablename = 'events'"]
                                         {:builder-fn rs/as-unqualified-lower-maps}))]
       (doseq [[index definition] [["idx_events_tenant_type" "(tenant_id, type)"]
                                   ["idx_events_tenant_type_id" "(tenant_id, type, id)"]
                                   ["idx_events_tenant_type_time_id" "(tenant_id, type, time, id)"]
                                   ["idx_events_tenant_tags_gin" "USING GIN (tags)"]
                                   ["idx_events_tenant_id_order" "(tenant_id, id)"]]
               :when (not (contains? existing index))]
         (jdbc/execute! conn [(str "CREATE INDEX IF NOT EXISTS " index " ON grain.events " definition)]))))))

;; --------------------------- ;;
;; Integrant / Lifecycle Setup ;;
;; --------------------------- ;;

(defn start
  [config]
  (retry/policy config)
  (u/trace
   ::starting-event-store
   []
   (let [system (ig/init
                 {::config config
                  ::connection-pool {::config (ig/ref ::config)}})]
     (init-idempotently system)
     system)))

(defn stop
  [event-store]
  (u/trace
   ::stopping-event-store
   []
   (ig/halt! event-store)))

;; ---------------;;
;; Integrant keys ;;
;; -------------- ;;

(defmethod ig/init-key ::config [_ config]
  config)

(defmethod ig/init-key ::connection-pool [_ {::keys [config]}]
  (try
    (datasource/make-datasource config)
    (catch Throwable t
      (u/log ::error-creating-connection-pool :error t)
      (throw t))))

(defmethod ig/halt-key! ::connection-pool [_ connection-pool]
  (hikari/close-datasource connection-pool))

;; -------------- ;;
;; Data Transform  ;;
;; -------------- ;;

(defn parse-tags
  "Parse tags from PostgreSQL string array format to set of tuples"
  [tags-array]
  (when tags-array
    (let [tags-vec (if (instance? org.postgresql.jdbc.PgArray tags-array)
                     (.getArray tags-array)
                     tags-array)]
      (when (seq tags-vec)
        (->> tags-vec
             (map #(let [[entity-type entity-id] (string/split % #":" 2)]
                     [(keyword entity-type) (java.util.UUID/fromString entity-id)]))
             (into #{}))))))

(defn key-fn
  [k]
  (if (qualified-keyword? k)
    (str (namespace k) "/" (name k))
    (str (name k))))

(defn- placeholders [n]
  (string/join "," (repeat n "?")))

(defn- ->offset-date-time
  "Convert a java.sql.Timestamp to java.time.OffsetDateTime (UTC)."
  [^java.sql.Timestamp ts]
  (.atOffset (.toInstant ts) java.time.ZoneOffset/UTC))

(defn transform-row
  "Transform PostgreSQL row to event schema format"
  [{:keys [id time type tags data] :as row}]
  (try
    (let [body-data (when data (fressian-util/decode data))
          parsed-tags (parse-tags tags)]
      (merge
       {:event/id id
        :event/timestamp (->offset-date-time time)
        :event/type (keyword (string/replace type #"^:" ""))
        :event/tags (or parsed-tags #{})}
       body-data))
    (catch Exception e
      (u/log ::error-transforming-row :error e :row row)
      (throw e))))

;; ------------ ;;
;; Read Queries  ;;
;; ------------ ;;

(defn- emit-pool-gauge! [metric-name value]
  (u/log :metric/metric
         :metric/name metric-name
         :metric/value value
         :metric/resolution :low
         :metric/dimensions {:backend "postgres"
                             :operation "pool"
                             :outcome "sampled"}))

(defn- sample-pool! [pool]
  (when-let [bean (try (.getHikariPoolMXBean pool) (catch Throwable _ nil))]
    (let [active (.getActiveConnections bean)
          idle (.getIdleConnections bean)
          pending (.getThreadsAwaitingConnection bean)
          total (.getTotalConnections bean)]
      (emit-pool-gauge! "PostgresPoolActive" active)
      (emit-pool-gauge! "PostgresPoolIdle" idle)
      (emit-pool-gauge! "PostgresPoolPending" pending)
      (when (and (pos? pending) (>= active total))
        (u/log :metric/metric
               :metric/name "PostgresPoolSaturated"
               :metric/value 1
               :metric/resolution :low
               :metric/dimensions {:backend "postgres"
                                   :operation "pool"
                                   :outcome "saturated"})))))

(defn- build-single-query-sql
  "Build WHERE clause and params for a single read query.
   Returns {:where-sql \"WHERE ...\" :params [...]}"
  ([query] (build-single-query-sql query false))
  ([{:keys [tenant-id tags types after as-of]} any-tag?]
   (let [tenant-clause [["tenant_id = ?" tenant-id]]
         tag-clauses (when tags
                       [[(if any-tag? "tags && ?::text[]" "tags @> ?::text[]")
                         (into-array String
                                     (map #(str (key-fn (first %)) ":" (second %)) tags))]])
         clauses  (->> (concat tenant-clause
                               tag-clauses
                               [(when types
                                  ;; Equality lets PostgreSQL seek the newest checkpoint
                                  ;; in (tenant_id, type, id) without sorting all matches.
                                  (if (= 1 (count types))
                                    ["type = ?" (str ":" (key-fn (first types)))]
                                    ["type = ANY(?)"
                                     (into-array String (mapv #(str ":" (key-fn %)) types))]))
                                (when after ["id > ?" after])
                                (when as-of  ["id <= ?" as-of])])
                       (remove nil?))
         where-sql (if (seq clauses)
                     (str "WHERE " (string/join " AND " (map first clauses)))
                     "")]
     {:where-sql where-sql
      :params    (mapv second clauses)})))

(defn- order-limit-clause
  "Build the ` ORDER BY id [DESC] [LIMIT ?]` tail + its trailing param for a
   single read query. :limit's value, when present, must be appended to the
   query params AFTER the where-clause params. Single-query reads only."
  [{:keys [reverse? limit]}]
  {:sql    (str " ORDER BY id" (when reverse? " DESC") (when limit " LIMIT ?"))
   :params (if limit [limit] [])})

(defn- make-reducible
  "Create a reducible that opens a transaction, sets tenant context, and streams
   rows via transform-row over a JDBC plan. The transaction stays open for the
   duration of reduction, ensuring the connection is alive."
  [conn tenant-id sql params]
  (reify
    clojure.lang.IReduceInit
    (reduce [_ f init]
      (sample-pool! conn)
      (try
        (jdbc/with-transaction [tx conn {:read-only true}]
          (jdbc/execute! tx [(str "SET LOCAL app.tenant_id = '" (str tenant-id) "'")])
          (let [plan (jdbc/plan tx (into [sql] params) {:fetch-size 500})]
            (reduce
             (fn [acc row]
               (f acc (transform-row row)))
             init
             plan)))
        (finally (sample-pool! conn))))
    clojure.lang.IReduce
    (reduce [_ f]
      (sample-pool! conn)
      (try
        (jdbc/with-transaction [tx conn {:read-only true}]
          (jdbc/execute! tx [(str "SET LOCAL app.tenant_id = '" (str tenant-id) "'")])
          (let [plan (jdbc/plan tx (into [sql] params) {:fetch-size 500})
                reduced-result
                (reduce
                 (fn [acc row]
                   (if (= acc ::none)
                     (transform-row row)
                     (f acc (transform-row row))))
                 ::none
                 plan)]
            (if (= reduced-result ::none)
              (f)
              reduced-result)))
        (finally (sample-pool! conn))))))

(defn- read-single
  [event-store tenant-id query]
  (let [{:keys [where-sql params]} (build-single-query-sql query)
        {ol-sql :sql ol-params :params} (order-limit-clause query)
        sql  (str "SELECT id, time, type, tags, data FROM grain.events "
                  where-sql ol-sql)
        conn (get-in event-store [:state ::connection-pool])]
    (make-reducible conn tenant-id sql (into params ol-params))))

(defn- read-batch
  [event-store tenant-id queries]
  (if-let [combined (single-tag-union queries)]
    (let [{:keys [where-sql params]} (build-single-query-sql combined true)]
      (make-reducible (get-in event-store [:state ::connection-pool]) tenant-id
                      (str "SELECT id, time, type, tags, data FROM grain.events "
                           where-sql " ORDER BY id") params))
    (let [sub-queries (map
                       (fn [query]
                         (let [{:keys [where-sql params]} (build-single-query-sql query)]
                           {:sql    (str "(SELECT id, time, type, tags, data FROM grain.events "
                                         where-sql ")")
                            :params params}))
                       queries)
          union-sql   (str "SELECT DISTINCT ON (id) id, time, type, tags, data FROM ("
                           (string/join " UNION ALL " (map :sql sub-queries))
                           ") AS combined ORDER BY id")
          all-params  (into [] (mapcat :params) sub-queries)
          conn (get-in event-store [:state ::connection-pool])]
      (make-reducible conn tenant-id union-sql all-params))))

(defn read
  [event-store args]
  (if (vector? args)
    (let [tenant-id (:tenant-id (first args))]
      (if (= 1 (count args))
        (read-single event-store tenant-id (first args))
        (read-batch event-store tenant-id args)))
    (read-single event-store (:tenant-id args) args)))

;; ------------ ;;
;; Append        ;;
;; ------------ ;;

(defn insert-events
  [conn tenant-id events]
  (jdbc/execute-batch!
   conn
   "INSERT INTO grain.events (tenant_id, id, time, type, tags, data) VALUES (?, ?, ?, ?, ?, ?)"
   (for [event events]
     [tenant-id
      (:event/id event)
      (:event/timestamp event)
      (str (:event/type event))
      (into-array
       String
       (reduce
        (fn [acc [k v]]
          (conj acc (str (key-fn k) ":" v)))
        []
        (:event/tags event)))
      (fressian-util/encode
       (dissoc
        event
        :event/id
        :event/timestamp
        :event/type
        :event/tags))])
   {:batch-size 100}))

(defn- committed-last-event-id
  [conn tenant-id]
  (some-> (jdbc/execute-one! conn
                             ["SELECT last_event_id FROM grain.tenants WHERE id = ?"
                              tenant-id])
          :tenants/last_event_id))

(defn- lock-and-read-head [conn tenant-id timeout-ms]
  ;; One JDBC call. Keep the head SELECT in a separate statement so READ
  ;; COMMITTED takes a fresh snapshot after waiting for the previous writer.
  (-> (jdbc/execute! conn
        ["SELECT set_config('app.tenant_id', ?, true) AS tenant,
                 set_config('lock_timeout', ?, true) AS timeout;
          SELECT pg_advisory_xact_lock(?);
          SELECT last_event_id FROM grain.tenants WHERE id = ?"
         (str tenant-id) (str timeout-ms "ms") (tenant-lock-key tenant-id) tenant-id]
        {:multi-rs true :builder-fn rs/as-unqualified-lower-maps})
      peek first :last_event_id))

(defn- append-once
  [event-store {{:keys [predicate-fn] :as cas} :cas
                :keys [tenant-id events tx-metadata]}]
  (let [pool (get-in event-store [:state ::connection-pool])]
    (sample-pool! pool)
    (try
      (jdbc/with-transaction
       [conn pool]
      (let [timeout-ms (:write-lock-timeout-ms (retry/policy (:config event-store)))
            last-id (lock-and-read-head conn tenant-id timeout-ms)
            persist! (fn []
                       (let [{:keys [events events-with-tx last-event-id]}
                             (prepare-append last-id events tx-metadata)]
                         (jdbc/execute! conn ["INSERT INTO grain.tenants (id, last_event_id) VALUES (?, ?)
                                               ON CONFLICT (id) DO UPDATE SET last_event_id = ?"
                                              tenant-id last-event-id last-event-id])
                         (insert-events conn tenant-id events-with-tx)
                         events))]
        ;; CAS check + insert. Tenant upsert (including last_event_id bump) runs
        ;; only on successful-insert branches.
        (if cas
          (let [cas-query (assoc cas :tenant-id tenant-id)
              {:keys [where-sql params]} (build-single-query-sql cas-query)
              {ol-sql :sql ol-params :params} (order-limit-clause cas-query)
              sql (str "SELECT id, time, type, tags, data FROM grain.events "
                       where-sql ol-sql)
              plan (jdbc/plan conn (into [sql] (into params ol-params)) {:fetch-size 500})
              cas-events (reify
                           clojure.lang.IReduceInit
                           (reduce [_ f init]
                             (reduce (fn [acc row] (f acc (transform-row row))) init plan))
                           clojure.lang.IReduce
                           (reduce [_ f]
                             (let [r (reduce (fn [acc row]
                                              (if (= acc ::none)
                                                (transform-row row)
                                                (f acc (transform-row row))))
                                            ::none plan)]
                               (if (= r ::none) (f) r))))]
            (if (predicate-fn cas-events)
              (persist!)
              (let [anomaly  {::anom/category ::anom/conflict
                              ::anom/message "CAS failed"
                              ::cas cas}]
                (u/log ::cas-failed :anomaly anomaly)
                anomaly)))
          (persist!))))
      (catch Throwable throwable
        (u/log :metric/metric
               :metric/name "PostgresTransactionFailed"
               :metric/value 1
               :metric/resolution :low
               :metric/dimensions {:backend "postgres"
                                   :operation "transaction"
                                   :outcome "failed"})
        (throw throwable))
      (finally (sample-pool! pool)))))

(defn append [event-store args]
  (retry/transaction (:config event-store) :postgres :append
                     #(retry/sql-contention? :postgres %)
                     #(append-once event-store args)))

(defn tenants
  [event-store]
  (let [conn (get-in event-store [:state ::connection-pool])
        rows (jdbc/execute! conn ["SELECT id, last_event_id FROM grain.tenants"])]
    (into {}
          (map (fn [{:tenants/keys [id last_event_id]}]
                 [id {:tenant/last-event-id last_event_id}]))
          rows)))

(defn- set-tenant! [conn tenant-id]
  (jdbc/execute! conn [(str "SET LOCAL app.tenant_id = '" (str tenant-id) "'")]))

(defn- load-policy-lifecycle-events [conn event-type]
  (set-tenant! conn compaction/system-tenant-id)
  (mapv transform-row
        (jdbc/execute!
         conn
         ["SELECT id, time, type, tags, data FROM grain.events
           WHERE tenant_id = ? AND type = ANY(?) AND tags @> ?::text[]
           ORDER BY id"
          compaction/system-tenant-id
          (into-array String (map str [compaction/policy-activated-type
                                       compaction/policy-deactivated-type]))
          (into-array String [(str (key-fn (first (compaction/policy-tag event-type)))
                                   ":" (second (compaction/policy-tag event-type)))])]
         {:builder-fn rs/as-unqualified-lower-maps})))

(defn- metadata->event [{:keys [id time]}]
  {:event/id id
   :event/timestamp (->offset-date-time time)})

(defn- unkeyed-eligible-metadata
  [conn tenant-id event-type cutoff-time limit]
  (set-tenant! conn tenant-id)
  (mapv metadata->event
        (jdbc/execute!
         conn
         ["SELECT id, time FROM grain.events
           WHERE tenant_id = ? AND type = ? AND time < ?
           ORDER BY id LIMIT ?"
          tenant-id (str event-type) cutoff-time limit]
         {:builder-fn rs/as-unqualified-lower-maps})))

(defn- keyed-candidate-page
  [conn tenant-id event-type cutoff-time limit tag-names after-id]
  (let [names (into-array String tag-names)
        key-count (count tag-names)
        ;; The same extraction validates candidates and possible newest events:
        ;; exactly one value for every governed name, ignoring unrelated tags.
        key-query (str "SELECT array_agg(tag ORDER BY tag) AS key_tags "
                       "FROM unnest(e.tags) tag WHERE split_part(tag, ':', 1) = ANY(?::text[]) "
                       "HAVING count(*) = " key-count
                       " AND count(DISTINCT split_part(tag, ':', 1)) = " key-count)
        ;; One GIN lookup for each name's candidate values, rather than one
        ;; lookup per key (which repeatedly scans the GIN pending list).
        key-filters (repeat key-count
                            (str "e.tags && ARRAY(SELECT DISTINCT tag FROM keys "
                                 "CROSS JOIN unnest(key_tags) tag "
                                 "WHERE split_part(tag, ':', 1) = ?)"))
        ;; Large GIN unions become expensive while deleted index entries await
        ;; vacuum. Above 64 candidate keys, scan the remaining ID suffix instead.
        ;; Nothing before the first candidate can be its newest event (or the
        ;; newest for any later candidate), so both paths produce the same keys.
        latest-scope (str "FROM grain.events e WHERE e.tenant_id = ? AND e.type = ? "
                          "AND e.id >= (SELECT id FROM candidates ORDER BY id LIMIT 1) ")
        sql (str "WITH candidates AS MATERIALIZED ("
                 "SELECT e.id, e.time, k.key_tags FROM grain.events e "
                 "CROSS JOIN LATERAL (" key-query ") k "
                 "WHERE e.tenant_id = ? AND e.type = ? AND e.time < ? "
                 (when after-id "AND e.id > ? ")
                 "ORDER BY e.id LIMIT ?), "
                 "keys AS MATERIALIZED (SELECT DISTINCT key_tags FROM candidates), "
                 "latest_input AS MATERIALIZED ("
                 "SELECT e.id, e.tags " latest-scope
                 "AND (SELECT count(*) FROM keys) <= 64 AND "
                 (string/join " AND " key-filters)
                 " UNION ALL SELECT e.id, e.tags " latest-scope
                 "AND (SELECT count(*) FROM keys) > 64), "
                 "latest AS MATERIALIZED ("
                 "SELECT DISTINCT ON (k.key_tags) k.key_tags, e.id FROM latest_input e "
                 "CROSS JOIN LATERAL (" key-query ") k "
                 "JOIN keys ON keys.key_tags = k.key_tags "
                 " ORDER BY k.key_tags, e.id DESC) "
                 "SELECT c.id, c.time, c.id < l.id AS eligible FROM candidates c "
                 "JOIN latest l ON l.key_tags = c.key_tags ORDER BY c.id")
        params (into [sql names tenant-id (str event-type) cutoff-time]
                     (concat (when after-id [after-id])
                             [limit tenant-id (str event-type)] tag-names
                             [tenant-id (str event-type) names]))]
    (jdbc/execute! conn params {:builder-fn rs/as-unqualified-lower-maps})))

(defn- keyed-eligible-metadata
  [conn tenant-id event-type cutoff-time limit tag-names]
  (set-tenant! conn tenant-id)
  (let [tag-names (mapv key-fn (sort-by key-fn tag-names))]
    ;; A page can contain protected newest events. Keep advancing until the
    ;; original limit of eligible IDs is filled, or history is exhausted.
    (loop [after-id nil selected []]
      (let [page (keyed-candidate-page conn tenant-id event-type cutoff-time
                                      limit tag-names after-id)
            selected (into selected (comp (filter :eligible) (map metadata->event)) page)]
        (if (or (>= (count selected) limit) (< (count page) limit))
          (vec (take limit selected))
          (recur (:id (peek page)) selected))))))

(defn- eligible-event-metadata
  [conn tenant-id event-type policy cutoff-time limit]
  (if-let [tag-names (seq (get-in policy [:keep-latest-per :tags]))]
    (keyed-eligible-metadata conn tenant-id event-type cutoff-time limit tag-names)
    (unkeyed-eligible-metadata conn tenant-id event-type cutoff-time limit)))

(defn- removable-transaction-ids [conn tenant-id eligible]
  (if (empty? eligible)
    #{}
    (let [deleted-ids (set (map :event/id eligible))
          ;; Resolve ownership in one server round trip, then fetch each marker
          ;; once. LEFT JOIN preserves missing ownership so it fails closed.
          rows (jdbc/execute!
                conn
                [(str "WITH owners AS MATERIALIZED ("
                      "SELECT selected.id AS event_id, ("
                      "SELECT id FROM grain.events WHERE tenant_id = ? AND type = ? "
                      "AND id > selected.id ORDER BY id LIMIT 1) AS tx_id "
                      "FROM unnest(?::uuid[]) selected(id)), "
                      "members AS (SELECT tx_id, array_agg(event_id) AS selected_ids "
                      "FROM owners GROUP BY tx_id) "
                      "SELECT tx.id, tx.time, tx.type, tx.tags, tx.data, members.selected_ids "
                      "FROM members LEFT JOIN grain.events tx "
                      "ON tx.tenant_id = ? AND tx.id = members.tx_id")
                 tenant-id (str :grain/tx) (into-array java.util.UUID deleted-ids) tenant-id]
                {:builder-fn rs/as-unqualified-lower-maps})
          markers (mapv
                   (fn [row]
                     (let [selected (vec (.getArray ^java.sql.Array (:selected_ids row)))
                           marker (when (:id row) (transform-row row))
                           members (:event-ids marker)]
                       (when-not (and (= :grain/tx (:event/type marker)) (set? members)
                                      (every? members selected))
                         (throw (ex-info "Retention event has no matching transaction marker"
                                         {:event/id (first (remove #(contains? members %) selected))})))
                       marker)) rows)
          other-ids (into #{} (comp (mapcat :event-ids) (remove deleted-ids)) markers)
          ;; Chunk very wide transactions, independently of the number of
          ;; affected markers. Existence checks never decode member payloads.
          existing (into #{}
                         (mapcat (fn [ids]
                                   (map :id
                                        (jdbc/execute!
                                         conn
                                         ["SELECT id FROM grain.events WHERE tenant_id = ? AND id = ANY(?::uuid[])"
                                          tenant-id (into-array java.util.UUID ids)]
                                         {:builder-fn rs/as-unqualified-lower-maps}))))
                         (partition-all 5000 other-ids))]
      (into #{} (comp (remove #(some existing (:event-ids %))) (map :event/id)) markers))))

(defn- postgres-compaction-context [conn {:keys [activation tenant-id limit evaluated-at]}]
  (let [{:keys [event/type policy]} activation
        lifecycle (when (and (pos-int? limit)
                             (not (contains? compaction/protected-event-types type)))
                    (load-policy-lifecycle-events conn type))]
    (when (and (pos-int? limit)
               (not (contains? compaction/protected-event-types type))
               (compaction/activation-matches? lifecycle activation))
      (let [cutoff (compaction/cutoff (or evaluated-at (time/now))
                                      (:retain-at-least policy))
            eligible (eligible-event-metadata conn tenant-id type policy cutoff limit)]
        {:cutoff cutoff
         :eligible eligible
         :transaction-ids (removable-transaction-ids conn tenant-id eligible)}))))

(defn estimate-compaction [event-store request]
  ;; Selection and marker/member lookups must see one snapshot even if another
  ;; worker compacts the selected events while this advisory estimate runs.
  (jdbc/with-transaction [conn (get-in event-store [:state ::connection-pool])
                         {:isolation :repeatable-read :read-only true}]
    (if-let [{:keys [cutoff eligible transaction-ids]} (postgres-compaction-context conn request)]
      {:eligible-count (count eligible)
       :eligible-event-ids (mapv :event/id eligible)
       :eligible-transaction-count (count transaction-ids)
       :eligible-transaction-ids (vec (sort transaction-ids))
       :cutoff cutoff}
      {:eligible-count 0 :authorized? false})))

(defn- compact-events-once! [event-store {:keys [activation tenant-id] :as request}]
  (jdbc/with-transaction [conn (get-in event-store [:state ::connection-pool])]
    (jdbc/execute! conn [(str "SET LOCAL lock_timeout = '"
                              (:write-lock-timeout-ms (retry/policy (:config event-store)))
                              "ms'")])
    (doseq [lock-key (sort [(tenant-lock-key compaction/system-tenant-id)
                            (tenant-lock-key tenant-id)])]
      (jdbc/execute! conn ["SELECT pg_advisory_xact_lock(?)" lock-key]))
    (if-let [{:keys [cutoff eligible transaction-ids]} (postgres-compaction-context conn request)]
      (when (seq eligible)
        (let [deleted-ids (set (map :event/id eligible))
              all-deleted-ids (into deleted-ids transaction-ids)
              _ (set-tenant! conn tenant-id)
              last-id (committed-last-event-id conn tenant-id)
              receipt {:event/type compaction/compaction-receipt-type
                       :event/tags #{(compaction/policy-tag (:event/type activation))}
                       :retention/activation-id (:activation/id activation)
                       :retention/event-type (:event/type activation)
                       :retention/policy (:policy activation)
                       :retention/tenant-id tenant-id
                       :retention/cutoff cutoff
                       :retention/deleted-event-ids deleted-ids
                       :retention/deleted-transaction-ids transaction-ids}
              {:keys [events events-with-tx last-event-id]}
              (prepare-append last-id [receipt]
                              {:grain/operation :retention-compaction})]
          (jdbc/execute! conn
                         (into [(str "DELETE FROM grain.events WHERE tenant_id = ? AND id IN ("
                                     (placeholders (count all-deleted-ids)) ")")
                                tenant-id]
                               all-deleted-ids))
          (jdbc/execute! conn ["INSERT INTO grain.tenants (id, last_event_id) VALUES (?, ?)
                                ON CONFLICT (id) DO UPDATE SET last_event_id = ?"
                               tenant-id last-event-id last-event-id])
          (insert-events conn tenant-id events-with-tx)
          (first events)))
      (throw (ex-info "Retention compaction is not authorized by the active policy"
                      {:request request})))))

(defn compact-events! [event-store request]
  (retry/transaction (:config event-store) :postgres :compact
                     #(retry/sql-contention? :postgres %)
                     #(compact-events-once! event-store request)))

;; ----------------- ;;
;; Record Definition ;;
;; ----------------- ;;

(defrecord PostgresEventStore [config]
  EventStore

  (start [this]
    (let [system (start config)
          ^com.zaxxer.hikari.HikariDataSource pool (::connection-pool system)]
      (cond-> (assoc this :state system)
        (instance? com.zaxxer.hikari.HikariDataSource pool)
        (assoc ::acc/controller
               (let [size (.getMaximumPoolSize pool)
                     bean (.getHikariPoolMXBean pool)]
                 (acc/controller size
                   #(acc/pressure (- size (.getActiveConnections bean))
                                  (.getThreadsAwaitingConnection bean))))))))

  (stop [this]
    (stop (:state this))
    (dissoc this :state ::acc/controller))

  (tenants [this]
    (tenants this))

  (append [this args]
    (append this args))

  (read [this args]
    (read this args))

  compaction/EventCompaction
  (estimate [this request] (estimate-compaction this request))
  (compact! [this request] (compact-events! this request)))

(extend-type PostgresEventStore
  p/EventStoreHead
  (head [this tenant-id]
    (committed-last-event-id (get-in this [:state ::connection-pool]) tenant-id)))

(defmethod start-event-store :postgres
  [config]
  (p/start
   (->PostgresEventStore (dissoc (:conn config) :type))))
