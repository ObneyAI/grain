(ns bench.pubsub
  "pubsub on core.async: 1M events published to a topic with one subscriber
  channel, measured until the subscriber has taken all of them.

  pubsub's input channel has a 1024-slot sliding buffer: a publisher that gets
  that far ahead of its subscribers loses the oldest messages. So the
  publisher here runs at most 512 messages ahead of the subscriber, and the
  figure is the rate at which every message is delivered."
  (:require [ai.obney.grain.pubsub.interface :as pubsub]
            [clojure.core.async :as async]
            [bench.events :as ev]
            [bench.util :as u]))

(defn run
  [{:keys [events items] :or {events 1000000 items 100000}}]
  (let [ps (pubsub/start {:type :core-async :topic-fn :event/type})
        ch (async/chan 1024)
        item-ids (ev/item-ids items)
        topic (first ev/event-types)
        ;; One topic, so every message reaches the subscriber.
        msgs (mapv #(assoc (ev/event item-ids %) :event/type topic) (range events))
        credit (java.util.concurrent.Semaphore. 512)
        done (promise)]
    (try
      (pubsub/sub ps {:topic topic :sub-chan ch})
      (async/thread
        (loop [n 0]
          (if (= n events)
            (deliver done n)
            (when (async/<!! ch)
              (.release credit)
              (recur (inc n))))))
      (let [[delivered ms] (u/timed (run! (fn [m] (.acquire credit) (pubsub/pub ps {:message m})) msgs)
                                    (deref done 600000 :timeout))]
        (when (= :timeout delivered) (throw (ex-info "pubsub did not deliver every message" {})))
        (u/throughput! :pubsub :publish-deliver events ms :max-in-flight 512))
      (finally (pubsub/stop ps)))))
