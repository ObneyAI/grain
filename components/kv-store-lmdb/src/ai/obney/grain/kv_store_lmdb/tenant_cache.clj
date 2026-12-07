(ns ai.obney.grain.kv-store-lmdb.tenant-cache
  (:require [ai.obney.grain.kv-store.interface.protocol :as p]
            [ai.obney.grain.kv-store-lmdb.core :as lmdb]
            [clojure.java.io :as io])
  (:import [java.io Closeable]
           [java.util.concurrent.locks ReentrantReadWriteLock]))

(defn- tenant-store [stores config tenant]
  (if-let [entry (get @stores tenant)]
    @entry
    (let [candidate (delay
                      (let [dir (io/file (:storage-dir config) lmdb/tenant-directory (str tenant))]
                        (lmdb/start (lmdb/->KV-Store-LMDB (assoc config :storage-dir (str dir))))))
          entry (get (swap! stores #(if (contains? % tenant) % (assoc % tenant candidate))) tenant)]
      (try @entry
           (catch Throwable t
             (swap! stores #(if (identical? entry (get % tenant)) (dissoc % tenant) %))
             (throw t))))))

(defn- close-stores! [stores]
  (let [failure (reduce (fn [failure store]
                          (try (lmdb/stop @store) failure
                               (catch Throwable t
                                 (if failure (do (.addSuppressed ^Throwable failure t) failure) t))))
                        nil stores)]
    (when failure (throw failure))))

(defrecord TenantCache [config release! stores ^ReentrantReadWriteLock lifecycle]
  p/TenantStoreProvider
  (with-tenant-stores [_ tenants f]
    (let [lock (.readLock lifecycle)]
      (.lockInterruptibly lock)
      (try
        (when (nil? @stores) (throw (ex-info "Read-model cache is closed" {})))
        (when-not (every? uuid? tenants)
          (throw (ex-info "Read-model cache requires tenant UUIDs" {})))
        (let [shared (some-> (:shared @stores) deref)]
          (f (into {} (map (fn [id] [id (or shared (tenant-store stores config id))])) (distinct tenants))))
        (finally (.unlock lock)))))
  (with-read-transactions [_ stores f] (lmdb/joint-read stores f))
  Closeable
  (close [_]
    (when (pos? (.getReadHoldCount lifecycle))
      (throw (ex-info "Cannot close a read-model cache from an active read" {})))
    (let [lock (.writeLock lifecycle)]
      (.lock lock)
      (try
        (when-let [opened @stores]
          (reset! stores nil)
          (try (close-stores! (vals opened))
               (finally (release!))))
        (finally (.unlock lock))))))

(defn open-cache [{:keys [storage-dir layout db-name] :as config}]
  (when-not (and storage-dir (string? db-name) (or (nil? layout) (#{:shared :per-tenant} layout)))
    (throw (ex-info "Expected storage-dir, db-name and optional :shared or :per-tenant layout" {})))
  (lmdb/open-directory storage-dir
    (fn [root release!]
      (let [tenants (io/file root lmdb/tenant-directory)
            shared? (.exists (io/file root "data.mdb"))
            per-tenant? (.exists tenants)
            existing (cond shared? :shared per-tenant? :per-tenant)
            selected (or layout existing :per-tenant)
            config (assoc config :storage-dir (str root))]
        (when (or (and shared? per-tenant?)
                  (and existing layout (not= existing layout)))
          (throw (ex-info "Existing read-model cache layout conflicts with requested layout"
                          {:existing existing :requested layout :root (str root)})))
        (let [opened (if (= selected :shared)
                       (let [shared (lmdb/open-environment (lmdb/->KV-Store-LMDB config))]
                         {:shared (delay shared)})
                       (do (when-not (or (.isDirectory tenants) (.mkdir tenants))
                             (throw (ex-info "Cannot create tenant cache directory" {:path (str tenants)})))
                           {}))]
          (->TenantCache config release! (atom opened) (ReentrantReadWriteLock. true)))))))
