(ns ai.obney.grain.control-plane.core-test
  "Tests for the control plane start/stop lifecycle with periodic loops and reactor."
  (:require [clojure.test :refer :all]
            [ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.control-plane.core :as cp]
            [ai.obney.grain.control-plane.events :as events]
            [ai.obney.grain.control-plane.assignment :as assignment]
            [ai.obney.grain.control-plane.harness :as harness]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [ai.obney.grain.pubsub.interface :as pubsub]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.schema-util.interface :refer [defschemas]]
            [chime.core :as chime]
            [clj-uuid :as uuid]
            [clojure.java.io :as io]))

(defschemas test-schemas
  {:test/lifecycle-event [:map]})

(deftest control-plane-events-are-defined
  (doseq [event-type [:grain.control/node-heartbeat
                      :grain.control/node-departed
                      :grain.control/lease-acquired
                      :grain.control/lease-released]]
    (let [definition (es/event-definition event-type)]
      (is (= event-type (:event/type definition)))
      (is (string? (:description definition)))
      (is (some? (:schema definition)))))
  (is (= {:retain-at-least {:seconds 3600 :nanos 0}
          :keep-latest-per {:tags #{:node}}}
         (:history/normalized
          (es/event-definition :grain.control/node-heartbeat))))
  (doseq [event-type [:grain.control/node-departed
                      :grain.control/lease-acquired
                      :grain.control/lease-released]]
    (is (nil? (:history (es/event-definition event-type))))))

(defn- delete-dir-recursively [dir]
  (let [f (io/file dir)]
    (when (.exists f)
      (run! #(when (.isFile %) (io/delete-file %))
            (file-seq f))
      (run! #(io/delete-file % true)
            (reverse (file-seq f))))))

(deftest start-and-stop-lifecycle
  (testing "Control plane starts, emits heartbeats, and stops cleanly"
    (let [dir (str "/tmp/cp-lifecycle-test-" (uuid/v4))
          store (es/start {:conn {:type :in-memory}})
          cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "test"}))]
      (try
        (let [cp-instance (cp/start {:event-store store
                                     :cache cache
                                                                          :heartbeat-interval-ms 200
                                     :staleness-threshold-ms 1000})]
          (try
            (let [ctx {:event-store store :cache cache
                       :tenant-id events/control-plane-tenant-id}]
              (harness/wait-for
               #(do (rmp/l1-clear!)
                    (= 1 (count (rmp/project ctx :grain.control/active-nodes)))))
              (let [nodes (rmp/project ctx :grain.control/active-nodes)]
                (is (= 1 (count nodes)))
                (is (contains? nodes (:node-id cp-instance)))))
            (finally
              (cp/stop cp-instance)))
          ;; After stop, departure event should exist
          (rmp/l1-clear!)
          (let [ctx {:event-store store :cache cache
                     :tenant-id events/control-plane-tenant-id}
                nodes (rmp/project ctx :grain.control/active-nodes)]
            (is (= 0 (count nodes)))))
        (finally
          (kv/stop cache)
          (es/stop store)
          (delete-dir-recursively dir))))))

(deftest coordinator-assigns-work-automatically
  (testing "Control plane coordinator automatically assigns tenant-processor pairs"
    (let [dir (str "/tmp/cp-coord-test-" (uuid/v4))
          store (es/start {:conn {:type :in-memory}})
          cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "test"}))
          tenant-1 (uuid/v4)]
      (try
        ;; Create a domain tenant
        (es/append store {:tenant-id tenant-1
                          :events [(es/->event {:type :test/lifecycle-event :body {}})]})
        (let [cp-instance (cp/start {:event-store store
                                     :cache cache
                                                                          :heartbeat-interval-ms 200
                                     :staleness-threshold-ms 1000})]
          (try
            (let [ctx {:event-store store :cache cache
                       :tenant-id events/control-plane-tenant-id}]
              (harness/wait-for
               #(do (rmp/l1-clear!)
                    (= 1 (count (rmp/project ctx :grain.control/lease-ownership)))))
              (let [leases (rmp/project ctx :grain.control/lease-ownership)]
                (is (= 1 (count leases)))
                (is (= (:node-id cp-instance)
                       (get leases tenant-1)))))
            (finally
              (cp/stop cp-instance))))
        (finally
          (kv/stop cache)
          (es/stop store)
          (delete-dir-recursively dir))))))

