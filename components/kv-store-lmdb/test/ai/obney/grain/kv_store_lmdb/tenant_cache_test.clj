(ns ai.obney.grain.kv-store-lmdb.tenant-cache-test
  (:require [ai.obney.grain.kv-store-lmdb.core :as native]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.kv-store.interface :as kv]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]))

(defn- with-config [f]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory "tenant-cache-" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (try (f {:storage-dir (str dir) :db-name "models"})
         (finally (run! io/delete-file (reverse (file-seq dir)))))))

(deftest preserve-legacy-files-and-reject-conflicting-layouts
  (with-config
    (fn [config]
      (let [key (byte-array [1]) tenant (random-uuid)
            old (kv/start (lmdb/->KV-Store-LMDB config))]
        (try (kv/put! old {:k key :v (byte-array [7])}) (finally (kv/stop old)))
        (is (thrown-with-msg? Exception #"layout" (lmdb/open-read-model-cache (assoc config :layout :per-tenant))))
        (with-open [cache (lmdb/open-read-model-cache config)]
          (let [other (random-uuid)]
            (kv/with-tenant-stores cache [tenant other]
              (fn [stores]
                (is (identical? (stores tenant) (stores other)))
                (is (= [7] (vec (kv/get! (stores tenant) {:k key})))))))))))
  (with-config
    (fn [config]
      (is (thrown? Exception (lmdb/open-read-model-cache (assoc config :layout :shards))))
      (with-open [cache (lmdb/open-read-model-cache config)]
        (is (thrown-with-msg? Exception #"already open" (lmdb/open-read-model-cache config)))
        (is (thrown-with-msg? Exception #"UUID" (kv/with-tenant-stores cache ["../escape"] identity))))
      (is (thrown-with-msg? Exception #"layout" (kv/start (lmdb/->KV-Store-LMDB config))))
      (is (thrown-with-msg? Exception #"layout" (lmdb/open-read-model-cache (assoc config :layout :shared)))))))

(deftest concurrent-first-open-reuses-one-store-and-writers-are-independent
  (with-config
    (fn [config]
      (with-open [cache (lmdb/open-read-model-cache config)]
        (let [a (random-uuid) b (random-uuid)
              gate (promise) opened (mapv (fn [_] (future @gate (kv/with-tenant-stores cache [a] #(get % a)))) (range 16))]
          (deliver gate true)
          (is (every? #(identical? @(first opened) @%) opened))
          (kv/with-tenant-stores cache [a b]
            (fn [stores]
              (is (not (identical? (stores a) (stores b))))
              (kv/transact (stores a) :write
                (fn [_]
                  (is (= :committed (deref (future (kv/transact (stores b) :write (fn [_] :committed)))
                                           5000 :timeout))))))))))))

(deftest close-drains-active-uses-and-rejects-stale-handles
  (with-config
    (fn [config]
      (with-open [cache (lmdb/open-read-model-cache config)]
        (let [entered (promise) release (promise) started (promise)
              read (future (kv/with-tenant-stores cache [(random-uuid)]
                             (fn [_] (deliver entered true) @release)))]
          (try
            (is (= true (deref entered 5000 :timeout)))
            (let [shutdown (future (deliver started true) (.close cache))]
              @started
              (is (= :waiting (deref shutdown 50 :waiting)))
              (deliver release :done)
              (is (= :done @read))
              (is (nil? (deref shutdown 5000 :timeout))))
            (is (thrown-with-msg? Exception #"closed" (kv/with-tenant-stores cache [(random-uuid)] identity)))
            (finally (deliver release :done))))))))

(deftest joint-snapshot-releases-every-pin-on-interrupt-or-callback-error
  (with-config
    (fn [config]
      (with-open [cache (lmdb/open-read-model-cache config)]
        (kv/with-tenant-stores cache [(random-uuid) (random-uuid)]
          (fn [by-tenant]
            (let [stores (vec (vals by-tenant)) key (byte-array [7])
                  touched (atom 0) captured (atom nil)
                  read! #(kv/with-read-transactions cache stores %)]
              (with-redefs-fn {#'native/read-snapshot-current?
                               (fn [_ _] (.interrupt (Thread/currentThread)) false)}
                #(try
                   (is (thrown? InterruptedException (read! (fn [_] (swap! touched inc)))))
                   (finally (Thread/interrupted))))
              (is (zero? @touched))
              (is (thrown-with-msg? Exception #"caller failed"
                    (read! (fn [txs]
                             (reset! captured (:get (txs (first stores))))
                             (throw (ex-info "caller failed" {}))))))
              (is (thrown-with-msg? Exception #"escaped" (@captured key)))
              (is (= :ok (read! (constantly :ok)))))))))))

(deftest partial-snapshot-acquisition-releases-earlier-readers
  (with-config
    (fn [config]
      (with-open [cache (lmdb/open-read-model-cache config)]
        (kv/with-tenant-stores cache [(random-uuid) (random-uuid) (random-uuid)]
          (fn [by-tenant]
            (let [stores (vec (vals by-tenant))
                  open @#'native/open-read-transaction n (atom 0)]
              (with-redefs-fn {#'native/open-read-transaction
                               (fn [env]
                                 (if (= 3 (swap! n inc)) (throw (ex-info "open failed" {})) (open env)))}
                #(is (thrown-with-msg? Exception #"open failed"
                       (kv/with-read-transactions cache stores (fn [_] (is false "unverified callback"))))))
              ;; LMDB reader transactions are thread-local. An unreleased pin
              ;; would also prevent this next acquisition on the same thread.
              (is (= 3 (kv/with-read-transactions cache stores count))))))))))

(deftest legacy-and-managed-open-cannot-duplicate-a-native-handle
  (with-config
    (fn [config]
      (let [legacy (kv/start (lmdb/->KV-Store-LMDB config))]
        (try (is (thrown-with-msg? Exception #"already open" (lmdb/open-read-model-cache config)))
             (finally (kv/stop legacy))))
      (with-open [_cache (lmdb/open-read-model-cache config)]
        (is (thrown-with-msg? Exception #"already open" (kv/start (lmdb/->KV-Store-LMDB config))))))))

(deftest blocked-first-open-is-local-and-failed-open-can-be-retried
  (with-config
    (fn [config]
      (with-open [cache (lmdb/open-read-model-cache config)]
        (let [a (random-uuid) b (random-uuid) entered (promise) release (promise)
              start native/start
              use! (fn [t] (kv/with-tenant-stores cache [t] (constantly :open)))]
          (with-redefs [native/start (fn [store]
                                       (if (= (str a) (.getName (io/file (get-in store [:config :storage-dir]))))
                                         (do (deliver entered true) @release (throw (ex-info "open failed" {})))
                                         (start store)))]
            (let [attempt (future (try (use! a) (catch Exception _ :failed)))]
              (try (is (= true (deref entered 5000 :timeout)))
                   (is (= :open (deref (future (use! b)) 5000 :timeout)))
                   (finally (deliver release true)))
              (is (= :failed @attempt))))
          (is (= :open (use! a))))))))
