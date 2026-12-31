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
             :cache cache  ; LMDB KV store for read model L2
             :node-metadata {:address "node-a:8080"}
             :heartbeat-interval-ms 2000
             :staleness-threshold-ms 6000
             :strategy :round-robin})  ; or a custom (fn [active-nodes tenant-ids leases] ...)

(def cp (control-plane/start config))

;; On shutdown
(control-plane/stop cp)
```

## Sizing the tenant poller

Each poller defaults to the JVM's available processor count plus two workers,
capped at 32. More tenants and processors can take turns as workers become
free. Each worker handles one batch for one tenant and processor. Processors
at the same position in a tenant can share a read while handling events in
order and committing their own checkpoints.

Both `control-plane/start` and standalone `start-tenant-poller` accept
`:batch-size` (a positive integer, default 100). This limits inputs per
tenant and processor per turn. Larger batches let more consecutive pure
inputs share a checkpoint but can delay other tenants. Effects and
conditional writes still checkpoint individually.

### Sharing a controller

If polling competes with foreground requests for connections, create one
[adaptive concurrency controller](../components/adaptive-concurrency-controller/README.md)
per pool at application startup. Pass it to each poller or control plane
using that pool. Replace the start call above with the following.

```clojure
(require '[ai.obney.grain.adaptive-concurrency-controller.interface :as acc]
         '[ai.obney.grain.event-store-v3.interface :as es])

(def controller (acc/from-source (es/pressure-source event-store)))
(def cp (control-plane/start (assoc config :concurrency-controller controller)))
```

Each participating poller uses up to the pool capacity or 32 workers,
whichever is smaller. The controller reduces the shared limit on concurrent
batches when [pool pressure](event-stores.md#connection-pool-pressure) rises.
Stores without measurements yield a `nil` controller and use default sizing.

Foreground requests bypass the controller. Monitor both connection waits
and processor lag, since reducing contention can slow catch-up.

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