;; =====================================
;; Reactor: start/stop processors
;; =====================================

(deftest reactor-starts-processors-for-assigned-leases
  (testing "Control plane reactor starts a todo processor when a lease is assigned"
    (let [dir (str "/tmp/cp-reactor-test-" (uuid/v4))
          store (es/start {:conn {:type :in-memory}})
          cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "test"}))
          tenant-1 (uuid/v4)
          processed (atom [])]
      (try
        (let [prev-registry @tp/processor-registry*]
          (try
            (tp/register-processor!
             :test/reactor-proc
             {:topics [:test/lifecycle-event]
              :handler-fn (fn [{:keys [event]}]
                            (swap! processed conj (:event/id event))
                            {})})
            ;; Create a domain tenant with events
            (es/append store {:tenant-id tenant-1
                              :events [(es/->event {:type :test/lifecycle-event :body {}})]})
            ;; Start the control plane — poller will pick up the event
            (let [cp-instance (cp/start {:event-store store
                                         :cache cache
                                         :heartbeat-interval-ms 200
                                         :staleness-threshold-ms 1000})]
              (try
                ;; Wait for reactor to start the poller for tenant-1
                (harness/wait-for
                 #(contains? (or (cp/running-processors cp-instance) #{}) tenant-1))
                ;; Append another event — poller should process it
                (es/append store {:tenant-id tenant-1
                                  :events [(es/->event {:type :test/lifecycle-event :body {}})]})
                (harness/wait-for #(pos? (count @processed)))
                (is (pos? (count @processed))
                    "Reactor-started poller should process events")
                (finally
                  (cp/stop cp-instance))))
            (finally
              (reset! tp/processor-registry* prev-registry))))
        (finally
          (kv/stop cache)
          (es/stop store)
          (delete-dir-recursively dir))))))

