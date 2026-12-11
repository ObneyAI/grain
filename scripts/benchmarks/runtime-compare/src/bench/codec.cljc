(ns bench.codec
  "Building events (event-store-v3's ->event, which validates its arguments
  with malli) and Fressian encoding and decoding (fressian-util), over 1M
  events."
  (:require [ai.obney.grain.fressian-util.interface :as fressian]
            [bench.events :as ev]
            [bench.util :as u]))

(defn run
  [{:keys [events items] :or {events 1000000 items 100000}}]
  (let [item-ids (ev/item-ids items)
        ;; Store-shaped events: what a store hands back from a read.
        stored (fn [i] (assoc (ev/event item-ids i)
                              :event/id (java.util.UUID. 0x0123 (long i))
                              :event/timestamp (java.time.OffsetDateTime/now)))]
    (let [[_ ms] (u/timed (dotimes [i events] (ev/event item-ids i)))]
      (u/throughput! :event-model :build-event events ms))

    (let [sample (stored 1)
          encoded (fressian/encode sample)]
      (u/micro! :fressian :encode-event #(fressian/encode sample) :bytes (alength ^bytes encoded))
      (u/micro! :fressian :decode-event #(fressian/decode encoded)))

    ;; Bulk, in chunks built outside the timers: encode each event, then
    ;; decode what was encoded.
    (let [chunk 10000
          [enc-ms dec-ms]
          (reduce (fn [[enc dec] start]
                    (let [evs (mapv stored (range start (min events (+ start chunk))))
                          [bs e] (u/timed (mapv fressian/encode evs))
                          [_ d] (u/timed (run! fressian/decode bs))]
                      [(+ enc e) (+ dec d)]))
                  [0.0 0.0]
                  (range 0 events chunk))]
      (u/throughput! :fressian :encode-bulk events enc-ms)
      (u/throughput! :fressian :decode-bulk events dec-ms))))
