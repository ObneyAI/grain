(ns ai.obney.grain.example-base.core
  "Example grain app base, wired on the current macro stack.

   Handlers are defined in components/example-service with the macro
   system (`defcommand`, `defquery`, `defreadmodel`, `defprocessor`,
   `defperiodic`) and register themselves in global registries when their
   namespaces load — so this base only requires the example-service
   interface namespaces and wires the runtime: an in-memory event-store-v3,
   an LMDB read-model cache, the HTTP request handlers, a standalone tenant
   poller for processors (no control plane), and the periodic triggers.

   The app is single-tenant: every event-store append/read, projection,
   poll, and periodic tick is scoped to `service-schemas/example-tenant-id`."
  (:require [ai.obney.grain.command-request-handler-v2.interface :as crh]
            [ai.obney.grain.query-request-handler.interface :as qrh]
            [ai.obney.grain.command-processor-v2.interface :as command-processor]
            [ai.obney.grain.query-processor.interface :as query-processor]
            [ai.obney.grain.read-model-processor-v2.interface :as read-model]
            [ai.obney.grain.periodic-task.interface :as pt]
            [ai.obney.grain.todo-processor-v2.interface :as tp]
            [ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
            [ai.obney.grain.event-store-v3.interface :as es]
            [ai.obney.grain.event-model-validator.interface :as event-model-validator]
            [ai.obney.grain.kv-store.interface :as kv]
            [ai.obney.grain.kv-store-lmdb.interface :as lmdb]
            [ai.obney.grain.webserver.interface :as ws]
            [ai.obney.grain.mulog-aws-cloudwatch-emf-publisher.interface :as cloudwatch-emf]
            [clojure.set :as set]
            [com.brunobonacci.mulog :as u]
            [integrant.core :as ig]
            [nrepl.server :as nrepl]

            ;; Requiring the example-service interface namespaces loads their
            ;; core namespaces, whose def* macros register the handlers. The
            ;; event-model ns registers the :example service model so the boot
            ;; guard can mandate it.
            [ai.obney.grain.example-service.interface
             [commands]
             [queries]
             [todo-processors]
             [periodic-tasks]
             [event-model]
             [schemas :as service-schemas]]))

;; --------------------- ;;
;; Service Configuration ;;
;; --------------------- ;;

(def system
  {::logger {}

   ::event-store {:conn {:type :in-memory
                         ;; To try Postgres instead, add a dep on
                         ;; event-store-postgres-v3, require its interface
                         ;; namespace, and use:
                         #_#_#_#_#_#_#_#_#_#_:type :postgres
                         :server-name "localhost"
                         :port-number "5432"
                         :username "postgres"
                         :password "password"
                         :database-name "obneyai"}}

   ::cache {}

   ::context {:event-store (ig/ref ::event-store)
              :cache (ig/ref ::cache)
              :tenant-id service-schemas/example-tenant-id}

   ::concurrency-controller {:event-store (ig/ref ::event-store)}

   ;; Standalone tenant poller — runs every registered defprocessor for the
   ;; single example tenant. No control plane / pubsub.
   ::processors {:event-store (ig/ref ::event-store)
                 :concurrency-controller (ig/ref ::concurrency-controller)
                 :cache (ig/ref ::cache)
                 :tenant-id service-schemas/example-tenant-id}

   ;; Runs every registered defperiodic trigger on its schedule.
   ::periodic-triggers {:event-store (ig/ref ::event-store)
                        :tenant-id service-schemas/example-tenant-id}

   ::routes {:context (ig/ref ::context)}

   ::webserver {:http/routes (ig/ref ::routes)
                :http/port 8080
                :http/join? false}

   ::nrepl {:bind "0.0.0.0" :port 7888}})

;; -------------- ;;
;; Integrant Keys ;;
;; -------------- ;;

(defmethod ig/init-key ::logger [_ _]
  (let [console-pub-stop-fn
        (u/start-publisher! {:type :console-json
                             :pretty? false})

        command-names (keys (command-processor/global-command-registry))
        query-names (keys (query-processor/global-query-registry))
        processor-names (keys @tp/processor-registry*)
        periodic-names (keys @pt/periodic-trigger-registry*)
        operation-names (concat command-names query-names processor-names periodic-names)
        dimension-values
        (merge (into {}
                     (map (fn [[dimension value]] [dimension #{value}]))
                     (select-keys (u/global-context) [:app-name :env]))
               {:service (set (map #(or (namespace %) "unqualified") operation-names))
                :command (set (map str command-names))
                :query (set (map str query-names))
                :processor (set (map str processor-names))
                :periodic (set (map str periodic-names))
                :read-model-operation #{"project" "value" "state" "values" "page" "index-groups"
                                        "search-keys" "key-page" "filtered-key-page" "joined-page"
                                        "index-keys" "index-values" "index-rank" "progress"
                                        "read-session" "query"}
                :read-model-kind #{"ordinary" "partitioned" "keyed"}
                :read-model-scope #{"tenant" "scoped" "partition"}
                :read-model-outcome #{"success" "failure" "cancelled" "consumer-error" "superseded"}
                :read-model-wait-kind #{"catch-up" "cold-build"}
                :read-model-target #{"live" "staging"}
                :read-model-name (set (map str (keys (read-model/global-read-model-registry))))
                :backend #{"in-memory" "sqlite" "postgres"}
                :operation #{"start" "append" "read" "transaction" "notification" "pool"}
                :outcome #{"succeeded" "rejected" "anomaly" "failed"
                           "retrying" "skipped" "triggered" "timed-out"
                           "sampled" "saturated"}
                :anomaly-category #{"incorrect" "not-found" "forbidden"
                                    "conflict" "fault" "busy" "unavailable"
                                    "interrupted"}
                :failure-class #{"incorrect" "not-found" "forbidden"
                                 "conflict" "fault" "busy" "unavailable"
                                 "interrupted" "exception"}})
        ;; Applications extend the framework registry with domain metrics.
        ;; Values for every dimension remain explicitly bounded.
        application-metrics
        {"ExampleOperationCount"
         {:metric/type :counter
          :metric/unit :count
          :metric/resolution :standard
          :metric/dimensions {:operation #{"example-operation"}
                              :outcome #{"succeeded" "failed"}}}}
        cloudwatch-emf-pub-stop-fn
        (cloudwatch-emf/start-cloudwatch-emf-publisher!
         {:metric-registry
          (cloudwatch-emf/extend-grain-metric-registry
           dimension-values
           application-metrics)})]
    (fn []
      (console-pub-stop-fn)
      (cloudwatch-emf-pub-stop-fn))))

(defmethod ig/halt-key! ::logger [_ stop-fn]
  (stop-fn))

(defmethod ig/init-key ::event-store [_ config]
  (es/start config))

(defmethod ig/halt-key! ::event-store [_ event-store]
  (es/stop event-store))

(defmethod ig/init-key ::cache [_ _]
  (kv/start
   (lmdb/->KV-Store-LMDB {:storage-dir (str "/tmp/grain-example-" (random-uuid))
                          :db-name "example"})))

(defmethod ig/halt-key! ::cache [_ cache]
  (kv/stop cache))

(defmethod ig/init-key ::context [_ context]
  context)

(defmethod ig/init-key ::concurrency-controller [_ {:keys [event-store]}]
  (acc/from-source (es/pressure-source event-store)))

(defmethod ig/init-key ::processors [_ {:keys [event-store concurrency-controller cache tenant-id]}]
  (tp/start-tenant-poller
   {:event-store event-store
    :concurrency-controller concurrency-controller
    :tenant-ids #{tenant-id}
    ;; Merged into each handler's context (the poller injects
    ;; :event-store/:tenant-id/:event itself); :cache is needed so the
    ;; processor's command can project the read model.
    :context {:cache cache}
    :poll-interval-ms 250}))

(defmethod ig/halt-key! ::processors [_ poller]
  (tp/stop-tenant-poller poller))

(defmethod ig/init-key ::periodic-triggers [_ {:keys [event-store tenant-id]}]
  (pt/start-periodic-triggers!
   {:append-fn (partial es/append event-store)
    :tenant-ids-fn (constantly #{tenant-id})}))

(defmethod ig/halt-key! ::periodic-triggers [_ triggers]
  (pt/stop-periodic-triggers! triggers))

(defmethod ig/init-key ::routes [_ {:keys [context]}]
  (set/union
   (crh/routes context)
   (qrh/routes context)
   #{["/healthcheck" :get [(fn [_] {:status 200 :body "OK"})] :route-name ::healthcheck]}))

(defmethod ig/init-key ::webserver [_ config]
  (ws/start config))

(defmethod ig/halt-key! ::webserver [_ webserver]
  (ws/stop webserver))

(defmethod ig/init-key ::nrepl [_ config]
  (nrepl/start-server config))

(defmethod ig/halt-key! ::nrepl [_ server]
  (nrepl/stop-server server))

;; ------------------- ;;
;; Lifecycle functions ;;
;; ------------------- ;;

(defn start
  []
  (u/set-global-context!
   {:app-name "example-app" :env "dev"})
  ;; MANDATE: reconcile the registered event model against the live registries
  ;; (populated by the def* macros at namespace load) and refuse to start if the
  ;; model is invalid or incomplete. Throws ex-info with the verdict on failure.
  (event-model-validator/verify-or-throw!)
  (let [app (ig/init system)]
    (try
      ;; Once durable state is available, the same guard additionally reconciles
      ;; every active retention policy with the loaded event definition.
      (event-model-validator/verify-or-throw!
       {:event-store (::event-store app)})
      app
      (catch Throwable cause
        (ig/halt! app)
        (throw cause)))))

(defn stop
  [app]
  (ig/halt! app))

;; -------------- ;;
;; Runtime System ;;
;; -------------- ;;

(defonce app (atom {}))

(defn -main
  [& _]
  (reset! app (start))
  (u/log ::app-started)
  (.addShutdownHook (Runtime/getRuntime)
                    (Thread. #(do
                                (u/log ::stopping-app)
                                (stop @app)))))

(comment

  (def app (start))

  (stop app)

  "")
