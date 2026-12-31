# Adaptive concurrency controller

A controller limits concurrent background work that shares a resource in
one process. Create one instance per resource at application startup and
pass it to each participating consumer. Stopping a consumer leaves the
controller available to the others.

For a database pool, see [tenant poller setup](../../docs/distributed-coordination.md#sharing-a-controller).
The controller is included in `grain-core-v2` and `grain-control-plane`.

## How the limit changes

The initial limit is the smaller of the resource capacity and the JVM's
available processor count plus two. When work requests a slot, the controller
checks the resource. With `acc/from-source`, the sample determines the signal.

| Sample | Signal | Effect on new work |
| --- | --- | --- |
| No free capacity or any waiting requests | `:busy` | Halve the limit, down to one. Active work finishes. |
| One free unit and no waiters | `:hold` | Keep the current limit. |
| At least two free units and no waiters | `:spare` | If all slots are in use, raise the limit by one, up to capacity. |

Reductions occur at most once every 250 ms. Growth requires 250 ms without a
`:busy` or `:hold` signal since startup or the last increase.
Use `(acc/limit controller)` to read the current limit. A slot counts one
operation and reserves no underlying resource.

## Other background work

To count other work toward the same limit, acquire a slot before starting
and release it on every exit path. The `running?` predicate must be
non-blocking. For a custom resource, use `(acc/controller capacity observe)`
with a non-blocking function that returns `:busy`, `:hold` or `:spare`.

```clojure
(require '[ai.obney.grain.adaptive-concurrency-controller.interface :as acc])

(defn run-background! [controller running? work]
  (if controller
    (when (acc/acquire! controller running?)
      (try (work) (finally (acc/release! controller))))
    (when (running?) (work))))
```
