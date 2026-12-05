#!/usr/bin/env clojure -M:dev

;; Comprehensive live test runner for the Grain control plane.
;; Parameterized for arbitrary node count. Manages Docker lifecycle.
;;
;; Usage: clojure -M:dev scripts/live-test.clj
;; Read-model scenarios only: clojure -M:dev scripts/live-test.clj read-models

(require '[nrepl.core :as nrepl])
(require '[clojure.java.shell :refer [sh]])
(require '[clojure.string :as str])

(def compose-file "docker-compose.cp-test.yml")
(def all-ports [7890 7891 7892])
(def primary-port (first all-ports))
(def victim-port (last all-ports))
(def victim-service "node-c")
(def victim-container "grain-node-c-1")
(def n-nodes (count all-ports))
(def n-tenants 6) ;; divisible by 3 and 2 for even splits

;; -------------------------------- ;;
;; State                            ;;
;; -------------------------------- ;;

(def results (atom {:pass 0 :fail 0 :error 0}))
(def tenant-ids (atom []))

;; -------------------------------- ;;
;; Shell / Docker helpers           ;;
;; -------------------------------- ;;

(defn docker [& args]
  (let [result (apply sh "docker" args)]
    (when (not= 0 (:exit result))
      (binding [*out* *err*]
        (println "docker" (str/join " " args) "failed:" (:err result))))
    result))

(defn compose [& args]
  (apply docker "compose" "-f" compose-file args))

(defn wait-for-port [port timeout-ms]
  (let [start (System/currentTimeMillis)]
    (loop []
      (if (> (- (System/currentTimeMillis) start) timeout-ms)
        false
        (if (try
              (with-open [_ (java.net.Socket. "localhost" port)]
                true)
              (catch Exception _ false))
          true
          (do (Thread/sleep 500) (recur)))))))

;; -------------------------------- ;;
;; nREPL helpers                    ;;
;; -------------------------------- ;;

(defn eval-on
  ([port code] (eval-on port code 15000))
  ([port code timeout-ms]
   (with-open [conn (nrepl/connect :port port)]
     (let [client (nrepl/client conn timeout-ms)
           results (nrepl/message client {:op :eval :code code})]
       (doseq [r results]
         (when (:err r) (binding [*out* *err*] (print (:err r)))))
       (some :value results)))))

(defn eval-read
  ([port code] (eval-read port code 15000))
  ([port code timeout-ms]
   (let [v (eval-on port code timeout-ms)]
     (when v (read-string v)))))

(defn setup-node! [port]
  ;; nREPL is opened inside (start) before (reset! app (start)) completes, so
  ;; simply requiring the namespace is not proof that the app is ready.
  ;; Each iteration: require namespaces AND check that @app is populated
  ;; with a :control-plane having a :node-id. Self-contained to tolerate
  ;; transient failures during app startup.
  (let [deadline (+ (System/currentTimeMillis) 180000)]
    (loop []
      (let [ready? (try
                     (eval-read port
                       "(do (require '[ai.obney.grain.control-plane-test-base.core :as app])
                            (require '[clj-uuid :as uuid])
                            (let [s @app/app]
                              (boolean (and s (:control-plane s) (:node-id (:control-plane s))))))")
                     (catch Exception _ false))]
        (cond
          ready? :ok
          (> (System/currentTimeMillis) deadline)
          (binding [*out* *err*]
            (println (str "Node on port " port " did not become ready within 180s")))
          :else (do (Thread/sleep 1000) (recur)))))))

(defn node-status [port]
  (eval-read port
    "(let [s @app/app]
       {:node-id (str (:node-id (:control-plane s)))
        :active-nodes (count (app/active-nodes s))
        :leases (count (app/leases s))
        :running (count (app/running-processors s))})"))

(defn lease-details [port]
  (eval-read port
    "(let [s @app/app]
       (->> (app/leases s)
            (map (fn [[tid owner]]
                   {:tenant (str tid) :owner (str owner)}))
            vec))"))

(defn create-tenants! [port n]
  (eval-read port
    (format
      "(let [s @app/app
             tids (repeatedly %d uuid/v4)]
         (doseq [t tids] (app/create-tenant! s t))
         (mapv str tids))" n)))

(defn increment! [port tenant-id]
  (eval-on port
    (format "(app/increment! @app/app (java.util.UUID/fromString \"%s\"))" tenant-id)))

(defn processed-count [port tenant-id]
  (eval-read port
    (format "(count (app/processed-events @app/app (java.util.UUID/fromString \"%s\")))" tenant-id)))

(defn increment-count [port tenant-id]
  (eval-read port
    (format "(count (filter (fn [e] (= :test/counter-incremented (:event/type e)))
                            (app/all-events @app/app (java.util.UUID/fromString \"%s\"))))" tenant-id)))

(defn start-tail-probe!
  ([port tenant-id]
   (start-tail-probe! port tenant-id #{:test/counter-incremented}))
  ([port tenant-id event-types]
   (eval-on port
     (format "(app/start-tail-probe! @app/app
                 (java.util.UUID/fromString \"%s\")
                 %s)"
             tenant-id (pr-str event-types)))))

(defn stop-tail-probe! [port]
  (eval-on port "(app/stop-tail-probe! @app/app)"))

(defn reset-tail-probe-events! [port]
  (eval-on port "(app/reset-tail-probe-events! @app/app)"))

(defn tail-probe-summary [port]
  (eval-read port
    "(mapv (fn [e]
             {:event-type (:event/type e)
              :event-id (some-> (:event/id e) str)
              :event-timestamp (some-> (:event/timestamp e) str)
              :tenant-id (some-> (:grain/tenant-id e) str)
              :triggered-by (some-> (:triggered-by e) str)
              :processed-event-id (some-> (:processed-by/event-id e) str)
              :n (:n e)})
           (app/tail-probe-events @app/app))"))

(defn wait-for-tail-probe-count [port expected-count timeout-ms]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [events (tail-probe-summary port)]
        (cond
          (>= (count events) expected-count) events
          (> (System/currentTimeMillis) deadline) events
          :else (do (Thread/sleep 200) (recur)))))))

(defn node-reachable? [port]
  (try (node-status port) true
       (catch Exception _ false)))

;; -------------------------------- ;;
;; Reporting                        ;;
;; -------------------------------- ;;

(defn pass [msg]
  (swap! results update :pass inc)
  (println (str "  ✓ " msg)))

(defn fail [msg]
  (swap! results update :fail inc)
  (println (str "  ✗ FAIL: " msg)))

(defn info [msg] (println (str "  → " msg)))
(defn header [msg] (println (str "\n== " msg " ==")))

(defn check [desc pred]
  (if pred (pass desc) (fail desc))
  pred)

;; -------------------------------- ;;
;; Multi-node helpers               ;;
;; -------------------------------- ;;

(defn all-statuses []
  (mapv (fn [p]
          (try (assoc (node-status p) :port p :reachable true)
               (catch Exception _ {:port p :reachable false})))
        all-ports))

(defn reachable-statuses [] (filter :reachable (all-statuses)))

(defn total-running []
  (reduce + (map #(or (:running %) 0) (reachable-statuses))))

(defn find-tenant-owned-by [port owner-port]
  (let [leases (lease-details port)
        owner-id (:node-id (node-status owner-port))]
    (->> leases (filter #(= owner-id (:owner %))) first :tenant)))

(defn find-tenant-not-owned-by [port excluded-port]
  (let [leases (lease-details port)
        excluded-id (:node-id (node-status excluded-port))]
    (->> leases (filter #(not= excluded-id (:owner %))) first :tenant)))

;; -------------------------------- ;;
;; Docker lifecycle                 ;;
;; -------------------------------- ;;

(defn start-cluster! []
  (info (str "Starting " n-nodes "-node cluster..."))
  (compose "down" "-v")
  (compose "build")
  ;; Staggered start to avoid schema creation race
  (compose "up" "-d" "postgres")
  (Thread/sleep 5000)
  (compose "up" "-d" "node-a")
  (wait-for-port primary-port 60000)
  (Thread/sleep 3000)
  (compose "up" "-d")
  (info "Waiting for all nodes...")
  (let [ok (every? true? (map #(wait-for-port % 90000) all-ports))]
    (when-not ok (fail "Not all nodes started"))
    (Thread/sleep 12000)
    (doseq [p all-ports] (setup-node! p))
    ok))

(defn restart-victim! []
  (info (str "Restarting " victim-service " container..."))
  (compose "restart" victim-service)
  (wait-for-port victim-port 60000)
  (Thread/sleep 8000)
  (setup-node! victim-port))

(defn kill-victim! []
  (info (str "Hard killing " victim-container "..."))
  (docker "kill" victim-container))

(defn stop-cluster! []
  (info "Stopping cluster...")
  (compose "down" "-v"))

;; -------------------------------- ;;
;; Scenarios                        ;;
;; -------------------------------- ;;

(defn scenario-1 []
  (header "Scenario 1: Basic work distribution")
  (let [statuses (reachable-statuses)]
    (doseq [s statuses]
      (info (str "Port " (:port s) ": node " (:node-id s))))
    (check (str "All " n-nodes " nodes active")
           (every? #(= n-nodes (:active-nodes %)) statuses))
    (info (str "Creating " n-tenants " tenants..."))
    (let [tids (create-tenants! primary-port n-tenants)]
      (reset! tenant-ids tids)
      (info "Waiting for assignment...")
      (Thread/sleep 8000)
      (let [s (node-status primary-port)]
        (check (str n-tenants " leases assigned (got " (:leases s) ")")
               (= n-tenants (:leases s))))
      (let [tr (total-running)]
        (check (str "Total running = " n-tenants " (got " tr ")")
               (= n-tenants tr)))
      (check "All nodes running processors"
             (every? #(pos? (:running %)) (reachable-statuses))))))

(defn scenario-2 []
  (header "Scenario 2: Event processing with correct routing")
  (let [t1 (first @tenant-ids)]
    (info (str "Incrementing tenant " t1 "..."))
    (increment! primary-port t1)
    (Thread/sleep 3000)
    (let [c (processed-count primary-port t1)]
      (check (str "Tenant processed " c " events (expected >= 2)") (>= c 2)))))

(defn scenario-3 []
  (header "Scenario 3: Cross-instance event delivery")
  (let [non-primary-tenant (find-tenant-not-owned-by primary-port primary-port)]
    (if non-primary-tenant
      (let [before (processed-count primary-port non-primary-tenant)]
        (info (str "Tenant " non-primary-tenant " owned by non-primary, processed=" before))
        (info "Appending event via primary node...")
        (increment! primary-port non-primary-tenant)
        (Thread/sleep 5000)
        (let [after (processed-count primary-port non-primary-tenant)]
          (info (str "Processed after: " after))
          (check "Cross-instance event processed" (> after before))))
      (fail "No tenants owned by non-primary nodes"))))

(defn scenario-3b []
  (header "Scenario 3b: Event tailer publishes shared-store events to local pubsub")
  (let [tenant-id (first @tenant-ids)
        probe-port (second all-ports)
        append-port primary-port]
    (try
      (info (str "Appending baseline event before probe for tenant " tenant-id "..."))
      (increment! append-port tenant-id)
      (Thread/sleep 1000)
      (info (str "Starting tail probe on port " probe-port "..."))
      (start-tail-probe! probe-port tenant-id)
      (Thread/sleep 1000)
      (check "Tail probe does not replay pre-existing event"
             (empty? (tail-probe-summary probe-port)))

      (info (str "Appending new event through port " append-port "..."))
      (increment! append-port tenant-id)
      (let [events (wait-for-tail-probe-count probe-port 1 5000)
            event (first events)]
        (info (str "Tail probe events: " (pr-str events)))
        (check "Tail probe received exactly one new event"
               (= 1 (count events)))
        (check "Tail probe event has expected type"
               (= :test/counter-incremented (:event-type event)))
        (check "Tail probe event carries tenant id"
               (= tenant-id (:tenant-id event))))

      (info "Adding overlapping tailer interest on same node...")
      (start-tail-probe! probe-port tenant-id)
      (reset-tail-probe-events! probe-port)
      (increment! append-port tenant-id)
      (let [events (wait-for-tail-probe-count probe-port 1 5000)]
        (info (str "Tail probe events after overlapping interest: " (pr-str events)))
        (check "Overlapping tailer interest produces one local pubsub event"
               (= 1 (count events))))
      (finally
        (stop-tail-probe! probe-port)))))

(defn scenario-4 []
  (header "Scenario 4: Graceful failover")
  (let [before-running (total-running)]
    (info (str "Before: total running " before-running))
    (info (str "Stopping " victim-service " control plane gracefully..."))
    (eval-on victim-port
      "(ai.obney.grain.control-plane.interface/stop (:control-plane @app/app))")
    (info "Waiting for reassignment (12s)...")
    (Thread/sleep 12000)
    (let [s (node-status primary-port)
          tr (total-running)]
      (check (str "All " n-tenants " leases assigned (got " (:leases s) ")")
             (= n-tenants (:leases s)))
      (check (str "Total running = " n-tenants " (got " tr ")")
             (= n-tenants tr)))))

(defn scenario-5 []
  (header "Scenario 5: Hard failover (docker kill)")
  (restart-victim!)
  (Thread/sleep 4000)
  (let [before (node-status primary-port)]
    (info (str "Before kill: primary running " (:running before) ", leases=" (:leases before))))
  (kill-victim!)
  (info "Waiting for staleness detection (12s)...")
  (Thread/sleep 12000)
  (let [s (node-status primary-port)
        expected-active (dec n-nodes)]
    (check (str "Primary sees " expected-active " active (got " (:active-nodes s) ")")
           (= expected-active (:active-nodes s)))
    (check (str "All " n-tenants " leases assigned (got " (:leases s) ")")
           (= n-tenants (:leases s)))
    (let [tr (total-running)]
      (check (str "Total running = " n-tenants " (got " tr ")")
             (= n-tenants tr)))))

(defn scenario-6 []
  (header "Scenario 6: Scale up")
  (let [before (total-running)]
    (info (str "Before: total running " before " (victim down)"))
    (check (str "All " n-tenants " leases before scale-up")
           (= n-tenants (:leases (node-status primary-port)))))
  (restart-victim!)
  (Thread/sleep 6000)
  (let [s (node-status primary-port)
        tr (total-running)]
    (check (str "All " n-nodes " nodes active (got " (:active-nodes s) ")")
           (= n-nodes (:active-nodes s)))
    (check (str "Total running = " n-tenants " (got " tr ")")
           (= n-tenants tr))
    (check "Victim running processors"
           (pos? (:running (node-status victim-port))))))

(defn scenario-7 []
  (header "Scenario 7: Scale down to fewer nodes")
  (info (str "Stopping " victim-service " gracefully..."))
  (eval-on victim-port
    "(ai.obney.grain.control-plane.interface/stop (:control-plane @app/app))")
  (Thread/sleep 12000)
  (let [s (node-status primary-port)
        expected-active (dec n-nodes)]
    (check (str expected-active " active nodes (got " (:active-nodes s) ")")
           (= expected-active (:active-nodes s)))
    (check (str "All " n-tenants " leases (got " (:leases s) ")")
           (= n-tenants (:leases s)))
    (let [tr (total-running)]
      (check (str "Total running = " n-tenants " (got " tr ")")
             (= n-tenants tr)))))

(defn scenario-8 []
  (header "Scenario 8: Postgres restart")
  (restart-victim!)
  (Thread/sleep 4000)
  (info "Restarting Postgres container...")
  (compose "restart" "postgres")
  (info "Waiting for recovery (25s)...")
  (Thread/sleep 25000)
  (let [reachable (count (filter :reachable (all-statuses)))]
    (check (str "At least " (dec n-nodes) " nodes reachable (got " reachable ")")
           (>= reachable (dec n-nodes)))
    (let [s (node-status primary-port)]
      (check (str "Leases still " n-tenants " (got " (:leases s) ")")
             (= n-tenants (:leases s))))))

(defn scenario-9 []
  (header "Scenario 9: Network partition (victim loses Postgres)")
  (restart-victim!)
  (Thread/sleep 4000)
  (info (str "Disconnecting " victim-container " from network..."))
  (docker "network" "disconnect" "grain_default" victim-container)
  (info "Waiting for staleness detection (12s)...")
  (Thread/sleep 12000)
  (let [s (node-status primary-port)]
    (check (str "Primary sees " (dec n-nodes) " active during partition")
           (= (dec n-nodes) (:active-nodes s)))
    (let [tr (total-running)]
      (check (str "Total running = " n-tenants " during partition (got " tr ")")
             (= n-tenants tr))))
  (info (str "Reconnecting " victim-container "..."))
  (docker "network" "connect" "grain_default" victim-container)
  (info "Waiting for recovery (15s)...")
  (Thread/sleep 15000)
  (let [s (node-status primary-port)]
    (check (str "All " n-nodes " nodes active after reconnect (got " (:active-nodes s) ")")
           (= n-nodes (:active-nodes s)))))

(defn scenario-10 []
  (header "Scenario 10: Rapid start/stop cycling")
  (restart-victim!)
  (Thread/sleep 4000)
  (info "Cycling victim 3 times...")
  (dotimes [i 3]
    (info (str "Cycle " (inc i) "/3: killing..."))
    (kill-victim!)
    (Thread/sleep 8000)
    (info (str "Cycle " (inc i) "/3: restarting..."))
    (restart-victim!)
    (Thread/sleep 6000))
  (let [s (node-status primary-port)
        tr (total-running)]
    (check (str "All " n-nodes " active after cycling (got " (:active-nodes s) ")")
           (= n-nodes (:active-nodes s)))
    (check (str n-tenants " leases after cycling (got " (:leases s) ")")
           (= n-tenants (:leases s)))
    (check (str "Total running = " n-tenants " (got " tr ")")
           (= n-tenants tr))))

(defn scenario-11 []
  (header "Scenario 11: High event throughput during failover")
  (let [t1 (first @tenant-ids)
        before (processed-count primary-port t1)]
    (info (str "Tenant " t1 " has " before " processed events"))
    (info "Appending 20 events rapidly...")
    (dotimes [_ 20]
      (increment! primary-port t1))
    (info "Killing victim during event storm...")
    (kill-victim!)
    (info "Waiting for failover + catch-up (15s)...")
    (Thread/sleep 15000)
    (let [after (processed-count primary-port t1)]
      (info (str "Processed events after: " after))
      (check "All events processed" (> after before))
      (let [increments (increment-count primary-port t1)]
        (info (str "Increments=" increments " processed=" after))
        (check "Every increment processed exactly once" (= increments after))))))

(defn scenario-12 []
  (header "Scenario 12: Stale L1 cache after lease transfer")
  (restart-victim!)
  (Thread/sleep 6000)
  ;; Find a tenant on primary, kill primary, verify victim processes it
  (let [primary-tenant (find-tenant-owned-by primary-port primary-port)]
    (if primary-tenant
      (let [before (processed-count primary-port primary-tenant)]
        (info (str "Tenant " primary-tenant " owned by primary, processed=" before))
        (increment! primary-port primary-tenant)
        (Thread/sleep 2000)
        (info "Killing primary to force lease transfer...")
        (docker "kill" "grain-node-a-1")
        (Thread/sleep 12000)
        ;; Query from victim instead
        (let [after (processed-count victim-port primary-tenant)]
          (info (str "Processed after transfer: " after))
          (check "Events processed after lease transfer" (> after before)))
        (info "Restarting primary...")
        (compose "restart" "node-a")
        (wait-for-port primary-port 60000)
        (Thread/sleep 8000)
        (setup-node! primary-port))
      (fail "No tenants owned by primary"))))

(defn scenario-13 []
  (header "Scenario 13: In-progress work during node crash")
  (restart-victim!)
  (Thread/sleep 4000)
  ;; Reset effect tracking on the primary node (where catch-up will run after failover)
  (eval-on primary-port "(app/reset-slow-work-tracking!)")
  (let [victim-tenant (find-tenant-owned-by primary-port victim-port)]
    (if victim-tenant
      (do
        (info (str "Tenant " victim-tenant " owned by victim"))
        (info "Submitting 3 slow-work events...")
        (eval-on primary-port
          (format "(dotimes [_ 3] (app/submit-slow-work! @app/app (java.util.UUID/fromString \"%s\")))"
                  victim-tenant))
        (info "Waiting 1s for processing to begin...")
        (Thread/sleep 1000)
        (info "Killing victim mid-processing...")
        (kill-victim!)
        (info "Waiting for failover + catch-up (20s)...")
        (Thread/sleep 20000)
        (let [diag (eval-read primary-port
                     (format "(app/diagnose-slow-work @app/app (java.util.UUID/fromString \"%s\"))"
                             victim-tenant))]
          (info (str "Diagnosis: " (pr-str diag)))
          (check (str "All slow work completed (" (:completed diag) "/3)")
                 (= 3 (:completed diag)))
          (check (str "No duplicate effect executions (" (:duplicate-effects diag) " duplicates)")
                 (= 0 (:duplicate-effects diag)))))
      (fail "No tenants owned by victim"))))

(defn scenario-14 []
  (header "Scenario 14: defperiodic CAS deduplication across nodes")
  ;; The test app has a defperiodic (:test/scheduled-trigger) that runs every 3s
  ;; with CAS dedup. All 3 nodes run it. A separate defprocessor handles it.
  (restart-victim!)
  (Thread/sleep 10000)
  ;; Record baseline trigger count per tenant
  (let [tids @tenant-ids
        before (eval-read primary-port
                 (format "(into {} (map (fn [tid-str]
                                          [tid-str (:triggers (app/scheduled-trigger-summary @app/app
                                                     (java.util.UUID/fromString tid-str)))])
                                        %s))"
                         (pr-str tids)))]
    (info (str "Trigger baseline: " (pr-str (vals before))))
    ;; Wait for ~3 periodic cycles (3s interval)
    (info "Waiting 10s for new periodic triggers...")
    (Thread/sleep 10000)
    ;; Get new counts
    (let [after (eval-read primary-port
                  (format "(into {} (map (fn [tid-str]
                                           [tid-str (:triggers (app/scheduled-trigger-summary @app/app
                                                      (java.util.UUID/fromString tid-str)))])
                                         %s))"
                          (pr-str tids)))
          new-per-tenant (map (fn [tid] (- (get after tid 0) (get before tid 0))) tids)
          total-new (reduce + new-per-tenant)
          duplicate-periods (eval-read primary-port
                              (format
                                "(into {}
                                   (map (fn [tid-str]
                                          (let [events (app/all-events @app/app
                                                         (java.util.UUID/fromString tid-str))
                                                periods (map :period
                                                          (filter #(= :test/scheduled-trigger
                                                                      (:event/type %%))
                                                                  events))]
                                            [tid-str (- (count periods)
                                                        (count (set periods)))]))
                                        %s))"
                                (pr-str tids)))]
      (info (str "New triggers per tenant: " (pr-str new-per-tenant)))
      (info (str "Total new: " total-new))
      (check "New triggers created" (pos? total-new))
      ;; Directly check the CAS invariant. Count comparisons are sensitive to
      ;; events landing between the per-tenant baseline/final reads.
      (check "CAS dedup working (no duplicate tenant/period triggers)"
             (every? zero? (vals duplicate-periods))))))

(defn scenario-15 []
  (header "Scenario 15: Blocking handlers don't starve other tenants")
  ;; Ensure all nodes are up
  (restart-victim!)
  (Thread/sleep 6000)
  ;; Submit slow-work to 3 tenants (handler sleeps 2s each)
  ;; and regular increments to the other 3
  (let [tids @tenant-ids
        slow-tids (take 3 tids)
        fast-tids (drop 3 tids)
        ;; Capture baseline completed counts before submitting new work
        baseline (eval-read primary-port
                   (format "(reduce + (map (fn [tid-str]
                                             (:completed (app/diagnose-slow-work @app/app
                                                           (java.util.UUID/fromString tid-str))))
                                           %s))"
                           (pr-str (vec slow-tids))))]
    (info (str "Submitting slow-work to " (count slow-tids) " tenants (2s sleep each)..."))
    (doseq [tid slow-tids]
      (eval-on primary-port
        (format "(app/submit-slow-work! @app/app (java.util.UUID/fromString \"%s\"))" tid)))
    (info (str "Submitting fast increments to " (count fast-tids) " tenants..."))
    (doseq [tid fast-tids]
      (increment! primary-port tid))
    ;; Wait 1.5s — fast tenants should be done, slow ones still blocking
    (Thread/sleep 1500)
    (let [fast-done (reduce + (map #(processed-count primary-port %) fast-tids))]
      (info (str "Fast tenants processed after 1.5s: " fast-done))
      (check "Fast tenants processed while slow ones block"
             (pos? fast-done)))
    ;; Wait for slow tenants to finish
    (Thread/sleep 5000)
    (let [slow-done (eval-read primary-port
                      (format "(reduce + (map (fn [tid-str]
                                                (:completed (app/diagnose-slow-work @app/app
                                                              (java.util.UUID/fromString tid-str))))
                                              %s))"
                              (pr-str (vec slow-tids))))
          new-completions (- slow-done (or baseline 0))]
      (info (str "Slow tenants completed after total wait: " new-completions " new (total " slow-done ")"))
      (check (str "All slow work eventually completed (" new-completions "/3)")
             (= 3 new-completions)))))

(defn scenario-16 []
  (header "Scenario 16: Tenant routing decisions across nodes")
  ;; Ensure all nodes are up
  (restart-victim!)
  (Thread/sleep 6000)
  ;; For each tenant, ask every node for its routing decision
  (let [tids @tenant-ids
        all-decisions
        (doall
          (for [tid tids]
            {:tenant tid
             :decisions
             (doall
               (for [port all-ports]
                 (eval-read port
                   (format "(let [d (app/route-for-tenant-check @app/app
                                      (java.util.UUID/fromString \"%s\"))]
                              {:port %d
                               :decision (:route/decision d)
                               :reason (:route/reason d)
                               :owner (when (:route/owner d) (str (:route/owner d)))
                               :address (:route/address d)})"
                           tid port))))}))]
    ;; Check: for each tenant, exactly one node says :local with :owner
    (doseq [{:keys [tenant decisions]} all-decisions]
      (let [local-owners (filter #(and (= :local (:decision %))
                                       (= :owner (:reason %)))
                                 decisions)
            remotes (filter #(= :remote (:decision %)) decisions)]
        (check (str "Tenant " (subs tenant 0 8) ": exactly 1 local owner (got " (count local-owners) ")")
               (= 1 (count local-owners)))
        (check (str "Tenant " (subs tenant 0 8) ": " (count remotes) " remote decisions")
               (= (dec n-nodes) (count remotes)))))
    ;; Check: all remote decisions have address metadata
    (let [all-remotes (mapcat (fn [{:keys [decisions]}]
                                (filter #(= :remote (:decision %)) decisions))
                              all-decisions)]
      (check "All remote decisions include address"
             (every? #(some? (:address %)) all-remotes))))
  ;; Now kill victim and verify routing updates
  (kill-victim!)
  (info "Waiting for reassignment (12s)...")
  (Thread/sleep 12000)
  (let [survivor-ports (remove #(= victim-port %) all-ports)
        tids @tenant-ids]
    ;; All tenants should now be :local on one of the survivors
    (doseq [tid tids]
      (let [decisions (doall
                        (for [port survivor-ports]
                          (eval-read port
                            (format "(let [d (app/route-for-tenant-check @app/app
                                              (java.util.UUID/fromString \"%s\"))]
                                      {:port %d :decision (:route/decision d) :reason (:route/reason d)})"
                                    tid port))))
            local-owners (filter #(and (= :local (:decision %))
                                       (= :owner (:reason %)))
                                 decisions)]
        (check (str "Post-failover tenant " (subs tid 0 8) ": has local owner among survivors")
               (= 1 (count local-owners)))))))

(defn scenario-17 []
  (header "Scenario 17: Checkpoint gap uses final persisted IDs")
  (restart-victim!)
  (Thread/sleep 6000)
  ;; A fresh tenant keeps every storage/reference assertion specific to the
  ;; two events in this scenario. B's append also registers the tenant.
  (let [tenant-id (str (java.util.UUID/randomUUID))]
    (reset-tail-probe-events! primary-port)
    (start-tail-probe! primary-port tenant-id
                       #{:test/counter-incremented
                         :test/counter-processed
                         :grain/todo-processor-checkpoint})
    (let [result (eval-read primary-port
                   (format "(let [r (app/append-checkpoint-gap!
                                      @app/app (java.util.UUID/fromString \"%s\") 15000)]
                              (update-vals r str))" tenant-id)
                   30000)
          final-a (:final-a-id result)
          final-b (:final-b-id result)
          deadline (+ (System/currentTimeMillis) 15000)
          diagnostic (loop []
                       (let [d (eval-read primary-port
                                 (format "(app/diagnose-tenant @app/app
                                            (java.util.UUID/fromString \"%s\"))" tenant-id))]
                         (if (or (and (>= (:processed d) 2)
                                      (zero? (:missing-count d))
                                      (zero? (:unexpected-count d))
                                      (zero? (:uncheckpointed-count d)))
                                 (>= (System/currentTimeMillis) deadline))
                           d
                           (do (Thread/sleep 100) (recur)))))
          stored (eval-read primary-port
                   (format "(->> (app/all-events @app/app
                                   (java.util.UUID/fromString \"%s\"))
                                  (filter #(contains? #{:test/counter-incremented
                                                        :test/counter-processed
                                                        :grain/todo-processor-checkpoint}
                                                      (:event/type %%)))
                                  (mapv (fn [e] {:type (:event/type e)
                                                 :id (str (:event/id e))
                                                 :timestamp (str (:event/timestamp e))
                                                 :triggered-by (some-> (:triggered-by e) str)
                                                 :processed-event-id (some-> (:processed-by/event-id e) str)})))"
                           tenant-id))
          observed (wait-for-tail-probe-count primary-port 6 15000)
          increment-ids (set (map :id (filter #(= :test/counter-incremented (:type %)) stored)))
          stored-increment-times (into {} (map (juxt :id :timestamp)
                                                (filter #(= :test/counter-incremented (:type %)) stored)))
          processor-refs (set (keep :processed-event-id stored))
          relevant-ids #{final-a final-b}
          checkpoint-refs (->> stored
                               (keep :triggered-by)
                               (filter relevant-ids)
                               set)
          pubsub-increment-ids (set (keep :event-id
                                          (filter #(= :test/counter-incremented (:event-type %)) observed)))
          pubsub-increment-times (into {} (map (juxt :event-id :event-timestamp)
                                                (filter #(= :test/counter-incremented (:event-type %)) observed)))
          returned-increment-times {final-a (:final-a-timestamp result)
                                    final-b (:final-b-timestamp result)}]
      (info (str "Final IDs: B=" final-b ", A=" final-a))
      (check "A receives a final ID greater than B" (pos? (compare final-a final-b)))
      (check "Storage contains both final persisted IDs" (= #{final-a final-b} increment-ids))
      (check "Pubsub exposes the final persisted IDs" (= #{final-a final-b} pubsub-increment-ids))
      (check "Storage and pubsub expose store-assigned timestamps"
             (= returned-increment-times stored-increment-times pubsub-increment-times))
      (check "Processor output references only final IDs" (= #{final-a final-b} processor-refs))
      (check "Checkpoints reference only final IDs" (= #{final-a final-b} checkpoint-refs))
      (check "Tenant diagnostics report no gaps or anomalies"
             (and (zero? (:missing-count diagnostic))
                  (zero? (:unexpected-count diagnostic))
                  (empty? (:duplicate-processed diagnostic))
                  (zero? (:uncheckpointed-count diagnostic))))
      (stop-tail-probe! primary-port))))

(defn scenario-18 []
  (header "Scenario 18: Live bookkeeping retention preserves operation")
  (let [tenant-id (first @tenant-ids)
        processed-before (processed-count primary-port tenant-id)
        result (eval-read primary-port
                 (format "(app/exercise-retention!
                            @app/app (java.util.UUID/fromString \"%s\"))"
                         tenant-id)
                 30000)]
    (doseq [[event-type {:keys [before estimated deleted after receipt?]}] result]
      (info (str event-type ": " (:count before) " -> " (:count after)
                 ", deleted " deleted))
      (check (str event-type " had multiple live bookkeeping records")
             (> (:count before) (count (:keys before))))
      (check (str event-type " estimate matched the applied deletion")
             (= estimated deleted))
      (check (str event-type " emitted a durable compaction receipt") receipt?)
      (check (str event-type " deleted exactly the non-latest records")
             (= deleted (- (:count before) (:count after))))
      (check (str event-type " retained exactly one record per policy key")
             (and (= (:keys before) (:keys after))
                  (= (:count after) (count (:keys after))))))

    ;; The todo processor must continue from its preserved newest checkpoint.
    (increment! primary-port tenant-id)
    (let [deadline (+ (System/currentTimeMillis) 15000)
          processed-after (loop []
                            (let [n (processed-count primary-port tenant-id)]
                              (if (or (> n processed-before)
                                      (>= (System/currentTimeMillis) deadline))
                                n
                                (do (Thread/sleep 100) (recur)))))]
      (check "Processor handles new work after checkpoint compaction"
             (= (inc processed-before) processed-after)))))

;; -------------------------------- ;;
;; Read model scenarios             ;;
;; -------------------------------- ;;

(defn- check-read-model-result! [result]
  (when (check "Read-model scenario returned assertions"
               (and (map? (:checks result)) (seq (:checks result))))
    (doseq [[description passed?] (:checks result)]
      (check description (true? passed?)))))

(defn- read-model-scenario! [operation]
  (let [result (eval-read primary-port
                 (format "(do
                            (require '[ai.obney.grain.control-plane-test-base.read-model-scenarios :as rms])
                            (rms/%s (:event-store @app/app)))" operation)
                 180000)]
    (check-read-model-result! result)))

(defn scenario-19 []
  (header "Scenario 19: Read model cold build, warm reads, and L2 catch-up")
  (read-model-scenario! "lifecycle"))

(defn scenario-20 []
  (header "Scenario 20: Concurrent segmented projections and LMDB snapshot race")
  (read-model-scenario! "segmented"))

(defn- tenant-cache-call [port operation & args]
  (let [result (eval-read port
                 (str "(do (require '[ai.obney.grain.control-plane-test-base.tenant-cache-scenarios :as tc]) "
                      "(tc/" operation " @app/app " (str/join " " (map pr-str args)) "))")
                 90000)]
    (or result (throw (ex-info "Tenant cache scenario returned no result" {:operation operation :port port})))))

(defn scenario-21 []
  (header "Scenario 21: Tenant writer isolation and consistent cross-tenant reads")
  (check-read-model-result! (tenant-cache-call primary-port "concurrency"))
  (check-read-model-result! (tenant-cache-call primary-port "external-commits")))

(defn scenario-22 []
  (header "Scenario 22: Linux descriptor use for both cache layouts")
  (check-read-model-result! (tenant-cache-call primary-port "descriptors")))

(defn- await-lease [description lookup]
  (let [deadline (+ (System/nanoTime) (* 30 1000000000))]
    (loop []
      (or (lookup (lease-details primary-port))
          (if (< (System/nanoTime) deadline)
            (do (Thread/sleep 250) (recur))
            (throw (ex-info description {})))))))

(defn scenario-23 []
  (header "Scenario 23: Tenant lease handoff and recovery after process replacement")
  (when (< (count (lease-details primary-port)) n-nodes)
    (create-tenants! primary-port n-tenants))
  (let [victim-id (:node-id (node-status victim-port))
        survivors (into {} (for [port (butlast all-ports)] [(:node-id (node-status port)) port]))
        ;; Use an account unique to this scenario so either tenant can already have history.
        tenants (await-lease "Expected tenants on both the victim and a surviving node"
                  (fn [leases]
                    (let [a (some #(when (= victim-id (:owner %)) (:tenant %)) leases)
                          b (some #(when (survivors (:owner %)) (:tenant %)) leases)]
                      (when (and a b) (mapv parse-uuid [a b])))))]
    (tenant-cache-call primary-port "post-batch" tenants 1)
    (let [{:keys [directory balances]} (tenant-cache-call victim-port "checkpoint" tenants)]
      (check "Victim node built both tenant checkpoints before restart" (= [1 10] balances))
      (when (check "Victim node stopped" (zero? (:exit (compose "stop" victim-service))))
        (try
          (let [owner-port (await-lease "Tenant lease did not move to a surviving node"
                             (fn [leases]
                               (some #(when (= (str (first tenants)) (:tenant %))
                                        (survivors (:owner %))) leases)))]
            (tenant-cache-call owner-port "post-batch" tenants 2)
            (check "New lease owner serves both balances while the former owner is offline"
                   (= [3 30] (:balances (tenant-cache-call owner-port "checkpoint" tenants)))))
          (finally (restart-victim!)))
        (check-read-model-result! (tenant-cache-call victim-port "recovery" tenants directory))))))

;; -------------------------------- ;;
;; Main runner                      ;;

(defn run-all [& [read-models-only?]]
  (println "\n╔══════════════════════════════════════════╗")
  (println (str "║  Grain Control Plane Live Test Suite     ║"))
  (println (str "║  " n-nodes " nodes, " n-tenants " tenants                       ║"))
  (println "╚══════════════════════════════════════════╝")

  (when-not (start-cluster!)
    (println "\nFailed to start cluster. Aborting.")
    (stop-cluster!)
    (System/exit 1))

  (try
    (when-not read-models-only?
      (scenario-1)
      (scenario-2)
      (scenario-3)
      (scenario-3b)
      (scenario-4)
      (scenario-5)
      (scenario-6)
      (scenario-7)
      (scenario-8)
      (scenario-9)
      (scenario-10)
      (scenario-11)
      (scenario-12)
      (scenario-13)
      (scenario-14)
      (scenario-15)
      (scenario-16)
      (scenario-17)
      (scenario-18))
    (scenario-19)
    (scenario-20)
    (scenario-21)
    (scenario-22)
    (scenario-23)

    (catch Throwable t
      (swap! results update :error inc)
      (println (str "\n  !! Unexpected error: " (.getMessage t)))
      (.printStackTrace t)))

  (let [{:keys [pass fail error]} @results
        total (+ pass fail error)]
    (println "\n╔══════════════════════════════════════════╗")
    (println (format "║  Results: %d passed, %d failed, %d errors  " pass fail error))
    (println (format "║  Total:   %d checks                        " total))
    (println "╚══════════════════════════════════════════╝"))

  (stop-cluster!)
  (let [{:keys [fail error]} @results]
    (System/exit (if (and (zero? fail) (zero? error)) 0 1))))

;; Entry point
(let [cmd (first *command-line-args*)]
  (case cmd
    "read-models" (run-all true)
    "check-status" (do (doseq [p all-ports] (setup-node! p))
                       (header "Status check")
                       (doseq [s (all-statuses)]
                         (info (str "Port " (:port s) ": " (pr-str (dissoc s :port))))))
    (run-all)))
