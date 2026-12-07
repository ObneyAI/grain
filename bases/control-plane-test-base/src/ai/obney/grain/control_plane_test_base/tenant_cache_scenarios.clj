(ns ai.obney.grain.control-plane-test-base.tenant-cache-scenarios
  "Managed-cache scenarios executed in the live Linux cluster."
  (:require [ai.obney.grain.anomalies.interface :refer [anomaly?]]
            [ai.obney.grain.control-plane-test-base.core :as node]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.kv-store-lmdb.interface.testing :as lmdb-testing]
            [ai.obney.grain.read-model-processor-v2.interface :as rm]
            [clojure.java.io :as io])
  (:import [java.nio.file Files NoSuchFileException]
           [java.util.concurrent TimeUnit]))

(es/defevent :live-cache/posted
  "Post an amount to an account."
  {:schema [:map [:account :string] [:amount :int] [:batch :int]]})

(def ^:dynamic *minimum-batch* 0)

(rm/defreadmodel :live-cache balances
  {:events #{:live-cache/posted} :key :account}
  "Balance by account within a tenant."
  [balance event]
  (when (< (:batch event) *minimum-batch*)
    (throw (ex-info "Replayed an event already in the retained checkpoint" {:event event})))
  (update balance :total (fnil + 0) (:amount event)))

(defn- context [app tenant]
  (assoc (select-keys app [:cache :event-store]) :tenant-id tenant))

(defn- post!
  ([ctx amount batch] (post! ctx "same-account" amount batch))
  ([{:keys [event-store tenant-id]} account amount batch]
   (let [result (es/append event-store
                  {:tenant-id tenant-id
                   :events [(es/->event {:type :live-cache/posted
                                         :body {:account account :amount amount :batch batch}})]})]
     (when (anomaly? result)
       (throw (ex-info "Posting failed" {:result result}))))))

(defn- balance
  ([ctx] (balance ctx "same-account"))
  ([ctx account] (:total (rm/value ctx :live-cache/balances account))))

(defn- session [contexts f]
  (rm/read-session (mapv #(vector % [:live-cache/balances]) contexts) f))

(defn- await! [worker]
  (let [v (deref worker 15000 ::timeout)]
    (if (= ::timeout v) (throw (ex-info "Timed out waiting for cache worker" {})) v)))

(defn- independent-write? [a b]
  (let [held (promise)
        release (promise)
        tenant (:tenant-id a)
        holder (future
                 (kv/with-tenant-stores (:cache a) [tenant]
                   (fn [stores]
                     (kv/transact (stores tenant) :write
                       (fn [_] (deliver held true) (await! release))))))]
    (try
      (await! held)
      (let [writer (future (post! b 2 2) (balance b))]
        (try
          (= 12 (deref writer 8000 ::blocked))
          (finally (deliver release true) (await! writer))))
      (finally (deliver release true) (await! holder)))))

(defn concurrency [app]
  (let [[a b] (repeatedly 2 #(context app (random-uuid)))
        requests [b a b]
        calls (atom 0)]
    (post! a 1 1)
    (post! b 10 1)
    (let [initial (mapv balance [a b])
          independent? (independent-write? a b)
          snapshot (fn [ctx] [(balance ctx) (rm/progress ctx :live-cache/balances)])
          [before after] (session requests
                           (fn [pinned]
                             (swap! calls inc)
                             (let [before (mapv snapshot pinned)]
                               (await! (future
                                         (post! a 3 3) (balance a)
                                         (post! b 4 3) (balance b)))
                               [before (mapv snapshot pinned)])))
          heads (mapv #(es/head (:event-store %) (:tenant-id %)) requests)
          fresh (session requests #(mapv snapshot %))]
      {:checks {"Two tenants can project the same account independently" (= [1 10] initial)
                "Tenant B commits its projection while tenant A holds the LMDB writer" independent?
                "Cross-tenant callback runs once in requested order including duplicates"
                (and (= 1 @calls) (= [12 1 12] (mapv first before)))
                "Values and progress stay pinned across commits in both environments" (= before after)
                "A fresh session sees both commits in requested order" (= [16 4 16] (mapv first fresh))
                "Both projections check through their own durable event-store head"
                (every? true? (map (fn [head [_ progress]]
                                     (and head (:checked-through progress)
                                          (not (neg? (compare (:checked-through progress) head)))))
                                   heads fresh))}})))

(defn- cache-fds [root]
  (let [root-path (.toPath (.getCanonicalFile root))]
    (frequencies
      (keep (fn [fd]
              (try
                (let [target (Files/readSymbolicLink (.toPath fd))]
                  (when (.startsWith target root-path) (str target)))
                ;; Other threads can close a socket between listing and readlink.
                (catch NoSuchFileException _ nil)))
            (.listFiles (io/file "/proc/self/fd"))))))

(defn- descriptor-checks [app layout]
  (let [root (io/file "/tmp" (str "grain-live-fds-" (random-uuid)))
        config (cond-> {:storage-dir (str root) :db-name "live"}
                 (= layout :shared) (assoc :layout :shared))
        tenants (vec (repeatedly 8 random-uuid))
        expected (vec (range 1 (inc (count tenants))))
        environments (if (= layout :shared) 1 (count tenants))]
    (try
      (let [checks
            (with-open [cache (lmdb/open-read-model-cache config)]
              (let [contexts (mapv #(context (assoc app :cache cache) %) tenants)
                    initial (cache-fds root)
                    _ (doseq [[ctx n] (map vector contexts expected)] (post! ctx n 1))
                    cold (session contexts #(mapv balance %))
                    warm-fds (cache-fds root)
                    data-files (filter #(= "data.mdb" (.getName (io/file %))) (keys warm-fds))
                    warm (vec (repeatedly 3 #(session contexts (fn [xs] (mapv balance xs)))))]
                {(str layout " opens the expected number of LMDB data files")
                 (and (= environments (count data-files)) (or (= layout :shared) (empty? initial)))
                 (str layout " isolates all eight tenant balances on cold and warm reads")
                 (and (= expected cold) (every? #(= expected %) warm))
                 (str layout " keeps descriptor counts stable across warm cross-tenant reads")
                 (= warm-fds (cache-fds root))}))]
        (assoc checks (str layout " releases every cache descriptor on close") (empty? (cache-fds root))))
      (finally (doseq [file (reverse (file-seq root))] (io/delete-file file))))))

(defn descriptors [app]
  {:checks (merge (descriptor-checks app :per-tenant) (descriptor-checks app :shared))})

(defn post-batch [app tenants batch]
  (doseq [[tenant amount] (map vector tenants [1 10])]
    (post! (context app tenant) "handoff-account" (* batch amount) batch))
  true)

(defn- handoff-balances [app tenants]
  (session (mapv #(context app %) tenants)
    (fn [pinned] (mapv #(balance % "handoff-account") pinned))))

(defn checkpoint [app tenants]
  {:directory (:cache-dir app) :balances (handoff-balances app tenants)})

(defn recovery [app tenants old-directory]
  (let [restored (with-open [cache (lmdb/open-read-model-cache {:storage-dir old-directory :db-name "cp-test"})]
                   (binding [*minimum-batch* 2]
                     (handoff-balances (assoc app :cache cache) tenants)))
        rebuilt (handoff-balances app tenants)]
    {:checks {"Restarted node received a fresh deployment cache directory" (not= old-directory (:cache-dir app))
              "Retained tenant checkpoints resume using only events appended during downtime" (= [3 30] restored)
              "Cold tenant caches on the replacement process rebuild the same balances" (= [3 30] rebuilt)}}))

(defn -main
  "Commit A, then B, from a JVM with its own LMDB handles and PostgreSQL connection."
  [directory a b]
  (let [store (es/start {:conn (assoc (node/pg-config) :type :postgres)})]
    (try
      (with-open [cache (lmdb/open-read-model-cache {:storage-dir directory :db-name "cp-test"})]
        (doseq [tenant (map parse-uuid [a b])]
          (let [ctx (context {:event-store store :cache cache} tenant)]
            (post! ctx 1 2)
            (when-not (= 2 (balance ctx))
              (throw (ex-info "External writer did not materialize its commit" {:tenant tenant}))))))
      (finally (es/stop store) (shutdown-agents)))))

(defn- run-external-writer! [directory a b]
  (let [log (java.io.File/createTempFile "grain-live-writer-" ".log")
        cmd ["clojure" "-M:dev" "-m" "ai.obney.grain.control-plane-test-base.tenant-cache-scenarios"
             directory (str a) (str b)]]
    (try
      (let [child (.start (doto (ProcessBuilder. ^java.util.List cmd)
                            (.redirectErrorStream true) (.redirectOutput log)))]
        (try
          (when-not (and (.waitFor child 60 TimeUnit/SECONDS) (zero? (.exitValue child)))
            (throw (ex-info "External writer failed or timed out" {:output (slurp log)})))
          (finally
            (when (.isAlive child) (.destroyForcibly child) (.waitFor child)))))
      (finally (io/delete-file log)))))

(defn external-commits [{:keys [cache cache-dir] :as app}]
  (let [a (random-uuid) b (random-uuid)
        contexts (mapv #(context app %) [a b])
        _ (doseq [ctx contexts] (post! ctx 1 1))
        read-balances #(mapv balance %)
        initial (session contexts read-balances)
        first-store (kv/with-tenant-stores cache [a] #(get % a))
        raced? (atom false)
        callbacks (atom 0)
        ;; A=1 is pinned, then the other process commits A=2 followed by B=2.
        ;; Returning [1 2] would expose a pair that never existed.
        observed (lmdb-testing/after-first-joint-pin first-store
                   (fn [] (run-external-writer! cache-dir a b) (reset! raced? true))
                   #(session contexts (fn [pinned] (swap! callbacks inc) (read-balances pinned))))]
    {:checks {"External writer committed between the two tenant pins" (and (= [1 1] initial) @raced?)
              "Reader retries the impossible pair and observes both external commits" (= [2 2] observed)
              "Cross-process snapshot acquisition invokes the callback exactly once" (= 1 @callbacks)}}))
