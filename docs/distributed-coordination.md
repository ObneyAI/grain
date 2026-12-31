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

Register processors with `defprocessor` before starting the control plane.
The node discovers them in the registry and polls its assigned tenants.
With a started event store and cache, no concurrency configuration is required.

```clojure
(require '[ai.obney.grain.control-plane.interface :as control-plane])

(def config {:event-store event-store
             :cache cache
             :node-metadata {:address "node-a:8080"}
             :heartbeat-interval-ms 2000
             :staleness-threshold-ms 6000
             :strategy :round-robin})

(def cp (control-plane/start config))

;; On shutdown
(control-plane/stop cp)
```

## Sizing the tenant poller

By default the worker count is the JVM's available processor count plus
two, capped at 32. This limits how many batches run at once. You can assign
more tenants and processors than there are workers.

Each worker handles one batch for one tenant and processor, from checkpoint
lookup through handler execution and writes. The poller waits for a free
worker before submitting more work and visits other eligible pairs before
starting a new pass. A slow handler occupies its worker until it returns.
The tenant discovery query runs separately.

When a tenant's stream advances, processors at the same position can share
one read across their topics. Each processor handles its own events in order
and commits its own checkpoint. A full page can require an additional
filtered read for a processor that matches only some events.

### Sharing a controller

If polling competes with foreground requests for database connections,
create one controller per pool at application startup. Pass the same instance
to each `control-plane/start` or standalone `start-tenant-poller` using that
pool. For example, replace the start call above with the following.

```clojure
(require '[ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
         '[ai.obney.grain.event-store-v3.interface :as es])

(def controller (acc/from-source (es/pressure-source event-store)))
(def cp (control-plane/start (assoc config :concurrency-controller controller)))
```

[Postgres and SQLite](event-stores.md#connection-pool-pressure) expose live
pool measurements. For stores without measurements, `acc/from-source` returns
`nil` and the poller uses the default sizing.

With a controller, each poller has up to 32 workers or the pool capacity,
whichever is smaller. The controller also limits concurrent batches across
all participating pollers in this process. That shared limit starts at the
smaller of pool capacity and the JVM processor count plus two.

- When connections run out, borrowers wait or SQLite writes queue, the
  controller halves the limit down to a minimum of one. Active batches finish.
- With one connection free and no waiting work in the store, the limit holds.
- With at least two connections free and no waiters, sustained demand can
  raise the limit one batch at a time up to pool capacity.

Foreground requests bypass the controller. It reserves no connections.
Check connection waits and processor lag together. Reducing contention can
increase the time processors take to catch up.

### Batch size

Both entry points accept `:batch-size`, a positive integer that defaults to
**100** inputs per tenant and processor per turn. A larger batch lets a
processor commit more consecutive pure inputs with one checkpoint. It uses
more memory and can delay other tenants. Effects and conditional writes
still checkpoint individually. Batch size does not change the worker count.

### Other background work

To count other work toward the same limit, acquire a slot before starting
and release it on every exit path. The `running?` predicate must be
non-blocking. For a custom resource, use `(acc/controller capacity observe)`
with a non-blocking function that returns `:busy`, `:hold` or `:spare`.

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
