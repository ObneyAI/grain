# Adaptive concurrency controller

A controller limits concurrent background work that shares a resource in
one process. Create one instance per resource at application startup and
pass it to each participating consumer. Stopping a consumer leaves the
controller available to the others.

For a database pool, see [tenant poller setup](../../docs/distributed-coordination.md#sharing-a-controller).
The controller is included in `grain-core-v2` and `grain-control-plane`.

## Default algorithm

The controller uses additive increase and multiplicative decrease (AIMD).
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

## Custom algorithms

Pass a pure, non-blocking function as the last argument to
`(acc/controller capacity observe algorithm)` or `(acc/from-source source algorithm)`.
For example, this function reduces concurrency to one under pressure and
uses the standard recovery policy when capacity returns.

```clojure
(require '[ai.obney.grain.adaptive-concurrency-controller.interface :as acc])

(defn cautious [decision observation]
  (let [next-decision (acc/aimd decision observation)]
    (if (= :busy (:signal observation))
      (assoc next-decision :limit 1)
      next-decision)))
```

The first decision contains only `:limit`. Each later call receives the map
returned by the previous successful decision. The observation contains
`:capacity`, `:active`, `:signal` and `:elapsed-ns` since controller creation.
The controller may retry the function during concurrent updates.

Return a map with an integer `:limit` from one through capacity. Other keys
are private to the algorithm. If it throws or returns an invalid decision,
the acquisition fails without consuming a slot or replacing the last decision.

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
