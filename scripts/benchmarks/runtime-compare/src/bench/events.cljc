(ns bench.events
  "The benchmark event model: ten event types sharing one schema, spread over
  items, so reads can select by type (a tenth of the events) and by item tag
  (one item's events)."
  (:require [ai.obney.grain.event-store-v3.interface :as es]))

(def type-count 10)
(def event-types (mapv #(keyword "bench" (str "e" %)) (range type-count)))

(doseq [t event-types]
  (es/defevent t "A benchmark event."
    {:schema [:map
              [:item-id :uuid]
              [:seq :int]
              [:name :string]
              [:amount :double]
              [:labels [:vector :keyword]]]}))

(defn item-ids
  "Deterministic item IDs, so both runtimes build the same data."
  [n]
  (mapv #(java.util.UUID. 0x0123456789abcdef (long %)) (range n)))

(defn event
  "The i-th benchmark event. Items cycle, so item k has events k, k+items, ..."
  [items i]
  (let [item (nth items (mod i (count items)))]
    (es/->event {:type (nth event-types (mod i type-count))
                 :tags #{[:item item]}
                 :body {:item-id item
                        :seq i
                        :name (str "item " (mod i (count items)))
                        :amount (* 1.5 (mod i 1000))
                        :labels [:alpha :beta]}})))

(defn batches
  "n events in batches of batch-size, as vectors, built lazily."
  [items n batch-size]
  (->> (range n)
       (partition-all batch-size)
       (map (fn [is] (mapv #(event items %) is)))))
