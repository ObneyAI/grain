# Distributed Coordination

The control plane coordinates tenant polling across nodes sharing a v3 event
store. It records node liveness and leases in a dedicated system tenant.

## Tenant assignment

Nodes append heartbeats. The active node with the lexicographically smallest
node UUID coordinates assignment. By default it distributes tenants round-robin
and records lease acquisitions and releases. Each node reconciles its poller
with the committed leases.

A missed heartbeat becomes stale after the configured threshold. On graceful
shutdown a node stops heartbeating, drains its poller and records its departure.
The coordinator uses the updated membership on its next assignment cycle.

A heartbeat or lease change takes effect only after its append commits. If the
store exhausts its write retries, the next scheduled coordination cycle uses
the last committed state. A tenant poller whose checkpoint write fails resumes
from its last durable checkpoint. See [v3 write contention](event-stores.md#write-contention).

## Starting the Control Plane

```clojure
(require '[ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
         '[ai.obney.grain.control-plane.interface :as control-plane]
         '[ai.obney.grain.event-store-v3.interface :as es])

(def controller (acc/from-source (es/pressure-source event-store)))

(def cp (control-plane/start
          {:event-store event-store
           :concurrency-controller controller
           :cache cache                          ; LMDB KV store for read model L2
           :node-metadata {:address "node-a:8080"} ; included in heartbeats
           :heartbeat-interval-ms 2000
           :staleness-threshold-ms 6000
           :strategy :round-robin}))             ; or a custom (fn [active-nodes tenant-ids leases] ...)

;; On shutdown:
(control-plane/stop cp)
```

Register processors with `defprocessor` before starting the control plane. The control plane discovers them from the global registry and starts polling for assigned tenants automatically.

## Sizing the tenant poller

Create one controller per connection pool at application startup. Pass the
same instance as `:concurrency-controller` to each control plane or standalone
poller using that pool. PostgreSQL and SQLite expose live measurements through
`es/pressure-source`. For stores without measurements, both `es/pressure-source`
and `acc/from-source` return `nil`.

The controller starts at the smaller of the connection pool maximum and
the JVM processor count plus two. Pool saturation, waiting
borrowers or queued SQLite writes reduce the limit. As pressure clears,
waiting work can regain one slot at a time. Active batches finish normally.
Foreground requests bypass the controller and can still compete for connections.

Each poller sizes its worker pool automatically from the controller's
capacity or, without a controller, the JVM processor count plus two. Either
way, the poller uses at most 32 workers. The controller can admit fewer
batches as demand changes. The legacy `:thread-pool-size` key has no effect.

`control-plane/start` and `start-tenant-poller` accept `:batch-size`, a positive
integer that defaults to **100**. Increasing it lets a processor commit more
consecutive pure inputs with one checkpoint. Larger batches use more memory
and can delay other tenants. Effects and conditional writes still checkpoint
individually.

Each slot covers one batch for one tenant and processor, from checkpoint
lookup through handler execution and writes. The poller waits for a free slot
before submitting more work. It visits other eligible pairs before starting a
new pass. A slow handler occupies its slot until it returns. The tenant
discovery query runs separately.

Watch connection waits, write latency and processor lag together. The
controller does not reserve connections or coordinate across processes.

The poller spreads work across tenants in groups up to the worker limit.
Processors at the same position in a tenant share a bounded read across their
topics. Each processor still handles its own events in order and commits its
own checkpoint. A full shared page can require an additional filtered read.

### Sharing a controller

Pass the same controller to any other background work that should count
toward the shared limit. For custom resources, the application can call
`(acc/controller capacity observe)`. The non-blocking `observe` function
returns `:busy`, `:hold` or `:spare`. Acquire before submitting work and
release on every exit path.

```clojure
(defn run-background! [controller running? work]
  (if controller
    (when (acc/acquire! controller running?)
      (try (work) (finally (acc/release! controller))))
    (when (running?) (work))))
```

### Running the tenant poller benchmarks

The benchmarks run manually. From the repository root with Java 21, Clojure
CLI, Docker and OpenSSL installed, run

```sh
bash scripts/benchmarks/tenant-poller.sh
```

The script starts a disposable PostgreSQL container on loopback and stops
it on exit. Each run writes logs and a CSV to `artifacts/tenant-poller/`.
Copy that directory before rerunning if you want to compare runs.

- **CPU checks** run the poller and control plane tests with the JVM reporting
  one and 64 processors.
- **Burst and restart** measurements in `sweep.log` cover an unrelated event
  across 80 processors, simulated worker bounds of 4, 8, 12, 16 and 32, and a
  restart during concurrent writes. The restart also runs with a controller.
- **Sustained load** compares adaptive and CPU-based polling in both orders,
  then splits 200 tenants between two pollers sharing one controller. Each
  trial uses a fresh database and the same JVM reporting 12 processors.
  Eight writers offer 5,000 inputs per second for 45 seconds in batches of
  ten. Ten of 80 processors subscribe and one writes an output per input.
  During the middle 15 seconds, ten foreground clients repeatedly hold a
  connection for 20 ms from the same 20-connection pool.

`load.log` shows progress and `results.csv` excludes warm-up. Throughput
includes backlog drain. Checkpoint lag runs from input submission through
checkpoint commit. Connection wait percentages are the share of pool samples
with at least one waiting borrower. Shutdown is timed after drain.

Each measured trial verifies 225,000 inputs, 2,250,000 ordered deliveries,
output IDs, durable checkpoints and clean shutdown. Compare timing results
on similar machines. The offered load is fixed, so these runs do not establish
maximum throughput. The command exits with a nonzero status on a correctness
failure or stall. Timing differences are reported for comparison.

## Tenant-Aware Routing

Route command and query requests to the lease owner for cache locality. An SSE
stream can stay on another node when an [event tailer](datastar.md#multi-node-live-updates)
republishes committed events there.

Place the tenant-routing interceptor after authentication.

```clojure
(def routing-interceptor
  (control-plane/tenant-routing-interceptor
    {:extract-tenant-id (fn [ctx]
                          (get-in ctx [:grain/additional-context :auth-claims :tenant-id]))
     :this-node-id      (:node-id cp)
     :ctx               (:ctx cp)
     :staleness-threshold-ms 6000}))

;; Add to your Pedestal routes after the auth interceptor:
#{["/api/counters" :get [auth-interceptor routing-interceptor counters-handler]]}
```

When another live node owns the lease, the interceptor returns `503` with
`Retry-After` and, when available, the owner's address in `X-Grain-Owner`.
Configure the client or load balancer to retry on another backend. An owner
sets the sticky cookie. If no live owner is known, the node serves locally
without setting it.

The interceptor counts owner hits under `RoutingLocal`, wrong-node responses
under `RoutingRemote` and requests served without a live owner under
`RoutingDegradation`.

For custom routing logic without the interceptor:

```clojure
(control-plane/route-for-tenant lease-ownership active-nodes this-node-id tenant-id)
;; => {:route/decision :local,  :route/reason :owner}
;; => {:route/decision :remote, :route/owner node-id, :route/address "10.0.1.2:8080"}
;; => {:route/decision :local,  :route/reason :no-owner}   ; graceful degradation
```
