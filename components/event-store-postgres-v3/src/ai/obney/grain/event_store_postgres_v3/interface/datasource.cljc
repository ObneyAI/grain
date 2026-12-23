(ns ai.obney.grain.event-store-postgres-v3.interface.datasource
  "Pluggable datasource creation for the Postgres event store.

   Dispatches on (get-in config [:auth :type]), defaulting to :password
   when no :auth key is present (backward compat with flat config).

   Built-in strategies:
     :password — password auth, supports both flat config and {:auth ...} style

   Extension point: define a defmethod for :aws-iam, :gcp-iam, etc.
   in your own namespace. Require that namespace at app startup.

   Example (in your project, NOT in this component):

     (ns my.app.auth.aws-iam
       (:require [ai.obney.grain.event-store-postgres-v3.interface.datasource :as ds]
                 [hikari-cp.core :as hikari]))

     (defmethod ds/make-datasource :aws-iam
       [{:keys [auth] :as config}]
       (hikari/make-datasource
         (-> (dissoc config :auth)
             (assoc :adapter \"postgresql\"
                    :username (:username auth)
                    :password (generate-iam-token config auth)))))

   On the JVM a datasource is a HikariCP pool over pgjdbc. On Jolt it is a
   jolt-lang/db pooled datasource over the native libpq driver, taking the
   same pool options (maximum-pool-size, connection-timeout, idle-timeout,
   max-lifetime), whose connections report SQLStates in their error text (see
   the libpq namespace). Connection options such as pgjdbc's ssl-mode become
   libpq parameters, and one libpq cannot honour is refused (see
   event-store-v3's interface.libpq-uri)."
  (:require #?@(:jolt [;; db.jdbc first: it routes a URI string to libpq,
                       ;; credentials included, rather than through
                       ;; clojure.jdbc's URI parsing, which drops them.
                       [db.jdbc]
                       [db.datasource :as ds]
                       [db.pool :as pool]
                       [ai.obney.grain.event-store-postgres-v3.libpq :as libpq]
                       [ai.obney.grain.event-store-v3.interface.libpq-uri :as libpq-uri]]
                :clj [[hikari-cp.core :as hikari]])
            [ai.obney.grain.event-store-v3.interface.write-retry :as retry]))

(defmulti make-datasource
  "Create a HikariCP datasource from a config map.
   Dispatches on (get-in config [:auth :type] :password)."
  (fn [config] (get-in config [:auth :type] :password)))

(defmethod make-datasource :password
  [{:keys [auth] :as config}]
  (let [username (or (:username auth) (:username config))
        password (or (:password auth) (:password config))]
    #?(:jolt
       (let [options (retry/datasource-options config)
             pool-ref (atom nil)
             datasource (ds/pooled-datasource
                         (libpq-uri/uri (assoc (dissoc config :auth) :username username :password password))
                         (cond-> {:init libpq/verbose-errors!
                                  ;; Kept so pool-state can count waiting borrowers.
                                  :pool-fn (fn [connector opts]
                                             (reset! pool-ref (pool/fixed-pool connector opts)))}
                           (:maximum-pool-size options) (assoc :max-size (:maximum-pool-size options))
                           (:connection-timeout options) (assoc :acquire-timeout-ms (:connection-timeout options))
                           (contains? options :idle-timeout) (assoc :max-idle-ms (:idle-timeout options))
                           (contains? options :max-lifetime) (assoc :max-lifetime-ms (:max-lifetime options))))]
         (jolt.host/ref-put! datasource ::pool @pool-ref)
         datasource)
       :clj
       (hikari/make-datasource
        (-> (dissoc (retry/datasource-options config) :auth)
            (assoc :adapter "postgresql"
                   :username username
                   :password password))))))

(defn close-datasource
  "Release a datasource made by make-datasource."
  [datasource]
  #?(:jolt (ds/close-datasource datasource)
     :clj (hikari/close-datasource datasource)))

(defn pool-state
  "{:active :idle :pending :total} connections of a datasource made by
  make-datasource, or nil when it reports none."
  [datasource]
  #?(:jolt (when-let [p (and (ds/datasource? datasource)
                             (jolt.host/ref-get datasource ::pool))]
             (let [{:keys [idle in-use open]} (pool/stats p)]
               {:active in-use
                :idle idle
                :pending (.getQueueLength ^java.util.concurrent.Semaphore (:sem p))
                :total open}))
     :clj (when-let [bean (try (.getHikariPoolMXBean ^com.zaxxer.hikari.HikariDataSource datasource)
                               (catch Throwable _ nil))]
            {:active (.getActiveConnections bean)
             :idle (.getIdleConnections bean)
             :pending (.getThreadsAwaitingConnection bean)
             :total (.getTotalConnections bean)})))
