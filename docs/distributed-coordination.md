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

Use `:thread-pool-size` on `control-plane/start` or `start-tenant-poller` to
set a per-poller ceiling (default **32**). The shared limit still applies.
Without a supplied controller, each poller defaults to the JVM processor count
plus two, capped at 32. An explicit value then sets a fixed limit.
Supply a positive integer up to 2,147,483,647. Invalid values, including an
explicit `nil`, fail at startup.

Both entry points accept `:batch-size`, a positive integer that defaults to
**100**. When a tenant has a backlog, increasing it lets a processor commit
more consecutive pure inputs with one checkpoint. Larger batches use more
memory and can delay other tenants. Effects and conditional writes still
checkpoint individually.

Each slot covers one batch for one tenant and processor, from checkpoint
lookup through handler execution and writes. The poller waits for a free slot
before submitting more work. It visits other eligible pairs before starting a
new pass. A slow handler occupies its slot until it returns. The tenant
discovery query runs separately.

Start with one shared controller and the default ceiling. Watch connection
waits, write latency and processor lag together. Lower the ceiling if handlers borrow multiple
connections or foreground requests need more headroom. The controller
does not reserve connections or coordinate across processes.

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
