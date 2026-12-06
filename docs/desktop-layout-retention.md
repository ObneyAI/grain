# Can Desktop retire its layout history?

Keep complete history for the existing `:desktop/layout-changed` event. Its
payload describes one interaction. Yesterday's move can determine where Notes
opens even after today's resize. The current Desktop command can append either
interaction without first reading the layout.

To retire old interactions, a fresh Desktop stream can use Grain's existing
keep-latest policy. The executable example
below recovers the same layout as full operation replay on all three v3 stores.
It exercises a possible application event model. Grain's public API and the
sibling application's deployed event model stay as they are.

The scale benchmark also exercises a combined record containing the original
interaction and its resulting layout. This lets a reader inspect what changed
for each retained event. [Desktop retention benchmark](desktop-retention-benchmark.md)

| Approach | Recovery and cost |
| --- | --- |
| Keep the operations | An empty cache can replay every interaction. This also preserves audit, historical queries and the ability to change the reducer. |
| Add periodic recovery checkpoints, keep the operations | A compatible checkpoint and its tail can accelerate recovery. Complete history provides a fallback. Source storage continues to grow. |
| Commit the resulting layout on each change | Current-state consumers can rebuild from one surviving event per tenant and account, plus any recent events. Each command reads the prior layout, writes a larger event and can conflict with another writer. |
| Retire operations through periodic checkpoints | Useful if the operations must remain the write model **and** their historical rows must expire. This would require new framework guarantees for consumer coverage, atomic deletion and recovery. Desktop has established neither a need for that combination nor an acceptable checkpoint interval. |

## The application contract

The command still accepts a single interaction. For a fresh stream, it takes
the tenant and user from the authenticated context, reads the newest
`:desktop/layout-committed` with tag `[:user id]`, applies Desktop's reducer,
and increments the revision. Its resulting event contains every window, icon
and stacking position. The producer derives the payload's user ID and its sole
user tag from the same account.

```clojure
(es/defevent :desktop/layout-committed "The account's layout after one accepted interaction."
  {:schema [:map [:user-id :uuid] [:format :int] [:layout schema/layout]]
   :history {:retain-at-least "P1D" :keep-latest-per {:tags #{:user}}}})
```

The proof uses one day to exercise the age cutoff. A command handler can return
the following fields after reading the prior event. An absent prior ID allows
the first write only while the account stream is empty.

```clojure
{:command-result/events [committed-layout-event]
 :command-result/cas
 {:types #{:desktop/layout-committed} :tags #{[:user id]}
  :reverse? true :limit 1
  :predicate-fn (fn [matches]
                  (= prior-id (first (into [] (map :event/id) matches))))}}
```

Suppose a writer reads position 100, then two other interactions commit at
101 and 102. A write based on 100 conflicts even after compaction removes 100.
To retry a confirmed conflict, reread the latest layout and apply the original
interaction to it. A failed append grants no deletion authority. The newest
committed event already contains the state through its own append, so there
is no delayed checkpoint at 103 that can overstate its coverage.

A keyed model uses `:key :user-id`, subscribes to the new event type and
replaces the row with the decoded layout, including its revision. An unknown
format raises a recovery error. Deploy a compatible decoder to every required
reader before introducing a new format. An old binary may have no remaining
history it can decode. Adoption also requires updating Desktop's modeled event,
command and read-model declarations and its query's model version. The example
assumes a fresh stream. Using the initial layout to seed an existing account
would discard that account's prior operations.

## Recovery during compaction

A keyed read session captures a tenant head before reading source events. An
append and compaction can retire the last eligible row below that head before
a cold reader opens its cursor. In the executable case, the first attempt
actually reads the initial layout for an existing account.

The example reads the tenant head before and after the **whole** read session.
It accepts the result only if the heads agree. A compaction advances the head
in the same transaction as its receipt. On a changed head, a fresh session
can fold the surviving replacement. After three unsuccessful attempts the
example signals a retryable busy outcome. Apply the guard around Desktop's
whole layout, Notes and timer read so a retry returns one cache snapshot.
Keep the callback free of externally visible effects. Writes elsewhere in a
busy tenant can also cause retries.

## Limits of the evidence

- **Coverage.** This proof covers the current layout of one authenticated account
  in one tenant. Desktop has no device identity. The tested model has no
  cross-account indexes. Unscoped aggregates, historical indexes, joins and
  as-of queries each need their own recovery argument.
- **Consumers.** A lagging current-state reader can replace its row from the
  survivor. A consumer needing every interaction, such as an audit feed, needs
  complete operations. Inventory deployed and external consumers and supply
  findings through `:consumer-assessment` before activation. Grain's boot
  validator rejects bounded event types used by todo processors. Registry
  inspection cannot discover external consumers. If dependencies change,
  reassess before deploying them. The callback runs at assessment and activation.
  An active policy has no per-batch consumer-lag gate.
- **Periodic checkpoints.** A projection watermark or checked-through position
  belongs to a model and event scope. Reading Alice's row at a tenant head
  proves nothing about Bob. A read-session snapshot is disposable cache state,
  and a fixed `:start-after` begins cold replay at the initial state. Retiring
  deltas would require a durable, compatible base and exact covered source
  position for every required consumer and scope, with a consistent way to
  acquire that base and its tail. Current keep-latest selection inspects
  append order, age and tags. A checkpoint payload cannot authorize deletion
  of another event type.

## Reproduce the proof

From Grain's root, put the sibling Desktop source on the classpath. The proof
uses its layout schema, reducer and original keyed model as the full-replay
reference. It was exercised with `grain-example` at `9f0592a`.

```sh
desktop_proof() {
  clojure -Sdeps '{:paths ["../grain-example/components/desktop-service/src"]}' \
    -M:dev scripts/desktop-layout-retention.clj "$@"
}
desktop_proof memory
desktop_proof sqlite
```

For Postgres, start a disposable container, run the same proof, then stop it.

```sh
(
  set -eu
  pg=$(docker run --rm -d -p 127.0.0.1::5432 \
    -e POSTGRES_DB=desktop_retention_proof -e POSTGRES_PASSWORD=proof postgres:17)
  trap 'docker stop "$pg" >/dev/null' EXIT
  until docker exec "$pg" pg_isready -h 127.0.0.1 -U postgres >/dev/null; do sleep 1; done
  address=$(docker port "$pg" 5432/tcp)
  desktop_proof postgres "${address##*:}"
)
```

Each run compares the complete recovered layout, checks event and transaction
IDs in estimates against receipts, and exercises failed writes, an unsafe
consumer, isolated users and tenants, a lagging reader, concurrent replacement
during recovery and an incompatible surviving format. [Executable proof](../scripts/desktop-layout-retention.clj)