(deftest reactor-stops-processors-on-shutdown
  (testing "Control plane reactor stops todo processors when the control plane stops"
    (let [dir (str "/tmp/cp-reactor-stop-test-" (uuid/v4))
          store (es/start {:conn {:type :in-memory}})
          cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "test"}))
          tenant-1 (uuid/v4)]
      (try
        (let [prev-registry @tp/processor-registry*]
          (try
            (tp/register-processor!
             :test/stop-proc
             {:topics [:test/lifecycle-event]
              :handler-fn (fn [_] {})})
            (es/append store {:tenant-id tenant-1
                              :events [(es/->event {:type :test/lifecycle-event :body {}})]})
            (let [cp-instance (cp/start {:event-store store
                                         :cache cache
                                         :heartbeat-interval-ms 200
                                         :staleness-threshold-ms 1000})]
              (harness/wait-for
               #(pos? (count (or (cp/running-processors cp-instance) #{}))))
              (is (pos? (count (or (cp/running-processors cp-instance) #{})))
                  "Should have running processors before stop")
              ;; Stop the control plane
              (cp/stop cp-instance)
              ;; Verify poller was stopped
              (is (nil? (cp/running-processors cp-instance))
                  "Should have no running processors after stop"))
            (finally
              (reset! tp/processor-registry* prev-registry))))
        (finally
          (kv/stop cache)
          (es/stop store)
          (delete-dir-recursively dir))))))

;; =====================================
;; DR1: No departure before drain
;; =====================================

(deftest dr1-departure-after-drain
  (testing "DR1: departure event is emitted only after in-flight work has drained"
    (let [dir (str "/tmp/cp-dr1-test-" (uuid/v4))
          store (es/start {:conn {:type :in-memory}})
          cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "test"}))
          tenant-1 (uuid/v4)
          effect-started (promise)
          effect-gate (promise)]
      (try
        (let [prev-registry @tp/processor-registry*]
          (try
            ;; Register a processor with a blocking effect — we control when it finishes
            (tp/register-processor!
             :test/dr1-slow-proc
             {:topics [:test/lifecycle-event]
              :handler-fn (fn [{:keys [event]}]
                            {:result/effect (fn []
                                              (deliver effect-started true)
                                              ;; Block until test releases the gate
                                              (deref effect-gate 10000 :timeout))
                             :result/checkpoint :after
                             :result/on-success []})})
            ;; Create tenant and event
            (es/append store {:tenant-id tenant-1
                              :events [(es/->event {:type :test/lifecycle-event :body {}})]})
            ;; Start control plane — will assign tenant and start processing
            (let [cp-instance (cp/start {:event-store store
                                         :cache cache
                                         :heartbeat-interval-ms 200
                                         :staleness-threshold-ms 1000})]
              ;; Wait for the effect to start (proves assignment fired, poller picked up the event, and the effect ran)
              (deref effect-started 10000 :timeout)
              ;; Now stop the control plane in a separate thread
              (let [stop-future (future (cp/stop cp-instance))]
                ;; Give stop a moment to begin draining
                (Thread/sleep 500)
                ;; Check: departure event should NOT exist yet (drain still in progress)
                (rmp/l1-clear!)
                (let [all-events (into []
                                   (remove #(= :grain/tx (:event/type %)))
                                   (es/read store {:tenant-id events/control-plane-tenant-id}))
                      departures (filter #(= :grain.control/node-departed (:event/type %)) all-events)]
                  (is (empty? departures)
                      "Departure event must not exist while drain is in progress"))
                ;; Release the gate — allow the effect to complete
                (deliver effect-gate :done)
                ;; Wait for stop to finish
                (deref stop-future 10000 :timeout)
                ;; Now departure should exist
                (rmp/l1-clear!)
                (let [all-events (into []
                                   (remove #(= :grain/tx (:event/type %)))
                                   (es/read store {:tenant-id events/control-plane-tenant-id}))
                      departures (filter #(= :grain.control/node-departed (:event/type %)) all-events)]
                  (is (= 1 (count departures))
                      "Departure event should exist after drain completes"))))
            (finally
              (reset! tp/processor-registry* prev-registry))))
        (finally
          (kv/stop cache)
          (es/stop store)
          (delete-dir-recursively dir))))))

;; =====================================
;; DR2: Heartbeat stops before drain
;; =====================================

(deftest dr2-heartbeat-stops-after-shutdown
  (testing "DR2: no new heartbeats appear after stop completes"
    (let [dir (str "/tmp/cp-dr2-test-" (uuid/v4))
          store (es/start {:conn {:type :in-memory}})
          cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir :db-name "test"}))]
      (try
        (let [cp-instance (cp/start {:event-store store
                                     :cache cache
                                     :heartbeat-interval-ms 200
                                     :staleness-threshold-ms 1000})
              hb-count (fn []
                         (count (filter #(= :grain.control/node-heartbeat (:event/type %))
                                        (into []
                                              (remove #(= :grain/tx (:event/type %)))
                                              (es/read store
                                                       {:tenant-id events/control-plane-tenant-id})))))]
          ;; Wait for at least 3 heartbeats (initial + 2 scheduled ticks)
          (harness/wait-for #(>= (hb-count) 3))
          ;; Stop the control plane — heartbeat schedule closes first
          (cp/stop cp-instance)
          ;; Record heartbeat count immediately after stop
          (let [all-after-stop (into []
                                 (remove #(= :grain/tx (:event/type %)))
                                 (es/read store {:tenant-id events/control-plane-tenant-id}))
                hb-count-after-stop (count (filter #(= :grain.control/node-heartbeat (:event/type %))
                                                   all-after-stop))]
            ;; Wait long enough for 2+ heartbeat cycles to have fired if not stopped
            (Thread/sleep 600)
            ;; Count again — should be the same
            (let [all-later (into []
                              (remove #(= :grain/tx (:event/type %)))
                              (es/read store {:tenant-id events/control-plane-tenant-id}))
                  hb-count-later (count (filter #(= :grain.control/node-heartbeat (:event/type %))
                                                all-later))]
              (is (= hb-count-after-stop hb-count-later)
                  "No new heartbeats after stop completes"))))
        (finally
          (kv/stop cache)
          (es/stop store)
          (delete-dir-recursively dir))))))

;; =====================================
;; PT-CAS3: Periodic task deduplication
;; =====================================

(defschemas pt-cas3-schemas
  {:test/billing-trigger [:map [:period :string]]
   ::billing-done [:map [:period :string]]})

(deftest pt-cas3-periodic-trigger-deduplication
  (testing "PT-CAS3: Two instances both run periodic trigger, CAS deduplicates, processor runs once"
    (let [dir-a (str "/tmp/cp-ptcas3-a-" (uuid/v4))
          dir-b (str "/tmp/cp-ptcas3-b-" (uuid/v4))
          store (es/start {:conn {:type :in-memory}})
          cache-a (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir-a :db-name "test"}))
          cache-b (kv/start (lmdb/->KV-Store-LMDB {:storage-dir dir-b :db-name "test"}))
          tenant-1 (uuid/v4)
          tenant-2 (uuid/v4)
          cycle-count (atom 0)]
      (try
        (let [prev-registry @tp/processor-registry*]
          (try
            ;; Register a billing processor
            (tp/register-processor! :test/billing-proc
              {:topics [:test/billing-trigger]
               :handler-fn (fn [{:keys [event]}]
                             {:result/events
                              [(es/->event {:type ::billing-done
                                            :body {:period (:period event)}})]})})
            ;; Create tenants
            (es/append store {:tenant-id tenant-1
                              :events [(es/->event {:type :test/lifecycle-event :body {}})]})
            (es/append store {:tenant-id tenant-2
                              :events [(es/->event {:type :test/lifecycle-event :body {}})]})
            ;; Start two control plane instances
            (let [cp-a (cp/start {:event-store store :cache cache-a
                                  :heartbeat-interval-ms 200
                                  :staleness-threshold-ms 1000})
                  _ (Thread/sleep 100)
                  cp-b (cp/start {:event-store store :cache cache-b
                                  :heartbeat-interval-ms 200
                                  :staleness-threshold-ms 1000})]
              (try
                ;; Wait for assignment — each tenant gets a lease
                (let [ctx {:event-store store :cache cache-a
                           :tenant-id events/control-plane-tenant-id}]
                  (harness/wait-for
                   #(do (rmp/l1-clear!)
                        (= 2 (count (rmp/project ctx :grain.control/lease-ownership))))))
                ;; Both "nodes" try to append billing triggers with CAS
                ;; Simulate 3 periodic cycles
                (dotimes [i 3]
                  (let [period (str "2026-03-23-cycle-" i)]
                    ;; Node A tries
                    (es/append store
                      {:tenant-id tenant-1
                       :events [(es/->event {:type :test/billing-trigger :body {:period period}})]
                       :cas {:types #{:test/billing-trigger}
                             :predicate-fn (fn [existing]
                                             (not (some #(= period (:period %))
                                                        (into [] existing))))}})
                    ;; Node B tries the same
                    (es/append store
                      {:tenant-id tenant-1
                       :events [(es/->event {:type :test/billing-trigger :body {:period period}})]
                       :cas {:types #{:test/billing-trigger}
                             :predicate-fn (fn [existing]
                                             (not (some #(= period (:period %))
                                                        (into [] existing))))}})
                    ;; Same for tenant-2
                    (es/append store
                      {:tenant-id tenant-2
                       :events [(es/->event {:type :test/billing-trigger :body {:period period}})]
                       :cas {:types #{:test/billing-trigger}
                             :predicate-fn (fn [existing]
                                             (not (some #(= period (:period %))
                                                        (into [] existing))))}})
                    (es/append store
                      {:tenant-id tenant-2
                       :events [(es/->event {:type :test/billing-trigger :body {:period period}})]
                       :cas {:types #{:test/billing-trigger}
                             :predicate-fn (fn [existing]
                                             (not (some #(= period (:period %))
                                                        (into [] existing))))}})))
                ;; Wait until both tenants show 3 billing-done events each
                (let [done-count (fn [tid]
                                   (count (filter #(= ::billing-done (:event/type %))
                                                  (into []
                                                        (remove #(= :grain/tx (:event/type %)))
                                                        (es/read store {:tenant-id tid})))))]
                  (harness/wait-for
                   #(and (= 3 (done-count tenant-1)) (= 3 (done-count tenant-2)))
                   {:timeout-ms 15000}))
                ;; Verify: each tenant has exactly 3 triggers (one per cycle, CAS deduped)
                (doseq [tid [tenant-1 tenant-2]]
                  (let [all (into []
                              (remove #(= :grain/tx (:event/type %)))
                              (es/read store {:tenant-id tid}))
                        triggers (filter #(= :test/billing-trigger (:event/type %)) all)
                        results (filter #(= ::billing-done (:event/type %)) all)]
                    (is (= 3 (count triggers))
                        (str "Tenant should have 3 triggers, got " (count triggers)))
                    (is (= 3 (count results))
                        (str "Tenant should have 3 billing results, got " (count results)))))
                (finally
                  (cp/stop cp-a)
                  (cp/stop cp-b))))
            (finally
              (reset! tp/processor-registry* prev-registry))))
        (finally
          (kv/stop cache-a)
          (kv/stop cache-b)
          (es/stop store)
          (delete-dir-recursively dir-a)
          (delete-dir-recursively dir-b))))))

;; NodeProcessing.PollerConcurrency
(deftest poller-size-validated-before-node-start
  (with-redefs [chime/chime-at (fn [& _] (throw (AssertionError. "Scheduled before validation")))
                cp/emit-heartbeat! (fn [& _] (throw (AssertionError. "Announced before validation")))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #":concurrency-controller"
          (cp/start {:concurrency-controller {}})))
    (doseq [size [nil 0 -1 1.5 "4" 2147483648]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":thread-pool-size"
            (cp/start {:thread-pool-size size}))))
    (doseq [size [nil 0 -1 1.5 "4"]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #":batch-size"
            (cp/start {:batch-size size}))))))

(deftest poller-size-on-first-assignment
  (doseq [[opts expected] [[{} (min 32 (+ 2 (.availableProcessors (Runtime/getRuntime))))]
                           [{:thread-pool-size 3} 3]
                           [{:concurrency-controller (acc/controller 1 (constantly :hold))} 32]]]
    (let [store (es/start {:conn {:type :in-memory}})
          instance (harness/make-instance store (uuid/v4))
          tid (uuid/v4)]
      (try
        (es/append store {:tenant-id tid :events [(es/->event {:type :test/lifecycle-event :body {}})]})
        (is (nil? (es/pressure-source store)))
        (let [start tp/start-tenant-poller
              received (promise)]
          (with-redefs [tp/start-tenant-poller (fn [config]
                                                (deliver received (:concurrency-controller config))
                                                (start config))]
            (let [node (cp/start (merge instance {:heartbeat-interval-ms 100} opts))]
              (try
                (is (harness/wait-for #(some? @(:poller-atom node))))
                (is (identical? (:concurrency-controller opts) (deref received 1000 :missing)))
                (is (= expected (.getMaximumPoolSize (:pool @(:poller-atom node)))))
                (finally (cp/stop node))))))
        (finally (harness/stop-instance instance) (es/stop store))))))

;; NodeProcessing.PollerBatchSize / Checkpointing.BatchCheckpointCompleteness
(deftest node-batches-pure-inputs-without-changing-delivery
  (doseq [[opts ends] [[{} [99 149]] [{:batch-size 150} [149]]]]
    (let [store (es/start {:conn {:type :in-memory}})
          instance (harness/make-instance store (uuid/v4))
          tid (uuid/v4)
          inputs (es/append store {:tenant-id tid
                                   :events (vec (repeat 150 (es/->event {:type :test/lifecycle-event :body {}})))})
          seen (atom [])
          checkpoints #(into [] (map :triggered-by)
                             (es/read store {:tenant-id tid :types #{:grain/todo-processor-checkpoint}}))
          old @tp/processor-registry*]
      (try
        (reset! tp/processor-registry* {})
        (tp/register-processor! :test/batch
          (fn [{:keys [event]}] (swap! seen conj (:event/id event)) {})
          {:topics #{:test/lifecycle-event}})
        (let [node (cp/start (merge instance {:heartbeat-interval-ms 100} opts))]
          (try
            (is (harness/wait-for #(= (:event/id (peek inputs)) (peek (checkpoints)))))
            (is (= (mapv :event/id inputs) @seen))
            (is (= (mapv #(:event/id (nth inputs %)) ends) (checkpoints)))
            (finally (cp/stop node))))
        (finally
          (reset! tp/processor-registry* old)
          (harness/stop-instance instance)
          (es/stop store))))))
