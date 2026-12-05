(ns ai.obney.grain.read-model-processor-v2.tenant-cache-test
  (:require [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.core :as native]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.read-model-processor-v2.interface :as rm]
            [ai.obney.grain.read-model-processor-v2.interface-test :as fixture]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :each fixture/keyed-fixture)

(deftest managed-cache-routes-models-and-preserves-session-order
  (doseq [layout [:shared :per-tenant]]
    (let [config {:storage-dir (str (io/file fixture/*keyed-directory* (name layout)))
                  :db-name "models" :layout layout}
          replay? (atom true)
          model (fixture/keyed-register! (fn [s e]
                                           (assert @replay? "Reopen must resume from the stored checkpoint")
                                           (update s :n (fnil + 0) (:delta e))) {})
          ids [(random-uuid) (random-uuid)]
          contexts (fn [cache] (mapv #(assoc fixture/*keyed-ctx* :cache cache :tenant-id %) ids))
          ordinary {:name :test/total :version 1 :query {:types #{:keyed/change}}
                    :f (fn [s e] (update s :n (fnil + 0) (:delta e)))}]
      (with-open [cache (lmdb/open-read-model-cache config)]
        (let [[a b] (contexts cache)]
          (fixture/keyed-append! a [{:owner "x" :delta 1}])
          (fixture/keyed-append! b [{:owner "x" :delta 8}])
          (is (= [{:n 1} {:n 8}] (mapv #(rm/p % ordinary) [a b])))
          (is (= [8 1 8]
                 (rm/read-session [[b [model]] [a [model]] [b [model]]]
                   (fn [sessions] (mapv #(:n (rm/value % model "x")) sessions)))))))
      (reset! replay? false)
      (with-open [cache (lmdb/open-read-model-cache (dissoc config :layout))]
        (let [[a b] (contexts cache)]
          (is (= [1 8] (mapv #(:n (rm/value % model "x")) [a b]))))))))

(deftest cross-tenant-session-retries-an-impossible-pair-before-calling-the-reader
  (with-open [cache (lmdb/open-read-model-cache {:storage-dir (str fixture/*keyed-directory* "/joint")
                                                :db-name "models"})]
    (let [a (assoc fixture/*keyed-ctx* :cache cache)
          b (assoc a :tenant-id (random-uuid))
          model (fixture/keyed-register! (fn [s e] (update s :n (fnil + 0) (:delta e))) {})
          write! (fn [ctx]
                   (fixture/keyed-append! ctx [{:owner "x" :delta 1}])
                   (rm/value ctx model "x"))
          read! (fn [ctx] (:n (rm/value ctx model "x")))
          owner (Thread/currentThread)
          a-env (kv/with-tenant-stores cache [(:tenant-id a)] #(-> % vals first :env))
          raced? (atom false) calls (atom 0)
          open-read @#'native/open-read-transaction]
      (doseq [ctx [a b]] (write! ctx))
      ;; A is pinned at 1. Commit A=2, then B=2, before pinning B.
      ;; The pair [1 2] never existed, even though each half is committed.
      (with-redefs-fn
        {#'native/open-read-transaction
         (fn [env]
           (let [txn (open-read env)]
             (when (and (identical? env a-env) (identical? owner (Thread/currentThread))
                        (compare-and-set! raced? false true))
               @(future (write! a) (write! b)))
             txn))}
        #(is (= [2 2]
                (rm/read-session [[a [model]] [b [model]]]
                  (fn [[sa sb]]
                    (swap! calls inc)
                    ;; Commits after acquisition cannot change either pinned view.
                    @(future (write! a) (write! b))
                    [(read! sa) (read! sb)])))))
      (is @raced?)
      (is (= 1 @calls))
      (is (= [3 3] (mapv read! [a b])))
      (let [failure (Exception. "reader failed")]
        (is (identical? failure
              (try (rm/read-session [[a [model]] [b [model]]] (fn [_] (throw failure)))
                   (catch Exception e e)))))
      (is (= [3 3] (rm/read-session [[a [model]] [b [model]]] #(mapv read! %)))))))

(deftest tenant-router-covers-scopes-partitions-and-deferred-traversal
  (with-open [cache (lmdb/open-read-model-cache {:storage-dir (str fixture/*keyed-directory* "/scopes")
                                                :db-name "models"})]
    (let [a (assoc fixture/*keyed-ctx* :cache cache)
          b (assoc a :tenant-id (random-uuid))
          key-id (random-uuid)
          model (fixture/keyed-register! (fn [s e] (assoc s :n (:delta e))) {})
          scope #(rm/scoped-context % {:tags #{[:account key-id]}})
          partitioned {:name :tenant/items :version 1 :query {:types #{:keyed/change}}
                       :entity-id-fn :owner :partition-fn :bucket :partition-key "b"
                       :f (fn [s e] (assoc s (:owner e) (select-keys e [:owner :bucket :delta])))}
          rows (rm/values (scope a) model)]
      (doseq [[ctx delta] [[a 1] [b 8]]]
        (fixture/keyed-append! ctx [{:owner "x" :bucket "b" :delta delta
                                     :event/tags #{[:account key-id]}}]))
      (is (= [{:key "x" :value {:n 1}}] (into [] rows)))
      (is (= [1 8] (mapv #(:delta (get (rm/p % partitioned) "x")) [a b])))
      (is (= [8 1] (rm/read-session [[(scope b) [model]] [(scope a) [model]]]
                      (fn [ss] (mapv #(:n (rm/value % model "x")) ss))))))))

(deftest multi-tenant-cold-session-preserves-independent-indexes-and-request-order
  (with-open [cache (lmdb/open-read-model-cache {:storage-dir (str fixture/*keyed-directory* "/fleet")
                                                :db-name "models"})]
    (let [contexts (vec (repeatedly 32 #(assoc fixture/*keyed-ctx* :cache cache :tenant-id (random-uuid))))
          model (fixture/keyed-register! (fn [_ e] {:rank (:delta e)}) {:indexes {:rank :rank}})]
      (doseq [[i ctx] (map-indexed vector contexts)]
        (fixture/keyed-append! ctx [{:owner "common" :delta i}]))
      (let [read-all #(rm/read-session (mapv (fn [ctx] [ctx [model]]) (reverse contexts))
                        (fn [sessions]
                          (mapv (fn [ctx]
                                  (-> (rm/page ctx model {:index :rank :limit 1})
                                      :entries first :value :rank))
                                sessions)))]
        (is (= (reverse (range 32)) (read-all)))
        (is (= (reverse (range 32)) (read-all)))))))
