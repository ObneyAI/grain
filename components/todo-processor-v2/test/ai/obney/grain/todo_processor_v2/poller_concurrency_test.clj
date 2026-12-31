(ns ai.obney.grain.todo-processor-v2.poller-concurrency-test
  (:require [ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [ai.obney.grain.todo-processor-v2.core :as core]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [clojure.test :refer [deftest is use-fixtures]])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(defschemas events {:poller/input [:map [:n :int]]
                    :poller/other [:map [:n :int]]
                    :poller/noise [:map]})

(def ^:dynamic *store* nil)

(use-fixtures :each
  (fn [f]
    (let [registry @tp/processor-registry*]
      (binding [*store* (es/start {:conn {:type :in-memory}})]
        (try
          (reset! tp/processor-registry* {})
          (f)
          (finally
            (reset! tp/processor-registry* registry)
            (es/stop *store*)))))))

(defn- append! [tid n]
  (let [result (es/append *store* {:tenant-id tid
                                   :events [(es/->event {:type :poller/input :body {:n n}})]})]
    (is (vector? result))
    (:event/id (first result))))

(defn- register! [processor handler]
  (tp/register-processor! processor handler {:topics #{:poller/input}}))

;; DomainProcessing.BoundedTenantPolling / AdaptiveTenantPolling
(deftest automatic-worker-bound
  (let [cpu-bound (min 32 (+ 2 (.availableProcessors (Runtime/getRuntime))))]
    (doseq [[opts expected] [[{} cpu-bound]
                             [{:thread-pool-size 1} cpu-bound]
                             [{:concurrency-controller (acc/controller 2 (constantly :hold))
                               :thread-pool-size 99} 2]
                             [{:concurrency-controller (acc/controller 100 (constantly :spare))} 32]]]
      (let [poller (tp/start-tenant-poller (merge {:event-store *store* :tenant-ids #{}} opts))]
        (try
          (is (= expected (.getMaximumPoolSize (:pool poller))))
          (finally (tp/stop-tenant-poller poller))))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #":concurrency-controller"
        (tp/start-tenant-poller {:concurrency-controller {} :event-store *store* :tenant-ids #{}}))))

;; DomainProcessing.BoundedTenantPolling / TenantsProcessConcurrently
(defn- check-two-concurrent-batches! [controller]
  (let [tenants (set (repeatedly 2 random-uuid))
        processors (mapv #(keyword (str "worker-" %)) (range 7))
        all-pairs (for [t tenants p processors] [t p])
        first-tenants (atom #{})
        saturated (CountDownLatch. 2)
        third-read (promise)
        release (promise)
        active (atom 0)
        peak (atom 0)
        seen (atom {})
        complete (CountDownLatch. (count all-pairs))
        read-events es/read]
    (doseq [t tenants n (range 5)] (append! t n))
    (doseq [p processors]
      (register! p (fn [{:keys [tenant-id event]}]
                     (swap! seen update [tenant-id p] (fnil conj []) (:n event))
                     (when (= 4 (:n event)) (.countDown complete))
                     {})))
    (with-redefs [es/read (fn [store args]
                            (when (> (swap! peak max (swap! active inc)) 2) (deliver third-read true))
                            (try
                              (swap! first-tenants conj (:tenant-id args))
                              (.countDown saturated)
                              (deref release 5000 nil)
                              (read-events store args)
                              (finally (swap! active dec))))]
      (let [poller (tp/start-tenant-poller {:event-store *store* :tenant-ids tenants
                                            :concurrency-controller controller
                                            :batch-size 1 :poll-interval-ms 1})]
        (try
          (is (.await saturated 5 TimeUnit/SECONDS))
          (is (= tenants @first-tenants) "Spread the first two slots across tenants")
          (is (false? (deref third-read 200 false)))
          (is (= 2 (count @(:in-flight poller))) "No backlog behind blocked reads")
          (deliver release true)
          (is (.await complete 10 TimeUnit/SECONDS))
          (finally (deliver release true) (tp/stop-tenant-poller poller)))
        (is (= 2 @peak))
        (is (empty? @(:in-flight poller)))
        (is (= (zipmap all-pairs (repeat [0 1 2 3 4])) @seen))))))

(deftest more-processors-than-workers
  (check-two-concurrent-batches! (acc/controller 2 (constantly :hold)))
  ;; The injected limit must apply even when the worker pool has spare capacity.
  (check-two-concurrent-batches! (acc/controller 5 (constantly :spare) (constantly {:limit 2}))))

;; A single worker must check ownership after waiting, including between events.
(deftest lease-moves-while-waiting
  (let [tenants (set (repeatedly 3 random-uuid))
        [active waiting retained] (seq tenants)
        owned (atom tenants)
        started (promise) resume (promise) finished (promise)
        seen (atom [])]
    (doseq [tid tenants n [1 2]] (append! tid n))
    (register! :worker (fn [{:keys [tenant-id event]}]
                         (deliver started tenant-id)
                         (deref resume 5000 nil)
                         (swap! seen conj [tenant-id (:n event)])
                         (when (and (= retained tenant-id) (= 2 (:n event)))
                           (deliver finished true))
                         {}))
    (let [poller (tp/start-tenant-poller {:event-store *store* :tenant-ids owned
                                          :concurrency-controller (acc/controller 1 (constantly :hold))
                                          :poll-interval-ms 1})
          first-tenant (deref started 5000 nil)]
      (try
        (is (= active first-tenant))
        (reset! owned #{retained})
        (deliver resume true)
        (is (deref finished 5000 false))
        (finally (deliver resume true) (tp/stop-tenant-poller poller)))
      (is (= [[active 1] [retained 1] [retained 2]] @seen))
      (is (not (contains? @(:watermarks poller) waiting))))))

;; GracefulPollerStop / Checkpointing.CatchUpCompleteness
(deftest stop-during-batch-and-resume-concurrent-writes
  (let [tid (random-uuid)
        initial (append! tid 0)
        processors [:first :second :third]
        started (promise) resume (promise) stopping (promise)
        seen (atom {})
        done (CountDownLatch. (count processors))
        config {:event-store *store* :tenant-ids #{tid} :poll-interval-ms 1
                :concurrency-controller (acc/controller 1 (constantly :hold))
                :batch-size 3}]
    (append! tid 1)
    (doseq [p processors]
      (register! p (fn [{:keys [event]}]
                     (deliver started p)
                     (deref resume 10000 nil)
                     (swap! seen update p (fnil conj []) (:event/id event))
                     (when (= 99 (:n event)) (.countDown done))
                     {})))
    (let [poller (tp/start-tenant-poller config)
          first-proc (deref started 5000 nil)]
      (add-watch (:running poller) ::stop (fn [_ _ _ running?]
                                            (when-not running? (deliver stopping true))))
      (let [stop (future (tp/stop-tenant-poller poller))]
        (try
          (is (deref stopping 5000 false))
          (is (not (realized? stop)))
          (finally (deliver resume true) @stop)))
      (is (.isTerminated (:pool poller)))
      (is (empty? @(:in-flight poller)))
      (is (= {first-proc [initial]} @seen))
      (is (= initial (#'core/get-last-processed-id *store* tid first-proc))))
    (let [poller (tp/start-tenant-poller config)
          last-id (try
                    (let [writers (mapv #(future (doseq [n (range % (+ % 10))] (append! tid n))) [2 12])]
                      (run! deref writers)
                      (append! tid 99))
                    (finally
                      (is (.await done 10 TimeUnit/SECONDS))
                      (tp/stop-tenant-poller poller)))
          committed (into [] (map :event/id) (es/read *store* {:tenant-id tid :types #{:poller/input}}))]
      (is (= 23 (count committed)))
      (doseq [p processors]
        (is (= committed (get @seen p)))
        (is (= last-id (#'core/get-last-processed-id *store* tid p)))))))

(deftest single-worker-shares-capacity-across-backlogged-pairs
  (let [tid (random-uuid)
        order (atom [])
        complete (CountDownLatch. 6)]
    (doseq [n (range 3)] (append! tid n))
    (doseq [p [:left :right]]
      (register! p (fn [{:keys [event]}]
                     (swap! order conj [p (:n event)])
                     (.countDown complete)
                     {})))
    (let [poller (tp/start-tenant-poller {:event-store *store* :tenant-ids #{tid}
                                          :concurrency-controller (acc/controller 1 (constantly :hold))
                                          :batch-size 1 :poll-interval-ms 10})]
      (try
        (is (.await complete 5 TimeUnit/SECONDS))
        (finally (tp/stop-tenant-poller poller)))
      (is (= #{[:left 0] [:right 0]} (set (take 2 @order)))
          "Both pairs get a first turn before either takes a second batch"))))

(defn- append-noise! [tid]
  (es/append *store* {:tenant-id tid :events [(es/->event {:type :poller/noise :body {}})]})
  (es/head *store* tid))

(defn- await-position! [{:keys [in-flight watermarks]} tid n id]
  ;; Watermarks are published before the worker releases the pair.
  (let [ready (promise)
        check (fn [& _]
                (let [ps (get @watermarks tid)]
                  (when (and (empty? @in-flight) (= n (count ps)) (every? #{id} (vals ps)))
                    (deliver ready true))))]
    (add-watch in-flight ::caught-up check)
    (try
      (check)
      (is (deref ready 5000 false))
      (finally (remove-watch in-flight ::caught-up)))))

;; SharedSubscriptionReads / MonotonicGapFreeWatermark
(deftest unrelated-advance-needs-one-read-and-no-checkpoints
  (let [tid (random-uuid)
        first-head (append-noise! tid)
        read-events es/read
        reads (atom 0)]
    (doseq [i (range 12)]
      (tp/register-processor! (keyword (str "idle-" i)) (constantly {})
                              {:topics #{(keyword "unused" (str i))}}))
    (with-redefs [es/read (fn [s args]
                            (when (= first-head (:after args)) (swap! reads inc))
                            (read-events s args))]
      (let [poller (tp/start-tenant-poller {:event-store *store* :tenant-ids #{tid}
                                            :poll-interval-ms 2})]
        (try
          (await-position! poller tid 12 first-head)
          (await-position! poller tid 12 (append-noise! tid))
          (is (= 1 @reads))
          (is (empty? (into [] (es/read *store* {:tenant-id tid :types #{:grain/todo-processor-checkpoint}}))))
          (finally (tp/stop-tenant-poller poller)))))))

(deftest shared-window-preserves-each-subscriptions-next-batch
  (let [tid (random-uuid)
        start (append-noise! tid)
        seen (atom {})
        done (CountDownLatch. 6)]
    (doseq [[p topics] [[:both [:poller/input :poller/other]]
                        [:input [:poller/input]] [:other [:poller/other]]]]
      (tp/register-processor! p (fn [{:keys [event]}]
                                  (swap! seen update p (fnil conj []) (:n event))
                                  (.countDown done)
                                  {}) {:topics topics}))
    (let [poller (tp/start-tenant-poller {:event-store *store* :tenant-ids #{tid}
                                          :batch-size 2 :poll-interval-ms 2})]
      (try
        (await-position! poller tid 3 start)
        (es/append *store* {:tenant-id tid
                            :events (mapv #(es/->event {:type (if (= 3 %) :poller/other :poller/input)
                                                       :body {:n %}}) [1 2 3])})
        (is (.await done 5 TimeUnit/SECONDS))
        (finally (tp/stop-tenant-poller poller)))
      (is (= {:input [1 2] :other [3] :both [1 2 3]} @seen)))))

(deftest failed-shared-read-falls-back-without-skipping
  (let [tid (random-uuid)
        start (append-noise! tid)
        read-events es/read
        attempted (promise)
        delivered (promise)]
    (register! :input (fn [{:keys [event]}] (deliver delivered (:n event)) {}))
    (tp/register-processor! :other (constantly {}) {:topics #{:poller/other}})
    (with-redefs [es/read (fn [s {:keys [types] :as args}]
                            (if (= types #{:poller/input :poller/other})
                              (do (deliver attempted true) (throw (ex-info "Combined read unavailable" {})))
                              (read-events s args)))]
      (let [poller (tp/start-tenant-poller {:event-store *store* :tenant-ids #{tid}
                                            :poll-interval-ms 5})]
        (try
          (await-position! poller tid 2 start)
          (append! tid 42)
          (is (deref attempted 5000 false))
          (is (= 42 (deref delivered 5000 nil)))
          (finally (tp/stop-tenant-poller poller)))))))

;; DomainProcessing.AdaptiveTenantPolling
(deftest pollers-share-a-resource-and-can-stop-independently
  (let [c (acc/controller 1 (constantly :spare))
        first-tenant (random-uuid)
        second-tenant (random-uuid)
        started (promise) resume (promise) other (promise)
        start #(tp/start-tenant-poller {:event-store *store* :tenant-ids #{%}
                                        :concurrency-controller c
                                        :poll-interval-ms 5})]
    (doseq [tid [first-tenant second-tenant]] (append! tid 1))
    (register! :test/shared
      (fn [{:keys [tenant-id]}]
        (if (= first-tenant tenant-id)
          (do (deliver started true) (deref resume 5000 nil))
          (deliver other true))
        {}))
    (let [a (start first-tenant)]
      (try
        (is (deref started 2000 false))
        (let [b (start second-tenant)]
          (try
            (is (= :waiting (deref other 150 :waiting)))
            (tp/stop-tenant-poller b)
            (is (empty? @(:in-flight b)))
            (finally (when @(:running b) (tp/stop-tenant-poller b)))))
        (finally (deliver resume true) (tp/stop-tenant-poller a))))
    (let [b (start second-tenant)]
      (try
        (is (deref other 2000 false))
        (finally (tp/stop-tenant-poller b))))))
