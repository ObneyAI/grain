(ns ai.obney.grain.kv-store-lmdb.interface
  (:require [ai.obney.grain.kv-store-lmdb.core :as core]
            [ai.obney.grain.kv-store-lmdb.tenant-cache :as tenant-cache]))

(def ->KV-Store-LMDB core/->KV-Store-LMDB)

(defn open-read-model-cache
  "Open a Closeable read-model cache. A new directory defaults to :per-tenant;
   existing shared LMDB directories retain their layout. :map-size and
   :max-readers apply per environment. Close the cache after stopping its users."
  [config]
  (tenant-cache/open-cache config))
