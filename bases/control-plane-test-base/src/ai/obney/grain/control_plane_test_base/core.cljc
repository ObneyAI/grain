(ns ai.obney.grain.control-plane-test-base.core
  "Minimal test app for live-testing the control plane with two instances.
   Each instance connects to shared Postgres, runs the control plane,
   and processes events. The test processor records which node handled
   each event for observability."
  (:require [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-retention.interface :as retention]
            [ai.obney.grain.event-store-postgres-v3.interface]
            [ai.obney.grain.pubsub.interface :as pubsub]
            [ai.obney.grain.event-tailer.interface :as event-tailer]
            [ai.obney.grain.control-plane.interface :as control-plane]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [ai.obney.grain.periodic-task.interface :as pt]
            [ai.obney.grain.read-model-processor-v2.interface :as rmp]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [com.brunobonacci.mulog :as u]
            [ai.obney.grain.control-plane-test-base.nrepl-server :as nrepl]
            [ai.obney.grain.webserver.interface :as webserver]
            [clj-uuid :as uuid]
            [clojure.core.async :as async]
            [clojure.data.json :as json]))

;; ------------------- ;;
;; Schemas             ;;
;; ------------------- ;;

(es/defevent :test/counter-incremented
  "A counter increment requested by a live scenario."
  {:schema [:map]})

(es/defevent :test/counter-processed
  "A scenario node processed a counter increment."
  {:schema [:map
            [:processed-by/node-id :uuid]
            [:processed-by/event-id :uuid]]})

(es/defevent :test/slow-work
  "Slow work requested by a reassignment scenario."
  {:schema [:map]})

(es/defevent :test/slow-work-done
  "A scenario node completed slow work."
  {:schema [:map
            [:processed-by/node-id :uuid]
            [:processed-by/event-id :uuid]
            [:processing-time-ms :int]]})

(es/defevent :test/slow-work-failed
  "Slow scenario work failed."
  {:schema [:map [:msg :string]]})

(es/defevent :test/billing-trigger
  "A billing period became eligible for scenario processing."
  {:schema [:map [:period :string]]})

(es/defevent :test/billing-done
  "Scenario billing completed for a period."
  {:schema [:map [:period :string]]})

(es/defevent :test/scheduled-trigger
  "A scheduled live-scenario period became eligible for processing."
  {:schema [:map [:period :string]]})

(es/defevent :test/scheduled-done
  "A scenario node processed a scheduled period."
  {:schema [:map
            [:period :string]
            [:processed-by/node-id :uuid]]})

;; ------------------- ;;
;; Processor           ;;
;; ------------------- ;;

(defonce node-id-atom (atom nil))

;; Tracks how many times each slow-work effect actually executed (keyed by event-id).
;; Used to detect duplicate effect firings that event-count-based verification misses.
(defonce slow-work-effect-executions (atom {}))

(defn counter-processor-handler
  "Processes :test/counter-incremented events by appending a
   :test/counter-processed event tagged with this node's ID."
  [{:keys [event event-store tenant-id]}]
  (let [node-id @node-id-atom]
    (u/log ::processing-event :node-id node-id :event-id (:event/id event) :tenant-id tenant-id)
    {:result/events
     [(es/->event {:type :test/counter-processed
                   :body {:processed-by/node-id node-id
                          :processed-by/event-id (:event/id event)}})]}))

(defn slow-work-handler
  "Processes :test/slow-work events with a deliberate delay.
   Uses at-least-once effect path so we can observe what happens
   when a node dies mid-processing. Tracks effect executions in an
   atom so tests can detect duplicate firings."
  [{:keys [event event-store tenant-id]}]
  (let [node-id @node-id-atom
        event-id (:event/id event)]
    {:result/effect (fn []
                      (swap! slow-work-effect-executions update event-id (fnil inc 0))
                      ;; Simulate slow work (2 seconds)
                      (Thread/sleep 2000))
     :result/checkpoint :after
     :result/on-success [(es/->event {:type :test/slow-work-done
                                       :body {:processed-by/node-id node-id
                                              :processed-by/event-id event-id
                                              :processing-time-ms 2000}})]}))

