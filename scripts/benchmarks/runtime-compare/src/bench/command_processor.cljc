(ns bench.command-processor
  "command-processor-v2: 1M commands, each validated, handled, and appending
  one event, one after another, to a SQLite or PostgreSQL store. A warm-up of
  1,000 untimed commands, in a tenant of their own, runs first."
  (:require [ai.obney.grain.command-processor-v2.interface :as cp]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [ai.obney.grain.anomalies.interface :refer [anomaly?]]
            [bench.event-store :as bes]
            [bench.events :as ev]
            [bench.util :as u]))

(defschemas bench-commands
  {:bench/record-amount [:map [:item-id :uuid] [:amount :double]]})

(defn record-amount
  [{{:keys [item-id amount n]} :command}]
  {:command-result/events
   [(es/->event {:type (nth ev/event-types (mod n ev/type-count))
                 :tags #{[:item item-id]}
                 :body {:item-id item-id :seq n :name "item" :amount amount :labels [:alpha]}})]
   :command/result {:recorded n}})

(def registry {:bench/record-amount {:handler-fn record-amount}})

(defn run
  [{:keys [backend commands items warmup] :or {commands 1000000 items 100000 warmup 1000} :as opts}]
  (let [store (es/start {:conn (bes/conn opts)})
        tenant (random-uuid)
        item-ids (ev/item-ids items)
        ts (java.time.OffsetDateTime/now)
        command (fn [id-high i] {:command/name :bench/record-amount
                                 :command/id (java.util.UUID. id-high (long i))
                                 :command/timestamp ts
                                 :item-id (nth item-ids (mod i items))
                                 :amount (* 1.5 (mod i 1000))
                                 :n i})
        process! (fn [tenant cmd]
                   (let [r (cp/process-command {:command cmd
                                                :command-registry registry
                                                :event-store store
                                                :tenant-id tenant})]
                     (when (anomaly? r) (throw (ex-info "command failed" {:result r})))))]
    (try
      (let [warmup-tenant (random-uuid)]
        (dotimes [i warmup] (process! warmup-tenant (command 0x0457 i))))
      (u/latency! (keyword (str "command-processor-" (name backend))) :process-command commands
                  (fn [i] (process! tenant (command 0x0456 i)))
                  :events-appended commands :warmup warmup)
      (finally (es/stop store)))))
