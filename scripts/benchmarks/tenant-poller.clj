;; Run in a fresh JVM with clojure -J-Xmx1g -M:dev scripts/benchmarks/tenant-poller.clj
;; Set POLLER_PG_PORT and POSTGRES_PASSWORD for the mixed workload on disposable
;; local PostgreSQL. Each run creates new tenants and leaves their data in place.
(require '[ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
         '[ai.obney.grain.event-store-v3.interface :as es]
         '[ai.obney.grain.event-store-postgres-v3.interface]
         '[clojure.java.io :as io]
         '[ai.obney.grain.schema-util.interface :refer [defschemas]]
         '[ai.obney.grain.todo-processor-v2.interface :as tp])
(import '[java.util.concurrent Semaphore])

(defschemas events {:bench/input [:map] :bench/other [:map] :bench/unused [:map]})

(defn now [] (System/nanoTime))
(defn ms [nanos] (/ nanos 1e6))
(defn elapsed [start] (ms (- (now) start)))

(defn await! [pred]
  (let [start (now)]
    (while (not (pred))
      (when (> (elapsed start) 30000) (throw (ex-info "Poller stalled" {})))
      (Thread/sleep 2))))

(defn append! [store tid topic]
  (let [event (es/->event {:type topic :body {:sent (now)}})
        result (es/append store {:tenant-id tid :events [event]})]
    (when-not (vector? result) (throw (ex-info "Append failed" result)))
    (:event/id (first result))))

(def processors (mapv #(keyword "bench" (str "p" %)) (range 80)))

(defn stop! [poller]
  (let [start (now)]
    (tp/stop-tenant-poller poller)
    (assert (and (.isTerminated (:pool poller)) (empty? @(:in-flight poller))
                 (not (.isAlive (:thread poller)))))
    (elapsed start)))

(defn burst! [size]
  (let [store (es/start {:conn {:type :in-memory}})
        tid (random-uuid)
        _ (append! store tid :bench/other)
        slots (Semaphore. 20)
        read-events es/read
        active (atom 0)
        peak (atom 0)
        calls (atom 0)
        first-read (promise)
        last-read (atom nil)
        caught-up? (fn [poller id]
                     (and (every? #(= id (get-in @(:watermarks poller) [tid %])) processors)
                          (empty? @(:in-flight poller))))]
    (doseq [p processors] (tp/register-processor! p (constantly {}) {:topics #{:bench/input}}))
    (let [poller (tp/start-tenant-poller {:event-store store :tenant-ids #{tid}
                                          :poll-interval-ms 100})]
      (try
        (assert (= size (.getMaximumPoolSize (:pool poller))))
        (await! #(caught-up? poller (es/head store tid)))
        (with-redefs [es/read (fn [s args]
                                (deliver first-read (now))
                                (swap! calls inc)
                                (swap! peak max (swap! active inc))
                                (.acquire slots)
                                (try
                                  (Thread/sleep 20)
                                  (read-events s args)
                                  (finally
                                    (swap! active dec)
                                    (.release slots)
                                    (swap! last-read (fnil max 0) (now)))))]
          (Thread/sleep 250)
          (assert (zero? @calls))
          (append! store tid :bench/other)
          (await! #(caught-up? poller (es/head store tid)))
          (assert (= 1 @calls) "Caught-up processors share one read")
          (let [span (ms (- @last-read @first-read))]
            (println :burst size :peak @peak :peak-excess (max 0 (- @peak 20))
                     :ms span :reads @calls)))
        (finally (stop! poller) (es/stop store))))))

(defn mixed! [store controller size]
  (let [tenants (repeatedly 2 random-uuid)
        subscribed (set (take 10 processors))
        seen (atom {})
        lag (atom [])
        config {:event-store store :concurrency-controller controller
                :tenant-ids (set tenants) :poll-interval-ms 25
                :batch-size 10}
        pool (get-in store [:state :ai.obney.grain.event-store-postgres-v3.core/connection-pool])
        bean (.getHikariPoolMXBean pool)
        waiting (atom 0)
        finished (promise)]
    (doseq [p processors]
      (tp/register-processor! p
        (fn [{:keys [tenant-id event]}]
          (swap! lag conj (elapsed (:sent event)))
          (swap! seen update [tenant-id p] (fnil conj []) (:event/id event))
          {})
        {:topics #{(if (subscribed p) :bench/input :bench/unused)}}))
    (let [poller (atom (tp/start-tenant-poller config))
          sampler (future
                    (while (not (realized? finished))
                      (swap! waiting max (.getThreadsAwaitingConnection bean))
                      (Thread/sleep 1)))]
      (try
        (assert (= (if controller (acc/capacity controller) size) (.getMaximumPoolSize (:pool @poller))))
        (let [start (now)
              halfway (promise)
              writers (mapv (fn [tid]
                              (future
                                (dotimes [i 50]
                                  (append! store tid (if (zero? (mod i 5)) :bench/other :bench/input))
                                  (when (= 24 i) (deliver halfway true))
                                  (Thread/sleep 20))))
                            (concat tenants tenants))]
          (await! #(realized? halfway))
          (let [stop-ms (stop! @poller)]
            (reset! poller (tp/start-tenant-poller config))
            (run! deref writers)
            (await! #(>= (count @lag) 1600))
            (let [span (elapsed start)]
              (stop! @poller)
              (deliver finished true)
              (doseq [tid tenants
                      :let [ids (into [] (map :event/id) (es/read store {:tenant-id tid :types #{:bench/input}}))
                            checkpoints (group-by :processor/name
                                                  (into [] (es/read store {:tenant-id tid
                                                                          :types #{:grain/todo-processor-checkpoint}})))]
                      p subscribed]
                (assert (= 80 (count ids)))
                (assert (= ids (get @seen [tid p])))
                (assert (= (last ids) (:triggered-by (last (get checkpoints p))))))
              (assert (= 1600 (count @lag)))
              (println :mixed size :peak-waiters @waiting :deliveries (count @lag)
                       :per-sec (/ 1600000 span) :p95-ms (nth (sort @lag) 1519)
                       :max-ms (apply max @lag) :stop-ms stop-ms))))
        (finally
          (deliver finished true)
          @sampler
          (when @(:running @poller) (stop! @poller)))))))

;; Simulate machine limits in this benchmark JVM only. Production callers
;; never need a worker-count option to run either polling mode.
(defn sweep! [trial!]
  (let [sizes [4 8 12 16 32]
        run! (fn [size] (with-redefs [acc/initial-limit (constantly size)] (trial! size)))]
    (println :warmup)
    (run! 12)
    (doseq [order [sizes (reverse sizes) sizes]]
      (println :trial)
      (doseq [size order] (run! size)))))

(try
  (println :source (str (io/resource "ai/obney/grain/todo_processor_v2/core.clj")))
  (sweep! burst!)
  (when-let [port (System/getenv "POLLER_PG_PORT")]
    (let [store (es/start {:conn {:type :postgres :server-name "127.0.0.1"
                                  :database-name "postgres" :port-number port
                                  :username "postgres" :password (System/getenv "POSTGRES_PASSWORD")
                                  :maximum-pool-size 20 :minimum-idle 20}})
          controller (acc/from-source (es/pressure-source store))]
      (try
        (sweep! #(mixed! store nil %))
        (mixed! store controller :adaptive)
        (finally (es/stop store)))))
  (finally (shutdown-agents)))
