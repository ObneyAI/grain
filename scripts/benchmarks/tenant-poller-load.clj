;; Run via tenant-poller.sh in a dedicated JVM with a fresh database per trial.
(require '[ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
         '[ai.obney.grain.event-store-postgres-v3.interface]
         '[ai.obney.grain.event-store-v3.interface :as es]
         '[ai.obney.grain.schema-util.interface :refer [defschemas]]
         '[ai.obney.grain.todo-processor-v2.interface :as tp]
         '[clojure.java.io :as io]
         '[clojure.string :as str])
(import '[java.util.concurrent ConcurrentLinkedQueue]
        '[java.util.concurrent.atomic AtomicLong]
        '[java.util.concurrent.locks LockSupport])

(defschemas events {:load/input [:map [:n :int] [:payload :string] [:amount :int]]
                    :load/output [:map [:source :uuid] [:amount :int]]
                    :load/unrelated [:map]})

(def rate 5000)
(def packet 10)
(def writers 8)
(def capacity 20)
(def processors (mapv #(keyword "load" (str "p" %)) (range 80)))
(def subscribed (take 10 processors))
(def payload (apply str (repeat 16 "abc0123456789xyz")))
(def checkpoint :grain/todo-processor-checkpoint)

(defn now [] (System/nanoTime))
(defn ms [start] (/ (- (now) start) 1e6))

(defn wait-until! [start offset-ms]
  (loop []
    (let [remaining (long (* 1e6 (- offset-ms (ms start))))]
      (when (pos? remaining)
        (LockSupport/parkNanos remaining)
        (recur)))))

(defn await! [label ready?]
  (let [start (now)]
    (while (not (ready?))
      (when (> (ms start) 240000) (throw (ex-info "Poller stalled" {:phase label})))
      (Thread/sleep 10))))

(defn p95 [samples]
  (let [values (vec (sort samples))]
    (when (seq values) (nth values (long (* 0.95 (dec (count values))))))))

(defn append! [store tid events]
  (let [result (es/append store {:tenant-id tid :events events})]
    (assert (and (vector? result) (= (count events) (count result))) (str "Append failed for " tid))))

;; Each tenant has exactly one writer. Timestamp every input before append,
;; then record lag only after its processor's checkpoint has committed.
(defn write-load! [store tenants submitted start total written latency lane]
  (doseq [i (range lane (quot total packet) writers)]
    (let [tid (tenants (mod i (count tenants)))
          base (* packet (quot i (count tenants)))
          events (mapv #(es/->event {:type :load/input
                                     :body {:n % :payload payload :amount (mod (* 211 %) 10000)}})
                       (range base (+ base packet)))]
      (wait-until! start (/ (* 1000 i packet) rate))
      (let [t (now)]
        (dotimes [j packet] (aset-long ^longs (submitted tid) (+ base j) t))
        (append! store tid events)
        (.add latency (ms t))
        (.addAndGet written packet)))))

;; DomainProcessing.ProcessedExactlyOncePerCheckpoint. Errors in a handler
;; can be caught by the poller, so report them back to the benchmark thread.
(defn register! [positions failure]
  (reset! tp/processor-registry* {})
  (doseq [p processors]
    (tp/register-processor! p
      (fn [{:keys [tenant-id event]}]
        (let [k [tenant-id p]
              position (positions k)
              n (when position (:handled @position))]
          (when-not (= n (:n event))
            (deliver failure [:out-of-order k n (:n event)]))
          (vswap! position assoc :handled (inc n) :id (:event/id event))
          (if (= p (first processors))
            {:result/events [(es/->event {:type :load/output
                                          :body {:source (:event/id event)
                                                 :amount (quot (* 107 (:amount event)) 100)}})]}
            {})))
      {:topics #{(if (some #{p} subscribed) :load/input :load/unused)}})))

(defn observe-append [append positions submitted lag delivered failure]
  (fn [store {:keys [tenant-id events] :as args}]
    (let [result (append store args)
          cp (peek events)]
      (if-not (vector? result)
        (deliver failure [:append tenant-id (:cognitect.anomalies/category result)])
        (when (= checkpoint (:event/type cp))
          (let [k [tenant-id (:processor/name cp)]
                position (positions k)
                {:keys [handled committed id]} @position
                end (now)]
            (when-not (and (< committed handled) (= id (:triggered-by cp)))
              (deliver failure [:checkpoint k committed handled]))
            (doseq [i (range committed handled)]
              (.add lag (long (/ (- end (aget ^longs (submitted tenant-id) i)) 1e6))))
            (vswap! position assoc :committed handled)
            (.addAndGet delivered (- handled committed)))))
      result)))

;; Checkpointing.BatchCheckpointCompleteness. Check durable state after the
;; pollers stop, independently of the in-process counters and timing hooks.
(defn verify! [store positions submitted tid]
  (let [read-type #(es/read store {:tenant-id tid :types #{%}})
        ids (into [] (map :event/id) (read-type :load/input))
        outputs (into [] (map :source) (read-type :load/output))
        tips (reduce #(assoc %1 (:processor/name %2) (:triggered-by %2)) {} (read-type checkpoint))]
    (assert (= (alength ^longs (submitted tid)) (count ids)) (str "Input count " tid))
    (assert (= ids outputs) (str "Missing, duplicate or reordered output " tid))
    (doseq [p subscribed]
      (let [{:keys [handled committed id]} @(positions [tid p])]
        (assert (= (count ids) handled committed) (str "Delivery count " [tid p]))
        (assert (= (peek ids) id (tips p)) (str "Final checkpoint " [tid p]))))))

(defn compete! [pool start third latency]
  (wait-until! start third)
  (while (< (ms start) (* 2 third))
    (let [t (now)]
      (with-open [_ (.getConnection pool)]
        (.add latency (ms t))
        (Thread/sleep 20)))))

(defn monitor! [pool start third finished]
  (let [bean (.getHikariPoolMXBean pool)]
    (loop [observations []]
      (if (deref finished 2 false)
        observations
        (recur (conj observations [(long (/ (ms start) third))
                                   (.getThreadsAwaitingConnection bean)]))))))

(defn wait-pct [samples]
  (when (seq samples)
    (/ (* 100.0 (count (filter (comp pos? second) samples))) (count samples))))

(defn ready? [poller group]
  (let [watermarks @(:watermarks poller)]
    (and (empty? @(:in-flight poller))
         (every? (fn [tid] (let [m (watermarks tid)]
                             (and (= (count processors) (count m)) (every? some? (vals m)))))
                 group))))

(defn stop! [poller]
  (when @(:running poller) (tp/stop-tenant-poller poller))
  (assert (and (.isTerminated (:pool poller)) (empty? @(:in-flight poller))
               (not (.isAlive (:thread poller))))))

(defn exercise! [store pool mode seconds]
  (let [tenants (vec (repeatedly 200 random-uuid))
        groups (if (= mode :shared) (partition 100 tenants) [tenants])
        controller (when-not (= mode :cpu) (acc/from-source (es/pressure-source store)))
        workers (if controller capacity (min 32 (+ 2 (.availableProcessors (Runtime/getRuntime)))))
        total (* seconds rate)
        goal (* total (count subscribed))
        submitted (into {} (for [[i tid] (map-indexed vector tenants)
                                 :let [packets (range i (quot total packet) (count tenants))]]
                             [tid (long-array (* packet (count packets)))]))
        positions (into {} (for [tid tenants p subscribed]
                             [[tid p] (volatile! {:handled 0 :committed 0})]))
        lag (ConcurrentLinkedQueue.)
        writes (ConcurrentLinkedQueue.)
        checkouts (ConcurrentLinkedQueue.)
        written (AtomicLong.)
        delivered (AtomicLong.)
        failure (promise)
        pollers (atom [])]
    (assert (= (= mode :cpu) (nil? controller)))
    (assert (= capacity (.getMaximumPoolSize pool)))
    (assert (zero? (mod (count tenants) writers)))
    (doseq [tid tenants] (append! store tid [(es/->event {:type :load/unrelated :body {}})]))
    (register! positions failure)
    (with-redefs [es/append (observe-append es/append positions submitted lag delivered failure)]
      (try
        (doseq [group groups]
          (swap! pollers conj (tp/start-tenant-poller {:event-store store :tenant-ids (set group)
                                                      :concurrency-controller controller})))
        (await! :initialization #(every? true? (map ready? @pollers groups)))
        (doseq [pp @pollers] (assert (= workers (.getMaximumPoolSize (:pool pp)))))
        (let [third (/ (* 1000 seconds) 3)
              start (now)
              finished (promise)
              meter (future (monitor! pool start third finished))
              clients (mapv (fn [_] (future (compete! pool start third checkouts))) (range 10))
              lanes (mapv (fn [lane] (future (write-load! store tenants submitted start total written writes lane)))
                          (range writers))]
          (try
            (doseq [tick (range 1 (inc seconds))]
              (wait-until! start (* 1000 tick))
              (println :second tick :limit (if controller (acc/limit controller) workers)
                       :written (.get written) :deliveries (.get delivered)
                       :backlog (- (* (count subscribed) (.get written)) (.get delivered)))
              (flush))
            (run! deref lanes)
            (run! deref clients)
            (let [write-ms (ms start)]
              (await! :drain #(or (realized? failure) (>= (.get delivered) goal)))
              (let [elapsed (ms start)
                    stop-start (now)]
                (run! stop! @pollers)
                (deliver finished true)
                (let [stop-ms (ms stop-start)
                      samples @meter
                      phases (group-by first samples)]
                  (assert (not (realized? failure)) (pr-str @failure))
                  (assert (= total (.get written)))
                  (assert (= goal (.get delivered) (count lag)))
                  (assert (pos? (count checkouts)))
                  (run! #(verify! store positions submitted %) tenants)
                  [(name mode) total goal (/ (* 1000 total) elapsed) (p95 lag) (p95 writes) (p95 checkouts)
                   (count checkouts) (reduce max (map second samples)) (wait-pct samples)
                   (wait-pct (phases 0)) (wait-pct (phases 1)) (wait-pct (phases 2))
                   (/ (- elapsed write-ms) 1000) stop-ms])))
            (finally
              (deliver finished true)
              (run! future-cancel (concat lanes clients)))))
        (finally (run! stop! @pollers))))))

(defn run-trial! [out [db mode seconds]]
  (println :trial db :mode mode :seconds seconds)
  (let [store (es/start {:conn {:type :postgres :server-name "127.0.0.1"
                                :database-name db :port-number (System/getenv "POLLER_PG_PORT")
                                :username "postgres" :password (System/getenv "POSTGRES_PASSWORD")
                                :maximum-pool-size capacity :minimum-idle capacity}})]
    (try
      (let [pool (get-in store [:state :ai.obney.grain.event-store-postgres-v3.core/connection-pool])
            row (exercise! store pool mode seconds)]
        (println :verified db row)
        (when-not (= db "warmup")
          (spit out (str (str/join "," (cons db row)) "\n") :append true)))
      (finally (es/stop store)))))

(try
  (let [out (io/file (first *command-line-args*) "results.csv")]
    (spit out (str "trial,mode,inputs,deliveries,inputs_s,checkpoint_p95_ms,write_p95_ms,checkout_p95_ms,"
                   "foreground_checkouts,peak_waiters,waiting_pct,before_pct,during_pct,after_pct,drain_s,stop_ms\n"))
    (doseq [trial [["warmup" :cpu 6] ["adaptive1" :adaptive 45] ["cpu1" :cpu 45]
                   ["cpu2" :cpu 45] ["adaptive2" :adaptive 45] ["shared" :shared 45]]]
      (run-trial! out trial)))
  (finally (shutdown-agents)))