;; Register processors so the control plane can discover them
(tp/defprocessor :test counter-processor
  {:topics #{:test/counter-incremented}
   :grain.event-model/produces #{:test/counter-processed}}
  "Records which control-plane node processed a counter increment."
  [context]
  (counter-processor-handler context))

(tp/defprocessor :test slow-processor
  {:topics #{:test/slow-work}
   :grain.event-model/produces #{:test/slow-work-done}}
  "Runs deliberately slow work to exercise reassignment and effect replay."
  [context]
  (slow-work-handler context))

;; Periodic trigger — runs on every node, CAS deduplicates
(pt/defperiodic :test scheduled-trigger
  {:schedule {:every 3 :duration :seconds}
   :grain.event-model/produces #{:test/scheduled-trigger}}
  "Emits one deduplicated scheduled trigger for each period."
  [tenant-id time]
  (let [period (str (.toEpochMilli time))]
    {:result/events
     [(es/->event {:type :test/scheduled-trigger
                   :body {:period period}})]
     :result/cas
     {:types #{:test/scheduled-trigger}
      :predicate-fn (fn [existing]
                      (not (some #(= period (:period %))
                                 (into [] existing))))}}))

;; Processor that handles the trigger
(tp/defprocessor :test scheduled-handler
  {:topics #{:test/scheduled-trigger}
   :grain.event-model/produces #{:test/scheduled-done}}
  "Records which control-plane node processed a scheduled trigger."
  [context]
  (let [node-id @node-id-atom]
    {:result/events
     [(es/->event {:type :test/scheduled-done
                   :body {:period (:period (:event context))
                          :processed-by/node-id node-id}})]}))

;; ------------------- ;;
;; HTTP Server         ;;
;; ------------------- ;;

(defn- health-handler [_request]
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body (json/write-str {:status "ok"})})

(defn- whoami-handler [request]
  (let [node-id @node-id-atom]
    {:status 200
     :headers {"Content-Type" "application/json"}
     :body (json/write-str {:node-id (str node-id)
                            :routed "local"})}))

(defn- make-routes [routing-interceptor]
  #{["/health" :get [health-handler] :route-name ::health]
    ["/api/whoami" :get [routing-interceptor whoami-handler] :route-name ::whoami]})

(defn start-http-server [system]
  (let [cp (:control-plane system)
        http-port (Integer/parseInt (or (System/getenv "HTTP_PORT") "8080"))
        routing-interceptor (control-plane/tenant-routing-interceptor
                              {:extract-tenant-id (fn [ctx]
                                                    (when-let [tid-str (get-in ctx [:request :headers "x-tenant-id"])]
                                                      (try (java.util.UUID/fromString tid-str)
                                                           (catch Exception _ nil))))
                               :this-node-id (:node-id cp)
                               :ctx (:ctx system)
                               :staleness-threshold-ms 6000})
        routes (make-routes routing-interceptor)
        ;; Pedestal on Jetty on the JVM, on Jolt's HTTP server on Jolt.
        server (webserver/start {:http/port http-port
                                 :http/join? false
                                 :http/routes routes})]
    (println (str "HTTP server on port " http-port))
    server))

(defn stop-http-server [server]
  (when server (webserver/stop server)))

;; ------------------- ;;
;; System              ;;
;; ------------------- ;;

(defn pg-config []
  {:server-name   (or (System/getenv "PG_HOST") "localhost")
   :port-number   (or (System/getenv "PG_PORT") "5432")
   :username      (or (System/getenv "PG_USER") "postgres")
   :password      (or (System/getenv "PG_PASSWORD") "password")
   :database-name (or (System/getenv "PG_DATABASE") "obneyai")})

(defn start
  "Start the test app. Returns a system map."
  []
  (u/set-global-context! {:app-name "control-plane-test"})
  ;; mulog-adv-console's JSON publisher needs Jackson, which Jolt lacks.
  (let [console-stop (u/start-publisher! #?(:jolt {:type :console}
                                            :clj {:type :console-json :pretty? true}))
        nrepl-port (Integer/parseInt (or (System/getenv "NREPL_PORT") "7888"))
        http-port (Integer/parseInt (or (System/getenv "HTTP_PORT") "8080"))
        node-hostname (or (System/getenv "NODE_HOSTNAME") "localhost")
        cache-dir (str "/tmp/grain-cp-test-" (uuid/v4))

        ;; Core infrastructure
        event-pubsub (pubsub/start {:type :core-async :topic-fn :event/type})
        event-store (es/start {:conn (assoc (pg-config) :type :postgres)
                               :event-pubsub event-pubsub})
        event-tailer (event-tailer/start {:event-store event-store
                                           :event-pubsub event-pubsub
                                           :poll-interval-ms 100
                                           :batch-size 100})
        cache (kv/start (lmdb/->KV-Store-LMDB {:storage-dir cache-dir :db-name "cp-test"}))

        ;; Control plane — include address in node metadata for routing
        cp (control-plane/start {:event-store event-store
                                 :cache cache
                                 :event-pubsub event-pubsub
                                 :node-metadata {:address (str node-hostname ":" http-port)}
                                 :heartbeat-interval-ms 2000
                                 :staleness-threshold-ms 6000})

        ;; Periodic triggers — every node runs these, CAS deduplicates
        periodic-triggers (pt/start-periodic-triggers!
                            {:append-fn (partial es/append event-store)
                             :tenant-ids-fn #(set (keys (es/tenants event-store)))})

        ;; nREPL for live interaction
        nrepl-server (nrepl/start nrepl-port)

        system {:event-store event-store
                :event-pubsub event-pubsub
                :event-tailer event-tailer
                :tail-probe (atom nil)
                :cache cache
                :cache-dir cache-dir
                :control-plane cp
                :periodic-triggers periodic-triggers
                :nrepl-server nrepl-server
                :console-stop console-stop
                :ctx {:event-store event-store
                      :cache cache
                      :tenant-id ai.obney.grain.control-plane.events/control-plane-tenant-id}}

        ;; HTTP server with routing interceptor
        http-server (start-http-server system)]

    ;; Store node-id for the processor handler
    (reset! node-id-atom (:node-id cp))

    (u/log ::started :node-id (:node-id cp) :nrepl-port nrepl-port :http-port http-port)
    (println (str "Node " (:node-id cp) " started. nREPL on port " nrepl-port ", HTTP on port " http-port))

    (assoc system :http-server http-server)))

(defn stop-tail-probe!
  "Stop the current local tail probe, if one exists."
  [system]
  (when-let [probe @(:tail-probe system)]
    (doseq [event-types (:registrations probe)]
      (event-tailer/unsubscribe! (:event-tailer system)
                                 (:tenant-id probe)
                                 event-types))
    (async/close! (:chan probe))
    (reset! (:tail-probe system) nil)
    true))

(defn start-tail-probe!
  "Start or extend a local probe for events published through this node's pubsub.
   Repeated calls for the same tenant/types add overlapping tailer interest
   without adding another pubsub subscription."
  [system tenant-id event-types]
  (let [event-types (set event-types)]
    (if-let [probe @(:tail-probe system)]
      (do
        (when-not (= tenant-id (:tenant-id probe))
          (throw (ex-info "Tail probe already active for a different tenant"
                          {:existing-tenant-id (:tenant-id probe)
                           :requested-tenant-id tenant-id})))
        (event-tailer/subscribe! (:event-tailer system) tenant-id event-types)
        (swap! (:tail-probe system)
               (fn [p]
                 (-> p
                     (update :event-types into event-types)
                     (update :registrations conj event-types)
                     (update :subscription-count inc))))
        true)
      (let [ch (async/chan (async/sliding-buffer 256))
            events (atom [])]
        (doseq [event-type event-types]
          (pubsub/sub (:event-pubsub system) {:topic event-type :sub-chan ch}))
        (async/go-loop []
          (when-let [event (async/<! ch)]
            (swap! events conj event)
            (recur)))
        (event-tailer/subscribe! (:event-tailer system) tenant-id event-types)
        (reset! (:tail-probe system)
                {:tenant-id tenant-id
                 :event-types event-types
                 :registrations [event-types]
                 :subscription-count 1
                 :chan ch
                 :events events})
        true))))

(defn tail-probe-events
  "Return events observed by the current local tail probe."
  [system]
  (if-let [probe @(:tail-probe system)]
    @(:events probe)
    []))

(defn reset-tail-probe-events!
  "Clear the observed events for the current local tail probe."
  [system]
  (when-let [probe @(:tail-probe system)]
    (reset! (:events probe) [])
    true))

(defn stop
  "Stop the test app."
  [{:keys [control-plane periodic-triggers nrepl-server http-server event-tailer event-pubsub event-store cache console-stop]
    :as system}]
  (stop-tail-probe! system)
  (stop-http-server http-server)
  (pt/stop-periodic-triggers! periodic-triggers)
  (control-plane/stop control-plane)
  (nrepl/stop nrepl-server)
  (event-tailer/stop event-tailer)
  (pubsub/stop event-pubsub)
  (kv/stop cache)
  (es/stop event-store)
  (console-stop)
  (println "Stopped."))

;; ------------------- ;;
;; Helper functions     ;;
;; (for use from REPL) ;;
;; ------------------- ;;

(defn all-events
  "Show all non-tx events for a tenant."
  [system tenant-id]
  (into []
    (remove #(= :grain/tx (:event/type %)))
    (es/read (:event-store system) {:tenant-id tenant-id})))

(defn create-tenant!
  "Create a tenant by appending an initial event."
  [system tenant-id]
  (es/append (:event-store system)
    {:tenant-id tenant-id
     :events [(es/->event {:type :test/counter-incremented :body {}})]}))

(defn increment!
  "Append a counter-incremented event to a tenant."
  [system tenant-id]
  (es/append (:event-store system)
    {:tenant-id tenant-id
     :events [(es/->event {:type :test/counter-incremented :body {}})]}))

(defn exercise-retention!
  "Activate and exercise the real bookkeeping policies against the live store.
   Only retention's evaluation clock is advanced; stored event timestamps and
   the registered policy values are unchanged. Returns compact summaries rather
   than the potentially large exact-ID receipts.

   Processors and periodic triggers keep appending while this runs, so the
   result is judged against the records that existed when compaction
   committed: those ordered before its receipt, which compaction serializes
   with appends, plus the ones it deleted. Records appended after the receipt
   are counted separately."
  [system tenant-id]
  (let [store (:event-store system)
        admin (retention/administration
               store {:clock #(.plusHours (java.time.OffsetDateTime/now
                                            java.time.ZoneOffset/UTC)
                                           2)})
        control-tenant ai.obney.grain.control-plane.events/control-plane-tenant-id
        cases [{:event-type :grain.control/node-heartbeat
                :tenant-id control-tenant
                :key-tag :node}
               {:event-type :grain/todo-processor-checkpoint
                :tenant-id tenant-id
                :key-tag :processor}]
        key-of (fn [key-tag event]
                 (some #(when (= key-tag (first %)) (second %)) (:event/tags event)))
        summary (fn [key-tag events]
                  {:count (count events)
                   :keys (into #{} (keep #(key-of key-tag %)) events)})
        summarize (fn [{:keys [event-type tenant-id key-tag]}]
                    (summary key-tag (into [] (es/read store {:tenant-id tenant-id
                                                              :types #{event-type}}))))
        ;; Retained records split at this compaction's receipt, in store order.
        split-at-receipt (fn [{:keys [event-type tenant-id]} deleted-ids]
                           (let [receipt? #(and (= :grain.retention/compacted (:event/type %))
                                                (= event-type (:retention/event-type %))
                                                (= deleted-ids (set (:retention/deleted-event-ids %))))
                                 events (into [] (es/read store {:tenant-id tenant-id
                                                                 :types #{event-type :grain.retention/compacted}}))
                                 [before-receipt from-receipt] (split-with (complement receipt?) events)]
                             [(filterv #(= event-type (:event/type %)) before-receipt)
                              (filterv #(= event-type (:event/type %)) from-receipt)]))]
    (into {}
          (for [{:keys [event-type tenant-id] :as retention-case} cases]
            (do
              (retention/activate! admin event-type)
              (let [before (summarize retention-case)
                    estimate (retention/estimate admin event-type tenant-id 100000)
                    receipt (retention/compact! admin event-type tenant-id 100000)
                    deleted-ids (set (:retention/deleted-event-ids receipt))
                    [retained appended] (split-at-receipt retention-case deleted-ids)
                    key-tag (:key-tag retention-case)
                    newest-per-key (->> retained
                                        (group-by #(key-of key-tag %))
                                        vals
                                        (map #(:event/id (last %)))
                                        set)]
                [event-type
                 {:before before
                  :estimated (:eligible-count estimate)
                  :deleted (count deleted-ids)
                  ;; What existed when compaction committed: retained + deleted.
                  :at-compaction {:count (+ (count retained) (count deleted-ids))
                                  :keys (:keys (summary key-tag retained))}
                  :after (summary key-tag retained)
                  :retained-newest? (= newest-per-key (set (map :event/id retained)))
                  :appended-after (count appended)
                  :receipt? (boolean receipt)}]))))))

(defn append-checkpoint-gap!
  "Construct A before B without persistence metadata, commit and process B,
   then append A. Returns the store-assigned IDs and timestamps. Against the
   former constructor-owned metadata contract this reproduces the checkpoint
   ordering gap deterministically."
  [system tenant-id timeout-ms]
  (let [event-a (es/->event {:type :test/counter-incremented :body {:label :a}})
        event-b (es/->event {:type :test/counter-incremented :body {:label :b}})
        [persisted-b] (es/append (:event-store system)
                                {:tenant-id tenant-id :events [event-b]})
        deadline (+ (System/currentTimeMillis) timeout-ms)
        checkpointed? (fn []
                        (some #(and (= :grain/todo-processor-checkpoint (:event/type %))
                                    (= (:event/id persisted-b) (:triggered-by %)))
                              (all-events system tenant-id)))]
    (loop []
      (cond
        (checkpointed?) nil
        (>= (System/currentTimeMillis) deadline)
        (throw (ex-info "Timed out waiting for B checkpoint"
                        {:tenant-id tenant-id :event-id (:event/id persisted-b)}))
        :else (do (Thread/sleep 50) (recur))))
    (let [[persisted-a] (es/append (:event-store system)
                                  {:tenant-id tenant-id :events [event-a]})]
      {:final-a-id (:event/id persisted-a)
       :final-a-timestamp (:event/timestamp persisted-a)
       :final-b-id (:event/id persisted-b)
       :final-b-timestamp (:event/timestamp persisted-b)})))

(defn submit-slow-work!
  "Append a slow-work event to a tenant."
  [system tenant-id]
  (es/append (:event-store system)
    {:tenant-id tenant-id
     :events [(es/->event {:type :test/slow-work :body {}})]}))

(defn active-nodes
  "Show active (non-stale) nodes."
  [system]
  (rmp/l1-clear!)
  (control-plane/project-active-nodes (:ctx system) 6000))

(defn leases
  "Show current lease ownership."
  [system]
  (rmp/l1-clear!)
  (rmp/project (:ctx system) :grain.control/lease-ownership))

(defn processed-events
  "Show processed events for a tenant."
  [system tenant-id]
  (into []
    (comp (remove #(= :grain/tx (:event/type %)))
          (filter #(= :test/counter-processed (:event/type %))))
    (es/read (:event-store system) {:tenant-id tenant-id})))

(defn diagnose-slow-work
  "Analyze slow-work processing for a tenant: how many submitted,
   how many completed, how many checkpointed, which nodes processed them.
   Includes :effect-executions — the actual number of times the effect fn
   ran, which may exceed :completed if there are duplicate firings."
  [system tenant-id]
  (let [all (into []
              (remove #(= :grain/tx (:event/type %)))
              (es/read (:event-store system) {:tenant-id tenant-id}))
        submitted (filter #(= :test/slow-work (:event/type %)) all)
        done (filter #(= :test/slow-work-done (:event/type %)) all)
        checkpoints (filter #(= :grain/todo-processor-checkpoint (:event/type %)) all)
        failures (filter #(= :grain/todo-processor-effect-failure (:event/type %)) all)
        done-by-node (frequencies (map :processed-by/node-id done))
        effect-execs @slow-work-effect-executions
        total-effect-runs (reduce + 0 (vals effect-execs))
        duplicate-effects (into {} (filter #(> (val %) 1)) effect-execs)]
    {:submitted (count submitted)
     :completed (count done)
     :checkpointed (count checkpoints)
     :failures (count failures)
     :completed-by-node (into {} (map (fn [[k v]] [(str k) v])) done-by-node)
     :effect-executions total-effect-runs
     :duplicate-effects (count duplicate-effects)
     :events-by-type (frequencies (map :event/type all))}))

(defn reset-slow-work-tracking!
  "Reset the slow-work effect execution counter. Call before each test scenario."
  []
  (reset! slow-work-effect-executions {}))

(defn scheduled-trigger-summary
  "Summary of scheduled triggers and their processing for a tenant."
  [system tenant-id]
  (let [all (into []
              (remove #(= :grain/tx (:event/type %)))
              (es/read (:event-store system) {:tenant-id tenant-id}))
        triggers (filter #(= :test/scheduled-trigger (:event/type %)) all)
        done (filter #(= :test/scheduled-done (:event/type %)) all)]
    {:triggers (count triggers)
     :processed (count done)
     :by-node (frequencies (map #(str (:processed-by/node-id %)) done))}))

(defn running-processors
  "Show running processors on this node."
  [system]
  (control-plane/running-processors (:control-plane system)))

(defn route-for-tenant-check
  "Check routing decision for a tenant from this node's perspective."
  [system tenant-id]
  (rmp/l1-clear!)
  (let [cp (:control-plane system)
        ctx (:ctx system)
        leases (control-plane/project-lease-ownership ctx)
        active (control-plane/project-active-nodes ctx 6000)]
    (control-plane/route-for-tenant leases active (:node-id cp) tenant-id)))

(defn reactor-diagnostics
  "Detailed diagnostic state of the control plane reactor."
  [system]
  (let [cp (:control-plane system)
        poller-atom (:poller-atom cp)
        poller (when poller-atom @poller-atom)
        node-id (str (:node-id cp))
        raw-leases (leases system)
        raw-active (active-nodes system)]
    {:node-id node-id
     :poller-nil? (nil? poller)
     :poller-running? (when poller @(:running poller))
     :poller-tenant-count (when poller
                            (when-let [a (:tenant-ids-atom poller)]
                              (count @a)))
     :poller-tenants (when poller
                       (when-let [a (:tenant-ids-atom poller)]
                         (mapv str @a)))
     :lease-count (count raw-leases)
     :leases-by-owner (frequencies (map str (vals raw-leases)))
     :active-node-count (count raw-active)
     :active-node-ids (mapv str (keys raw-active))
     :departure-events (let [all (into []
                                  (filter #(= :grain.control/node-departed (:event/type %)))
                                  (es/read (:event-store system)
                                    {:tenant-id ai.obney.grain.control-plane.events/control-plane-tenant-id}))]
                          (mapv (fn [e] {:node (str (:node/id e))
                                         :id (str (:event/id e))}) all))
     :node-b-heartbeats-after-departure
     (let [all-events (into []
                        (remove #(= :grain/tx (:event/type %)))
                        (es/read (:event-store system)
                          {:tenant-id ai.obney.grain.control-plane.events/control-plane-tenant-id}))
           departures (filter #(= :grain.control/node-departed (:event/type %)) all-events)
           departure-ids (set (map :event/id departures))]
       ;; Find heartbeats from any departed node that come AFTER its departure event
       (let [departed-nodes (set (map :node/id departures))]
         (->> all-events
              (filter #(and (= :grain.control/node-heartbeat (:event/type %))
                            (contains? departed-nodes (:node/id %))))
              (filter (fn [hb]
                        (some (fn [dep]
                                (and (= (:node/id hb) (:node/id dep))
                                     (pos? (compare (str (:event/id hb))
                                                    (str (:event/id dep))))))
                              departures)))
              (mapv (fn [e] {:node (str (:node/id e))
                              :id (str (:event/id e))})))))}))
(defn diagnose-tenant
  "Full diagnostic for a tenant: which events were incremented, which were
   processed, which are missing, which are duplicated."
  [system tenant-id]
  (let [all (into []
              (remove #(= :grain/tx (:event/type %)))
              (es/read (:event-store system) {:tenant-id tenant-id}))
        increments (->> all
                        (filter #(= :test/counter-incremented (:event/type %)))
                        (mapv :event/id))
        processed (->> all
                       (filter #(= :test/counter-processed (:event/type %)))
                       (mapv :processed-by/event-id))
        checkpoints (->> all
                         (filter #(= :grain/todo-processor-checkpoint (:event/type %)))
                         (mapv :triggered-by))
        increment-set (set increments)
        processed-set (set processed)
        checkpoint-set (set checkpoints)
        missing (clojure.set/difference increment-set processed-set)
        unexpected (clojure.set/difference processed-set increment-set)
        uncheckpointed (clojure.set/difference processed-set checkpoint-set)
        duplicate-processed (let [freqs (frequencies processed)]
                              (into {} (filter #(> (val %) 1)) freqs))]
    {:tenant-id tenant-id
     :increments (count increments)
     :processed (count processed)
     :checkpoints (count checkpoints)
     :missing-count (count missing)
     :missing-event-ids (vec missing)
     :unexpected-count (count unexpected)
     :duplicate-processed duplicate-processed
     :uncheckpointed-count (count uncheckpointed)}))

;; ------------------- ;;
;; Main                ;;
;; ------------------- ;;

(defonce app (atom nil))

(defn -main [& _]
  (when-let [delay (System/getenv "START_DELAY_MS")]
    (let [ms (Integer/parseInt delay)]
      (println (str "Delaying start by " ms "ms..."))
      (Thread/sleep ms)))
  (reset! app (start))
  (.addShutdownHook (Runtime/getRuntime)
    (Thread. #(when @app (stop @app))))
  ;; Block forever so the container stays alive
  @(promise))
