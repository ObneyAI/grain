(ns ai.obney.grain.kv-store-lmdb.interface.testing
  (:require [ai.obney.grain.kv-store-lmdb.core :as lmdb]))

(defn after-first-joint-pin
  "During read!, call f once on the calling thread, between the first and
   second LMDB pins in a joint read starting with first-store."
  [first-store f read!]
  (let [owner (Thread/currentThread)
        joint-read lmdb/joint-read
        open @#'lmdb/open-read-transaction
        armed? (atom true)
        pin (fn [env]
              (let [txn (open env)]
                (try
                  (when (and (identical? owner (Thread/currentThread))
                             (identical? env (:env first-store))
                             (compare-and-set! armed? true false))
                    (f))
                  txn
                  (catch Throwable t (.close txn) (throw t)))))]
    (with-redefs [lmdb/joint-read
                  (fn [stores callback]
                    (if (and (identical? owner (Thread/currentThread))
                             (identical? first-store (first stores))
                             (next stores) @armed?)
                      (with-redefs-fn {#'lmdb/open-read-transaction pin} #(joint-read stores callback))
                      (joint-read stores callback)))]
      (read!))))
