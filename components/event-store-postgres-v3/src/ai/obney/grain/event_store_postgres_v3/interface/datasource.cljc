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
   db.datasource over the native libpq driver: a connection factory rather
   than a pool, whose connections report SQLStates in their error text (see
   the libpq namespace)."
  (:require #?@(:jolt [;; db.jdbc first: it routes a URI string to libpq,
                       ;; credentials included, rather than through
                       ;; clojure.jdbc's URI parsing, which drops them.
                       [db.jdbc]
                       [db.datasource :as ds]
                       [ai.obney.grain.event-store-postgres-v3.libpq :as libpq]]
                :clj [[hikari-cp.core :as hikari]
                      [ai.obney.grain.event-store-v3.interface.write-retry :as retry]])))

(defmulti make-datasource
  "Create a HikariCP datasource from a config map.
   Dispatches on (get-in config [:auth :type] :password)."
  (fn [config] (get-in config [:auth :type] :password)))

(defmethod make-datasource :password
  [{:keys [auth] :as config}]
  (let [username (or (:username auth) (:username config))
        password (or (:password auth) (:password config))]
    #?(:jolt
       (let [datasource (ds/open-datasource
                         (libpq/uri (assoc config :username username :password password)))
             open-connection (jolt.host/ref-get datasource :acquire)]
         (jolt.host/ref-put! datasource :acquire
                             (fn [] (libpq/verbose-errors! (open-connection))))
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
