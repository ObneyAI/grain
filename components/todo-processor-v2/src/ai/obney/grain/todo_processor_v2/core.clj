(ns ai.obney.grain.todo-processor-v2.core
  (:require [ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
            [cognitect.anomalies :as anom]
            [com.brunobonacci.mulog :as u]
            [ai.obney.grain.event-store-v3.interface.schemas]
            [ai.obney.grain.event-store-v3.interface :as event-store]
            [ai.obney.grain.pubsub.interface :as pubsub]
            [ai.obney.grain.anomalies.interface :refer [anomaly?]]
            [integrant.core :as ig]
            [clojure.core.async :as async]
            [ai.obney.grain.core-async-thread-pool.interface :as thread-pool]
            [clj-uuid :as uuid])
  (:import [java.util.concurrent ConcurrentHashMap Executors Semaphore ThreadPoolExecutor TimeUnit]))

;; ------------------- ;;
;; Processor Registry  ;;
;; ------------------- ;;

(def processor-registry*
  "Global registry of todo processors. Maps processor-name keyword to config map."
  (atom {}))


(defn register-processor!
  "Register a processor so the control plane can discover it.
   Two arities:
     (register-processor! name handler-fn opts)  — used by defprocessor macro
     (register-processor! name config)           — legacy, config has :handler-fn + :topics"
  ([processor-name handler-fn opts]
   (swap! processor-registry* assoc processor-name (merge {:handler-fn handler-fn} opts)))
  ([processor-name config]
   (swap! processor-registry* assoc processor-name config)))

;; ------------------- ;;
;; Checkpoint Support  ;;
;; ------------------- ;;

(defn processor-name->uuid
  "Derives a stable UUID v5 from a processor-name keyword.
   Used to create valid event store tags (which require UUID entity-ids)."
  [processor-name]
  (uuid/v5 uuid/+namespace-url+ (str processor-name)))

(defn- todo-dimensions [processor-name outcome & [failure-class]]
  (cond-> {:outcome outcome}
    (keyword? processor-name)
    (assoc :service (or (namespace processor-name) "unqualified")
           :processor (str processor-name))
    failure-class (assoc :failure-class failure-class)))

(defn- emit-todo-counter! [metric-name processor-name outcome & [failure-class]]
  (u/log :metric/metric
         :metric/name metric-name
         :metric/value 1
         :metric/resolution :low
         :metric/dimensions (todo-dimensions processor-name outcome failure-class)))

(defn- emit-todo-duration! [processor-name outcome started-at]
  (u/log :metric/metric
         :metric/name "TodoDuration"
         :mulog/duration (- (System/nanoTime) started-at)
         :metric/resolution :high
         :metric/dimensions (todo-dimensions processor-name outcome)))

(defn- make-checkpoint-event
  ([processor-name triggering-event-id]
   (make-checkpoint-event processor-name triggering-event-id nil))
  ([processor-name triggering-event-id extra-body]
   (let [proc-uuid (processor-name->uuid processor-name)]
     (event-store/->event
      {:type :grain/todo-processor-checkpoint
       :tags #{[:processor proc-uuid]}
       :body (cond-> {:processor/name processor-name
                      :triggered-by triggering-event-id}
               extra-body (merge extra-body))}))))

(defn- read-newest
  [event-store query]
  (let [events (event-store/read event-store (assoc query :reverse? true :limit 1))]
    (if (anomaly? events)
      events
      (reduce (fn [_ event] (reduced event)) nil events))))

(defn- initialization-result
  [checkpoint processor-name start-after]
  (cond
    (anomaly? checkpoint) checkpoint
    (and (= :initial (:checkpoint/kind checkpoint))
         (= processor-name (:processor/name checkpoint))
         (= start-after (:triggered-by checkpoint)))
    {:processor/name processor-name
     :triggered-by start-after
     :checkpoint/status :already-initialized}
    :else
    {::anom/category ::anom/conflict
     ::anom/message "Processor checkpoint already exists or changed during initialization."
     :processor/name processor-name}))

(defn initialize-checkpoint!
  [event-store tenant-id processor-name start-after]
  (if-not (and (uuid? tenant-id)
               (keyword? processor-name)
               (uuid? start-after)
               (= 7 (uuid/get-version start-after)))
    {::anom/category ::anom/incorrect
     ::anom/message "Expected a UUID tenant, keyword processor name and UUIDv7 start-after."}
    (let [query {:tenant-id tenant-id
                 :types #{:grain/todo-processor-checkpoint}
                 :tags #{[:processor (processor-name->uuid processor-name)]}}
          existing (read-newest event-store query)]
      (if (some? existing)
        (initialization-result existing processor-name start-after)
        (let [boundary (read-newest event-store {:tenant-id tenant-id :as-of start-after})]
          (cond
            (anomaly? boundary) boundary
            (not= start-after (:event/id boundary))
            {::anom/category ::anom/incorrect
             ::anom/message "start-after must identify a retained committed event in this tenant."}
            :else
            (let [result (event-store/append
                          event-store
                          {:tenant-id tenant-id
                           :events [(make-checkpoint-event processor-name start-after
                                                           {:checkpoint/kind :initial})]
                           :cas (assoc (dissoc query :tenant-id)
                                       :reverse? true
                                       :limit 1
                                       :predicate-fn
                                       (fn [events]
                                         (not (reduce (fn [_ _] (reduced true)) false events))))})]
              (cond
                (= ::anom/conflict (::anom/category result))
                (initialization-result (read-newest event-store query) processor-name start-after)
                (anomaly? result) result
                :else
                {:processor/name processor-name
                 :triggered-by start-after
                 :checkpoint/status :initialized}))))))))

(defn- checkpoint-at-or-after?
  [threshold-id checkpoint]
  (let [checkpoint-id (:triggered-by checkpoint)]
    (and checkpoint-id
         (not (uuid/< checkpoint-id threshold-id)))))

(defn- append-with-checkpoint
  "Appends events + checkpoint atomically with CAS to prevent duplicates."
  ([event-store tenant-id processor-name triggering-event-id events]
   (append-with-checkpoint event-store tenant-id processor-name triggering-event-id events {}))
  ([event-store tenant-id processor-name triggering-event-id events
    {:keys [conflict-threshold-id checkpoint-body]
     :or {conflict-threshold-id triggering-event-id}}]
   (let [proc-uuid (processor-name->uuid processor-name)
         checkpoint (make-checkpoint-event processor-name triggering-event-id checkpoint-body)
         all-events (conj (vec events) checkpoint)
         result (event-store/append event-store
                  {:tenant-id tenant-id
                   :events all-events
                   ;; A covering checkpoint is committed strictly after its
                   ;; source. Start at the first source, not the last, so a
                   ;; checkpoint covering only the prefix still conflicts.
                   :cas {:types #{:grain/todo-processor-checkpoint}
                         :tags  #{[:processor proc-uuid]}
                         :after conflict-threshold-id
                         :reverse? true
                         :limit 1
                         :predicate-fn
                         (fn [evts]
                           (not (reduce
                                 (fn [_ evt]
                                   (if (checkpoint-at-or-after? conflict-threshold-id evt)
                                     (reduced true)
                                     false))
                                 false
                                 evts)))}})]
     (when (anomaly? result)
       (if (= ::anom/conflict (::anom/category result))
         (do (u/log ::already-processed :processor-name processor-name
                    :triggered-by triggering-event-id
                    :conflict-threshold-id conflict-threshold-id)
             result)
         (do (u/log ::error-storing-events :anomaly result)
             (emit-todo-counter! "TodoCheckpointFailed" processor-name "failed"
                                 (name (::anom/category result)))
             (if (= ::anom/busy (::anom/category result))
               result
               {::anom/category ::anom/fault
                ::anom/message "Error storing events."})))))))

(defn- append-batch-with-checkpoint
  [event-store tenant-id processor-name from-event-id events result-events]
  (when (seq events)
    (append-with-checkpoint event-store tenant-id processor-name
                            (:event/id (last events))
                            result-events
                            {:conflict-threshold-id (:event/id (first events))
                             :checkpoint-body
                             (cond-> {:checkpoint/kind :batch-range}
                               from-event-id (assoc :checkpoint/from from-event-id))})))

;; ------------------- ;;
;; Event Processing    ;;
;; ------------------- ;;

(defn- make-effect-failure-event
  [processor-name triggering-event-id error-message]
  (let [proc-uuid (processor-name->uuid processor-name)]
    (event-store/->event
     {:type :grain/todo-processor-effect-failure
      :tags #{[:processor proc-uuid]}
      :body {:processor/name processor-name
             :triggered-by triggering-event-id
             :error/message error-message}})))

(declare get-last-processed-id)

(defn- already-checkpointed?
  "Returns true if this event has already been checkpointed by this processor+tenant.

   O(1) w.r.t. checkpoint count: compares the event against the processor's
   high-watermark (newest checkpoint's :triggered-by) rather than scanning the
   whole checkpoint history. Sound because checkpoints advance monotonically and
   gap-free, so any triggering-id at or below the watermark is already covered.
   On the effect path `flush-batch` runs first, so on first processing the
   watermark sits just below this event's id (not skipped) and at/above it on
   replay (skipped) — preserving at-least-once replay-guard semantics."
  [event-store tenant-id processor-name triggering-id]
  (when-let [last-id (get-last-processed-id event-store tenant-id processor-name)]
    (not (uuid/< last-id triggering-id))))

(defn- process-effect-after
  "At-least-once: run effect first, then append events + checkpoint.
   Skips the effect if a checkpoint already exists for this event (replay guard)."
  [{:keys [event-store tenant-id processor-name event]} result]
  (let [triggering-id (:event/id event)]
    (when-not (already-checkpointed? event-store tenant-id processor-name triggering-id)
      (let [effect-fn (:result/effect result)]
        (try
          (effect-fn)
          (append-with-checkpoint event-store tenant-id processor-name
                                  triggering-id (or (:result/on-success result) []))
          (catch Throwable effect-ex
            (u/log ::effect-failed :processor-name processor-name
                   :triggered-by triggering-id :exception effect-ex)
            (try
              (append-with-checkpoint event-store tenant-id processor-name
                                      triggering-id (or (:result/on-failure result) []))
              (catch Throwable failure-ex
                (u/log ::effect-failure-handler-failed :exception failure-ex)
                (let [failure-event (make-effect-failure-event
                                     processor-name triggering-id
                                     (str (ex-message effect-ex)))]
                  (append-with-checkpoint event-store tenant-id processor-name
                                          triggering-id [failure-event]))))))))))

(defn- process-effect-before
  "At-most-once: append events + checkpoint first, then run effect."
  [{:keys [event-store tenant-id processor-name event]} result]
  (let [triggering-id (:event/id event)
        append-result (append-with-checkpoint
                        event-store tenant-id processor-name
                        triggering-id (or (:result/on-success result) []))]
    (if (anomaly? append-result)
      append-result
      ((:result/effect result)))))

(defn- process-pure-result
  "Handles the pure (no side effect) path for a handler result."
  [{:keys [event-store tenant-id processor-name event]} result]
  (let [handler-cas (:result/cas result)
        events (:result/events result)]
    (cond
      handler-cas
      (let [event-store-result (event-store/append event-store
                                 (cond-> {:tenant-id tenant-id :events events}
                                   handler-cas (assoc :cas handler-cas)))]
        (when (anomaly? event-store-result)
          (u/log ::error-storing-events :anomaly event-store-result)
          (if (contains? #{::anom/conflict ::anom/busy} (::anom/category event-store-result))
            event-store-result
            {::anom/category ::anom/fault
             ::anom/message "Error storing events."})))

      processor-name
      (append-with-checkpoint event-store tenant-id processor-name
                              (:event/id event) (or events []))

      events
      (let [event-store-result (event-store/append event-store
                                 {:tenant-id tenant-id :events events})]
        (when (anomaly? event-store-result)
          (u/log ::error-storing-events :anomaly event-store-result)
          (if (= ::anom/busy (::anom/category event-store-result))
            event-store-result
            {::anom/category ::anom/fault
             ::anom/message "Error storing events."}))))))

(defn process-event
  [{:keys [handler-fn event event-store tenant-id lease-check-fn processor-name
           retry-on-error?] :as context}]
  ;; Lease-check guard: skip events for tenants this node doesn't own
  (if (and lease-check-fn
           (not (lease-check-fn tenant-id processor-name)))
    (do
      (u/log ::lease-check-skipped :tenant-id tenant-id :processor-name processor-name)
      (emit-todo-counter! "TodoLeaseCheckSkipped" processor-name "skipped"))
    (u/trace
     ::processing-event
     [:event event :metric/name "TodoProcessed" :metric/resolution :high]
     (let [started-at (System/nanoTime)]
       (try
         (let [result (or (handler-fn context)
                        {::anom/category ::anom/fault
                         ::anom/message  "Todo Processor returned nil: %s"})]
           (if (anomaly? result)
             (do
               (u/log ::anomaly-in-todo-processor :anomaly result)
               (emit-todo-duration! processor-name "failed" started-at)
               (emit-todo-counter! "TodoFailed" processor-name "failed"
                                   (name (::anom/category result)))
               (cond
                 (= ::anom/busy (::anom/category result)) result
                 retry-on-error?
                 (emit-todo-counter! "TodoRetry" processor-name "retrying"
                                    (name (::anom/category result)))
                 processor-name
                 (append-with-checkpoint event-store tenant-id processor-name
                                         (:event/id event) [])))
             (let [processing-result
                   (if (:result/effect result)
                     (case (:result/checkpoint result)
                       :after  (process-effect-after context result)
                       :before (process-effect-before context result))
                     (process-pure-result context result))]
               (if (anomaly? processing-result)
                 (do
                   (emit-todo-duration! processor-name "failed" started-at)
                   (emit-todo-counter! "TodoFailed" processor-name "failed"
                                       (name (::anom/category processing-result)))
                   processing-result)
                 (do
                   (emit-todo-duration! processor-name "succeeded" started-at)
                   (emit-todo-counter! "TodoSucceeded" processor-name "succeeded"))))))
         (catch Throwable t
           (u/log ::uncaught-exception-in-todo-processor :exception t)
           (emit-todo-duration! processor-name "failed" started-at)
           (emit-todo-counter! "TodoHandlerException" processor-name "failed"
                               "exception")
           (emit-todo-counter! "TodoFailed" processor-name "failed" "exception")
           (if retry-on-error?
             (emit-todo-counter! "TodoRetry" processor-name "retrying" "exception")
             (when processor-name
               (append-with-checkpoint event-store tenant-id processor-name
                                       (:event/id event) [])))))))))

;; ------------------- ;;
;; Catch-up            ;;
;; ------------------- ;;

(defn- check-write-result!
  "Stop this processing cycle on a failed write. Never let a later checkpoint
   cover its uncommitted prefix. Existing CAS replay conflicts remain benign."
  [result]
  (when (and (anomaly? result)
             (not= ::anom/conflict (::anom/category result)))
    (throw (ex-info "Todo processing stopped after a failed event-store write" result)))
  result)

(defn- get-last-processed-id
  "Queries the event store for the most recent checkpoint for this processor+tenant.

   O(1) w.r.t. checkpoint count: reads only the single newest checkpoint via an
   indexed reverse seek (`:reverse? true :limit 1`). Relies on the monotonicity
   invariant — checkpoints for a processor+tenant advance gap-free in ascending
   event-id, so the highest-id checkpoint carries the highest :triggered-by."
  [event-store tenant-id processor-name]
  (let [proc-uuid (processor-name->uuid processor-name)]
    (->> (event-store/read event-store
           {:tenant-id tenant-id
            :types #{:grain/todo-processor-checkpoint}
            :tags #{[:processor proc-uuid]}
            :reverse? true
            :limit 1})
         (reduce (fn [_ event] (:triggered-by event)) nil))))

(defn- catch-up-tenant
  "Catches up a single tenant by processing all missed events since the last checkpoint."
  [event-store tenant-id processor-name topics context handler-fn]
  (let [last-id (get-last-processed-id event-store tenant-id processor-name)
        missed (event-store/read event-store
                 (cond-> {:tenant-id tenant-id
                          :types (set topics)}
                   last-id (assoc :after last-id)))]
    (reduce
     (fn [_ event]
       (when-not (= :grain/tx (:event/type event))
         (check-write-result!
          (process-event (assoc context
                           :event event
                           :handler-fn handler-fn
                           :tenant-id tenant-id
                           :processor-name processor-name)))))
     nil
     missed)))

(defn- catch-up-all-tenants
  "Catches up all known tenants in parallel."
  [event-store processor-name topics context handler-fn]
  (let [tenants (keys (event-store/tenants event-store))]
    (when (seq tenants)
      (u/log ::catch-up-starting :processor-name processor-name
             :tenant-count (count tenants))
      (->> tenants
           (pmap (fn [tenant-id]
                   (catch-up-tenant event-store tenant-id processor-name
                                    topics context handler-fn)))
           doall)
      (u/log ::catch-up-complete :processor-name processor-name))))

;; ------------------- ;;
;; Integrant System    ;;
;; ------------------- ;;

(def ^:private system
  {::handler-fn {}
   ::topics {}
   ::processor-name {}
   ::event-sub {:event-pubsub (ig/ref ::event-pubsub)
                :in-chan (ig/ref ::in-chan)
                :topics (ig/ref ::topics)
                :processor-name (ig/ref ::processor-name)
                :context (ig/ref ::context)
                :handler-fn (ig/ref ::handler-fn)}
   ::event-pubsub {}
   ::context {}
   ::execution-fn {:context (ig/ref ::context)
                   :handler-fn (ig/ref ::handler-fn)
                   :processor-name (ig/ref ::processor-name)}
   ::in-chan {:size 1024}
   ::thread-pool {:thread-count 1
                  :error-fn (fn [e] (u/log ::error ::error e))
                  :in-chan (ig/ref ::in-chan)
                  :execution-fn (ig/ref ::execution-fn)}})

(defmethod ig/init-key ::context [_ config]
  config)

(defmethod ig/init-key ::in-chan [_ config]
  (u/log ::starting-in-chan config)
  (async/chan (:size config)))

(defmethod ig/halt-key! ::in-chan [_ in-chan]
  (u/log ::stopping-in-chan in-chan)
  (async/close! in-chan))

(defmethod ig/init-key ::execution-fn [_ {:keys [context handler-fn processor-name]}]
  (u/log ::starting-execution-fn)
  (fn [event]
    (async/thread
      (try (let [tenant-id (:grain/tenant-id event)
                 event (dissoc event :grain/tenant-id)]
             (process-event (cond-> (assoc context
                                     :event event
                                     :handler-fn handler-fn
                                     :tenant-id tenant-id)
                              processor-name (assoc :processor-name processor-name))))
           (catch Throwable t
             {::anom/category ::anom/fault
              ::anom/message "Error processing message"
              :exception t})))))

(defmethod ig/init-key ::thread-pool [_ config]
  (u/log ::starting-thread-pool config)
  (thread-pool/start config))

(defmethod ig/halt-key! ::thread-pool [_ thread-pool]
  (u/log ::stopping-thread-pool thread-pool)
  (thread-pool/stop thread-pool))

(defmethod ig/init-key ::event-pubsub [_ event-pubsub]
  event-pubsub)

(defmethod ig/init-key ::processor-name [_ config]
  config)

(defmethod ig/init-key ::event-sub [_ {:keys [event-pubsub in-chan topics
                                               processor-name context handler-fn]}]
  ;; Catch up missed events before subscribing to live events
  (when processor-name
    (let [event-store (:event-store context)]
      (when event-store
        (catch-up-all-tenants event-store processor-name topics context handler-fn))))
  ;; Subscribe to pubsub for live events
  (run! #(pubsub/sub
          event-pubsub
          {:sub-chan in-chan
           :topic %})
        topics))

(defmethod ig/init-key ::handler-fn [_ config]
  config)

(defmethod ig/init-key ::topics [_ config]
  config)

(defn start
  [config]
  (ig/init (merge system
                  {::context (:context config)
                   ::event-pubsub (:event-pubsub config)
                   ::handler-fn (:handler-fn config)
                   ::topics (:topics config)
                   ::processor-name (:processor-name config)})))

(defn stop
  [todo-processor]
  (ig/halt! todo-processor))

;; ----------------------------- ;;
;; Poll-based processor          ;;
;; ----------------------------- ;;

(defn start-polling
  "Start a pull-based processor that polls the event store directly.
   No pubsub, no channels, no NOTIFY. The event store is the delivery mechanism.

   Processes events in batches. Pure handlers (no :result/effect) are batched —
   one checkpoint per batch. Effect handlers checkpoint per-event.

   config keys:
     :event-store      - the event store instance
     :tenant-id        - the tenant to poll for
     :topics           - set/vector of event types to process
     :handler-fn       - the handler function
     :processor-name   - keyword name (used for checkpoints)
     :poll-interval-ms - poll frequency (default 250)
     :batch-size       - max events per poll cycle (default 100)
     :lease-check-fn   - optional lease check function"
  [{:keys [event-store tenant-id topics handler-fn processor-name
           poll-interval-ms batch-size lease-check-fn]
    :or {poll-interval-ms 250
         batch-size 100}}]
  (let [running (atom true)
        thread (Thread.
                (fn []
                  (u/log ::poll-processor-started :processor-name processor-name
                         :tenant-id tenant-id :topics topics :batch-size batch-size)
                  (let [last-id (atom (get-last-processed-id event-store tenant-id processor-name))]
                    (while @running
                      (let [poll-started-at (System/nanoTime)]
                       (try
                        (let [read-args (cond-> {:tenant-id tenant-id
                                                 :types (set topics)}
                                          @last-id (assoc :after @last-id))
                              events (into []
                                       (comp (remove #(= :grain/tx (:event/type %)))
                                             (take batch-size))
                                       (event-store/read event-store read-args))
                              batch-result-events (atom [])
                              batch-source-events (atom [])
                              flush-batch (fn []
                                            (when (seq @batch-source-events)
                                              (let [append-result (append-batch-with-checkpoint
                                                                   event-store tenant-id processor-name
                                                                   @last-id
                                                                   @batch-source-events
                                                                   @batch-result-events)
                                                    last-batch-event-id (:event/id (last @batch-source-events))]
                                                (if (anomaly? append-result)
                                                  (reset! last-id
                                                          (get-last-processed-id
                                                           event-store tenant-id processor-name))
                                                  (reset! last-id last-batch-event-id))
                                                (check-write-result! append-result)
                                                (reset! batch-source-events [])
                                                (reset! batch-result-events []))))]
                          (u/log :metric/metric
                                 :metric/name "TodoBatchSize"
                                 :metric/value (count events)
                                 :metric/resolution :low
                                 :metric/dimensions (dissoc (todo-dimensions processor-name "sampled")
                                                            :outcome))
                          (doseq [event events]
                            (when @running
                              (if (and lease-check-fn
                                       (not (lease-check-fn tenant-id processor-name)))
                                (do
                                  (u/log ::lease-check-skipped :tenant-id tenant-id)
                                  (emit-todo-counter! "TodoLeaseCheckSkipped"
                                                      processor-name "skipped"))
                                (let [context {:event event
                                               :handler-fn handler-fn
                                               :event-store event-store
                                               :tenant-id tenant-id}
                                      result (or (handler-fn context)
                                                 {})]
                                  (when (= ::anom/busy (::anom/category result))
                                    (check-write-result! result))
                                  (if (or (:result/effect result)
                                          (:result/cas result))
                                    ;; Effect/CAS handler: preserve per-event processing semantics.
                                    (do
                                      (flush-batch)
                                      (check-write-result!
                                       (process-event (cond-> (assoc context
                                                                 :processor-name processor-name)
                                                         lease-check-fn (assoc :lease-check-fn lease-check-fn))))
                                      (when-let [processed-id (get-last-processed-id
                                                               event-store tenant-id processor-name)]
                                        (reset! last-id processed-id)))
                                    ;; Pure handler: collect result events for batch checkpoint
                                    (do
                                      (swap! batch-source-events conj event)
                                      (when-let [revents (:result/events result)]
                                        (swap! batch-result-events into revents))))))))
                          ;; After batch: one checkpoint for all pure results
                          (flush-batch)
                          (u/log :metric/metric
                                 :metric/name "TodoPollDuration"
                                 :mulog/duration (- (System/nanoTime) poll-started-at)
                                 :metric/resolution :high
                                 :metric/dimensions (todo-dimensions processor-name "succeeded")))
                        (catch Throwable t
                          (u/log ::poll-processor-error :exception t)
                          (emit-todo-counter! "TodoPollError" processor-name "failed" "exception")
                          (u/log :metric/metric
                                 :metric/name "TodoPollDuration"
                                 :mulog/duration (- (System/nanoTime) poll-started-at)
                                 :metric/resolution :high
                                 :metric/dimensions (todo-dimensions processor-name "failed"))))
                       )
                      (Thread/sleep poll-interval-ms)))))]
    (.setDaemon thread true)
    (.setName thread (str "grain-poll-" (name processor-name)))
    (.start thread)
    {:running running :thread thread :processor-name processor-name}))

(defn stop-polling
  "Stop a poll-based processor."
  [{:keys [running thread processor-name]}]
  (let [started-at (System/nanoTime)]
  (when running
    (reset! running false))
  (when thread
    (.join thread 2000))
  (let [timed-out? (and thread (.isAlive ^Thread thread))
        outcome (if timed-out? "timed-out" "succeeded")]
    (u/log :metric/metric
           :metric/name "TodoDrainDuration"
           :mulog/duration (- (System/nanoTime) started-at)
           :metric/resolution :high
           :metric/dimensions {:outcome outcome})
    (when timed-out?
      (u/log :metric/metric
             :metric/name "TodoDrainTimedOut"
             :metric/value 1
             :metric/resolution :low
             :metric/dimensions {:outcome outcome})))))

;; --------------------------------- ;;
;; Coalesced tenant poller           ;;
;; --------------------------------- ;;

(defn tenant-poller-thread-pool-size
  "Resolve and validate the limit before either the node or the poller starts."
  [{:keys [concurrency-controller] :as config}]
  (when-not (or (nil? concurrency-controller) (acc/controller? concurrency-controller))
    (throw (ex-info ":concurrency-controller must be an adaptive concurrency controller" {})))
  (let [default (if concurrency-controller 32 (min 32 (acc/initial-limit)))
        size (get config :thread-pool-size default)]
    (when-not (and (integer? size) (<= 1 size Integer/MAX_VALUE))
      (throw (ex-info ":thread-pool-size must be a positive integer up to Integer/MAX_VALUE"
                      {:thread-pool-size size})))
    (int size)))

(defn- acquire-slot! [^Semaphore slots controller running]
  (loop []
    (cond
      (not @running) false
      (not (.tryAcquire slots 50 TimeUnit/MILLISECONDS)) (recur)
      :else
      (try
        (if (or (nil? controller) (acc/acquire! controller #(deref running)))
          true
          (do (.release slots) false))
        (catch Throwable t
          (.release slots)
          (throw t))))))

(defn- dispatch-pair!
  "The single producer waits for capacity in scan order, so hot pairs cannot
   jump ahead of waiting pairs. Bound outstanding batches as well as threads."
  [^ThreadPoolExecutor pool ^Semaphore slots controller running ^ConcurrentHashMap in-flight pair task]
  (when (acquire-slot! slots controller running)
    (let [release! (fn []
                     (.remove in-flight pair)
                     (when controller (acc/release! controller))
                     (.release slots))]
      (.put in-flight pair true)
      (try
        (.execute pool
                  ^Runnable
                  (fn []
                    (try
                      (task)
                      (catch Throwable t
                        (u/log ::poller-handler-error :exception t))
                      (finally (release!)))))
        (catch Throwable t
          (release!)
          (throw t))))))

(defn- read-page [{:keys [event-store batch-size]} tid wm topics]
  (let [types (disj (set topics) :grain/tx)]
    (if (seq types)
      (let [events (event-store/read event-store
                     (cond-> {:tenant-id tid :types types :limit batch-size}
                       wm (assoc :after wm)))]
        (when (anomaly? events)
          (throw (ex-info "Tenant poll read failed" events)))
        (into [] (take batch-size) events))
      [])))

(defn- shared-pages
  "One lazy read per common cursor, scoped to this group of tenants. Only
   workers force a page, after acquiring capacity and checking ownership."
  [{:keys [watermarks] :as ctx} tids registry tenant-wms]
  (let [positions @watermarks]
    (into {}
      (for [tid tids
            :let [head (get tenant-wms tid)]
            :when head
            [wm processors] (group-by #(get-in positions [tid (key %)] ::uninit) registry)
            :when (and (not= wm ::uninit) (not= wm head) (next processors))
            :let [page (delay
                         (try
                           (read-page ctx tid wm (mapcat (comp :topics val) processors))
                           (catch Exception e
                             (u/log ::shared-poll-read-failed :exception e)
                             nil)))]
            [name _] processors]
        [[tid name] [wm page]]))))

(defn- subscription-batch [{[after page] :page :as ctx} tid wm topics]
  (if-let [events (when (and page (= wm after)) @page)]
    (let [types (set topics)
          matching (filterv #(contains? types (:event/type %)) events)]
      ;; A full page may hide a sparse subscription's next event. Obtain
      ;; its ordinary batch before deciding it is safe to advance.
      (if (and (= (count events) (:batch-size ctx)) (< (count matching) (count events)))
        (read-page ctx tid wm topics)
        matching))
    (read-page ctx tid wm topics)))

(defn- poll-pair!
  [{:keys [event-store context watermarks eligible?] :as ctx}
   [tid proc-name :as pair] proc-config tenant-wm]
  (let [wm-entry (get-in @watermarks pair ::uninit)
        wm (if (identical? ::uninit wm-entry)
             (let [db-wm (get-last-processed-id event-store tid proc-name)]
               (swap! watermarks assoc-in pair db-wm)
               db-wm)
             wm-entry)
        events (subscription-batch ctx tid wm (:topics proc-config))]
    (if (seq events)
      (let [batch-result-events (atom [])
            batch-source-events (atom [])
            handler-fn (:handler-fn proc-config)
            flush-batch (fn []
                          (when (seq @batch-source-events)
                            (let [append-result (append-batch-with-checkpoint
                                                 event-store tid proc-name
                                                 (get-in @watermarks pair)
                                                 @batch-source-events
                                                 @batch-result-events)
                                  last-event-id (:event/id (last @batch-source-events))]
                              (if (anomaly? append-result)
                                (swap! watermarks assoc-in pair
                                       (get-last-processed-id event-store tid proc-name))
                                (swap! watermarks assoc-in pair last-event-id))
                              (check-write-result! append-result)
                              (reset! batch-source-events [])
                              (reset! batch-result-events []))))]
        ;; Process events sequentially within this tenant
        (doseq [event events :while (eligible? tid)]
          (let [ctx (merge context
                           {:event event
                            :handler-fn handler-fn
                            :event-store event-store
                            :tenant-id tid})
                result (or (handler-fn ctx) {})]
            (when (= ::anom/busy (::anom/category result))
              (check-write-result! result))
            (if (or (:result/effect result)
                    (:result/cas result))
              (do
                (flush-batch)
                (check-write-result!
                 (process-event (assoc ctx :processor-name proc-name)))
                (when-let [processed-id (get-last-processed-id
                                         event-store tid proc-name)]
                  (swap! watermarks assoc-in pair processed-id)))
              (do
                (swap! batch-source-events conj event)
                (when-let [revents (:result/events result)]
                  (swap! batch-result-events into revents))))))
        ;; Batch checkpoint
        (flush-batch))
      ;; Fallback read returned nothing. Advance pair_wm
      ;; to the probed tenant_wm (only forward) so this
      ;; pair becomes eligible to skip on subsequent ticks.
      (when-let [tw tenant-wm]
        (swap! watermarks update-in pair
               (fn [cur]
                 (cond
                   (nil? cur) tw
                   (uuid/< cur tw) tw
                   :else cur)))))))

(defn start-tenant-poller
  "Start a single poll loop that services all owned tenants.
   Checks which tenants have new events, reads only those, dispatches
   handlers via a shared thread pool, batch checkpoints per tenant.

   config keys:
     :event-store      - the event store instance
     :tenant-ids       - set of tenant UUIDs this poller is responsible for (atom or set)
     :context          - optional app context map merged into each handler's context
     :poll-interval-ms - poll frequency (default 250)
     :batch-size       - max events per tenant per cycle (default 100)
     :concurrency-controller - optional application-owned controller
     :thread-pool-size - local ceiling (default 32, capped at CPUs + 2 without a controller)"
  [{:keys [event-store tenant-ids context poll-interval-ms batch-size]
    :or {poll-interval-ms 250 batch-size 100}
    :as config}]
  (let [thread-pool-size (tenant-poller-thread-pool-size config)
        running (atom true)
        stopped (promise)
        ;; Local watermarks: {tenant-id -> {proc-name -> last-processed-event-id}}
        watermarks (atom {})
        ;; Track in-flight (tenant, processor) pairs to prevent duplicate dispatch
        in-flight (ConcurrentHashMap.)
        pool (Executors/newFixedThreadPool thread-pool-size)
        slots (Semaphore. thread-pool-size)
        controller (:concurrency-controller config)
        registry-snapshot (fn [] @processor-registry*)
        ;; Resolve tenant-ids (can be atom or set)
        owned-tenants (fn [] (if (instance? clojure.lang.Atom tenant-ids)
                               @tenant-ids
                               tenant-ids))
        eligible? (fn [tid] (and @running (contains? (owned-tenants) tid)))
        poll-context {:event-store event-store :context context :batch-size batch-size
                      :watermarks watermarks :eligible? eligible?}
        poll-thread
        (Thread.
         (fn []
           (u/log ::tenant-poller-started :tenant-count (count (owned-tenants))
                  :poll-interval-ms poll-interval-ms :batch-size batch-size
                  :thread-pool-size thread-pool-size)
           (while @running
             (try
               (let [tids (owned-tenants)
                     registry (registry-snapshot)
                     ;; High-watermark probe: one query for all owned tenants.
                     ;; Fail-closed: on probe failure, fall through to the
                     ;; existing per-pair behavior for this tick.
                     tenant-wms (try
                                  (let [all-tenants (event-store/tenants event-store)]
                                    (into {}
                                          (keep (fn [tid]
                                                  (when-let [m (get all-tenants tid)]
                                                    [tid (:tenant/last-event-id m)])))
                                          tids))
                                  (catch Throwable t
                                    (u/log ::tenant-watermark-probe-failed :exception t)
                                    {}))]
                 ;; Spread concurrent appends across tenants without making
                 ;; later processors wait for a pass over every tenant.
                 (doseq [group (partition-all thread-pool-size tids) :while @running
                         :let [pages (shared-pages poll-context group registry tenant-wms)]
                         [proc-name proc-config] registry :while @running
                         tid group :while @running]
                   (let [pair [tid proc-name]
                         wm (get-in @watermarks pair ::uninit)
                         tenant-wm (get tenant-wms tid)
                         caught-up? (and (not (identical? ::uninit wm))
                                         (some? wm) (some? tenant-wm)
                                         (uuid/= wm tenant-wm))]
                     (when-not (or caught-up? (.containsKey in-flight pair))
                       (let [ctx (assoc poll-context :page (get pages pair))]
                         (dispatch-pair! pool slots controller running in-flight pair
                           (fn []
                             ;; Capacity may have been unavailable across a lease change.
                             (when (eligible? tid)
                               (poll-pair! ctx pair proc-config tenant-wm)))))))))
               (catch Throwable t
                 (u/log ::tenant-poller-error :exception t)))
             (deref stopped poll-interval-ms nil))))]
    (.setDaemon poll-thread true)
    (.setName poll-thread "grain-tenant-poller")
    (.start poll-thread)
    {:running running
     :stopped stopped
     :thread poll-thread
     :pool pool
     :in-flight in-flight
     :watermarks watermarks}))

(defn stop-tenant-poller
  "Stop the coalesced tenant poller."
  [{:keys [running stopped thread pool]}]
  (let [started-at (System/nanoTime)]
  (when running
    (reset! running false))
  (when stopped (deliver stopped true))
  (when thread
    (.join thread 5000))
  (when pool
    (.shutdown pool)
    (when-not (.awaitTermination pool 30 TimeUnit/SECONDS)
      (.shutdownNow pool)
      (when-not (.awaitTermination pool 30 TimeUnit/SECONDS)
        (throw (ex-info "Tenant poller worker pool did not terminate"
                        (if (instance? ThreadPoolExecutor pool)
                          {:active-count (.getActiveCount ^ThreadPoolExecutor pool)
                           :queued-count (.size (.getQueue ^ThreadPoolExecutor pool))}
                          {}))))))
  (let [timed-out? (or (and thread (.isAlive ^Thread thread))
                       (and pool (not (.isTerminated pool))))
        outcome (if timed-out? "timed-out" "succeeded")]
    (u/log :metric/metric
           :metric/name "TodoDrainDuration"
           :mulog/duration (- (System/nanoTime) started-at)
           :metric/resolution :high
           :metric/dimensions {:outcome outcome})
    (when timed-out?
      (u/log :metric/metric
             :metric/name "TodoDrainTimedOut"
             :metric/value 1
             :metric/resolution :low
             :metric/dimensions {:outcome outcome})))))
