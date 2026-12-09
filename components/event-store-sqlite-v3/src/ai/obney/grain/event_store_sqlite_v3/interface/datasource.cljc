(ns ai.obney.grain.event-store-sqlite-v3.interface.datasource
  "Pluggable datasource creation for the SQLite event store.

   Dispatches on (:type config), defaulting to :file when no type key
   is present.

   Built-in strategies:
     :file   — file-backed SQLite at :database-file (or \":memory:\")

   Extension point: register additional defmethods (e.g. for custom
   SQLiteConfig setups) in your own namespace.

   On the JVM a datasource is a HikariCP pool over sqlite-jdbc. On Jolt it is a
   db.datasource over the native libsqlite3 driver: a connection factory
   rather than a pool, which runs the same per-connection PRAGMA on every
   connection it opens."
  (:require #?@(:jolt [[db.datasource :as ds]
                       [jdbc.core :as jc]]
                :clj [[hikari-cp.core :as hikari]
                      [ai.obney.grain.event-store-v3.interface.write-retry :as retry]])))

(def ^:private connection-init-sql
  ;; journal_mode=WAL persists at the database level (set once in
  ;; init-idempotently); foreign_keys is per-connection and must be
  ;; re-asserted on every connection.
  "PRAGMA foreign_keys = ON")

(defmulti make-datasource
  "Create a HikariCP datasource from a SQLite config map.
   Dispatches on (:type config), defaulting to :file."
  (fn [config] (get config :type :file)))

(defmethod make-datasource :file
  [{:keys [database-file] :as config}]
  (when-not database-file
    (throw (IllegalArgumentException.
            "SQLite datasource requires :database-file (path or \":memory:\")")))
  #?(:jolt
     (let [datasource (ds/open-datasource (str "sqlite:" database-file))
           open-connection (jolt.host/ref-get datasource :acquire)]
       (jolt.host/ref-put! datasource :acquire
                           (fn []
                             (let [conn (open-connection)]
                               ;; sqlite-jdbc gives every JVM connection a
                               ;; 3000 ms busy timeout; match it.
                               (jc/execute! conn "PRAGMA busy_timeout = 3000")
                               (jc/execute! conn connection-init-sql)
                               conn)))
       datasource)
     :clj
     (hikari/make-datasource
      (-> (retry/datasource-options config)
          (dissoc :database-file :type
                  :busy-timeout-ms :busy-max-retries
                  :busy-retry-backoff-ms :busy-retry-max-backoff-ms
                  :write-queue-capacity :write-shutdown-timeout-ms)
          (assoc :jdbc-url (str "jdbc:sqlite:" database-file)
                 :driver-class-name "org.sqlite.JDBC"
                 :maximum-pool-size (or (:maximum-pool-size config) 4)
                 :connection-init-sql connection-init-sql)))))

(defn close-datasource
  "Release a datasource made by make-datasource."
  [datasource]
  #?(:jolt (ds/close-datasource datasource)
     :clj (hikari/close-datasource datasource)))
