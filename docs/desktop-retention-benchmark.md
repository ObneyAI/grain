# Desktop retention at scale

For a direct engine comparison, see the [repeated trials on one Linux host](desktop-retention-matched.md).

## Results at 100,000 interactions

The operation + layout run retired 94,980 domain records and their 94,980
transaction markers on each backend. The 190 batches left 5,000 recent
interactions and the latest layout for each of the 20 idle accounts. All 100
accounts recovered exactly, both before and after deletion.

| Store | Single-writer commits/s | Write p95 (ms) | Domain payload before → after (MB) | Compaction (s) | Cold recovery before → after (ms) | Allocated before → after (MB) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| SQLite | 2,977 | 0.36 | 37.9 → 1.90 | 24.43 | 1,721 → 147 | 181.9 → 181.9 |
| PostgreSQL | 278 | 5.95 | 33.5 → 1.68 | 57.55 | 2,319 → 363 | 137.1 → 141.3 |

With five times as many interactions as the smaller run, compaction took
about 17 times as long on SQLite and 20 times as long on PostgreSQL. The
batch limit stayed at 500. These two depths show why multiplying the small
run's duration by the row count would underestimate the larger job.

The 5,020 surviving layouts accounted for only part of the remaining data.
Across all event types, live data blobs totaled 5.88 MB on SQLite and 5.56 MB
on PostgreSQL. PostgreSQL's 190 permanent compaction receipts alone occupied
3.67 MB of data blobs because they list every removed event and marker ID.
The count of retained layouts therefore describes neither total live storage
nor the space allocated by the database.

After all timing and the extra 400 contention-test commits, an explicit
PostgreSQL `VACUUM FULL grain.events` in the disposable database reduced table
and index allocation from 141.78 MB to 10.91 MB in 212 ms. The event table
contained the same 11,222 rows and 5,709,646 live data bytes before and after
that rewrite. This separate measurement is excluded from compaction time.

## Results at 20,000 interactions

The single writer committed 29% fewer combined records per second than
operation-only records on SQLite and 38% fewer on PostgreSQL. Keeping the original interaction alongside
the layout added about 51–52 stored bytes per event on this two-window Desktop.
SQLite's combined write throughput was within 4% of layout-only. PostgreSQL's
combined run was faster than layout-only, so these single runs do not establish
a throughput penalty for the extra field itself.

| Store | Record | Single-writer commits/s | Write p95 (ms) | Domain payload before → after (MB) | Cold recovery of 100 accounts before → after (ms) |
| --- | --- | ---: | ---: | ---: | ---: |
| SQLite | Operation | 4,026 | 0.28 | 2.59 | 277 |
| SQLite | Layout | 2,992 | 0.40 | 6.52 → 0.33 | 337 → 73 |
| SQLite | Operation + layout | 2,879 | 0.41 | 7.55 → 0.39 | 380 → 79 |
| PostgreSQL | Operation | 520 | 3.59 | 1.71 | 718 |
| PostgreSQL | Layout | 271 | 5.91 | 5.62 → 0.29 | 1,050 → 989 |
| PostgreSQL | Operation + layout | 325 | 5.53 | 6.67 → 0.34 | 738 → 237 |

Both bounded formats retained exactly 1,020 domain events. Each deleted
18,980 events and their 18,980 transaction markers across 38 batches. For the
combined format the batches took 1.44 s on SQLite and 2.83 s on PostgreSQL,
excluding activation. Logical deletion was visible immediately. Including all
event data blobs (domain rows, transaction markers, policy facts and permanent
receipts), the live bytes fell from 8.61 to 1.18 MB on SQLite and from 7.41 to
1.12 MB on PostgreSQL. SQLite allocated 36.18 MB before and 36.18 MB after.
PostgreSQL table and index allocation went from 28.5 to 29.5 MB. No manual
vacuum or file rewrite was performed. All MB values are decimal.

### Contention on one account

The table counts rejected CAS attempts **in addition to** the 400 successful
commands. Operation-only writers can append independently. Conditional writers
that read the same predecessor must recompute and retry. All six final layouts
matched replay in committed order.

| Store | Record | Commits/s with four writers | CAS retries | Command p99 including retries (ms) |
| --- | --- | ---: | ---: | ---: |
| SQLite | Operation | 5,641 | 0 | 1.8 |
| SQLite | Layout | 2,656 | 772 | 30.2 |
| SQLite | Operation + layout | 2,476 | 666 | 31.9 |
| PostgreSQL | Operation | 643 | 0 | 14.4 |
| PostgreSQL | Layout | 249 | 600 | 13.1 |
| PostgreSQL | Operation + layout | 241 | 600 | 10.7 |

## Workload

The benchmark sends the same deterministic sequence of open, move, resize,
focus, minimize and icon-drop interactions through Grain's v3 store. The
three event formats use one transaction per interaction.

| Format | What the writer does | Retention |
| --- | --- | --- |
| Operation | Appends the original Desktop change. | Complete history for full replay. |
| Layout | Reads the account's latest layout, applies the change, and appends the new layout and format version with an account-scoped compare-and-swap. | Keep the latest per user and all events inside the one-day window. |
| Operation + layout | Uses the same read and conditional append as layout, and stores the original change in the same event. | Same policy as layout. |

Each workload uses one tenant and 100 accounts. All accounts participate in
the first 95% of writes. Only 80 participate in the final 5%. The evaluation
clock puts the boundary at the timestamp of the first recent event. The test
therefore exercises both ways an event can survive compaction. Active accounts
keep their recent interactions and each idle account keeps its last layout.

Write throughput and latency include the read, reducer and CAS where the format
requires them. The first 1,000 real commits warm the process. They count toward
store size and recovery, and timing starts with commit 1,001. Input generation
and the correctness oracle are outside the timing. Compaction uses the public
retention API with a 500-event batch limit. Each domain row has its own
transaction marker, so every deleted row also retires one marker. The
benchmark checks receipt counts and the actual number of surviving rows.

Recovery opens an empty LMDB projection cache and reads each account through
the real scoped keyed read session. Both bounded formats include the two tenant
head reads used to detect a compaction race. Every recovered layout, including
revision, window state, icon positions and stacking order, must equal full
replay of the input through Desktop's reducer. Three fresh caches are used per
measurement. The reported time is the median to recover all 100 accounts.
Database and operating-system caches may already be warm.

A separate phase starts four writers together, each issuing 100 interactions
against one account in another tenant. A rejected CAS rereads state and retries
immediately. Latency includes those retries. The recovered layout is checked
against the operations in actual commit order. The benchmark calls Grain’s store and read-model APIs directly. The write,
compaction and recovery phases run sequentially. HTTP handling, authorization,
UI rendering and simultaneous writer/compactor contention are outside these
measurements.

## Measurement environment

Each scenario ran once in a separate JVM and a fresh disposable database.
Runs were sequential on an Apple M2 Max with 12 logical CPUs and 32 GiB RAM,
using Temurin 21.0.7 and a 2 GiB max heap. SQLite ran natively with JDBC
3.46.1.3. PostgreSQL 17.12 ran in Docker with a two-vCPU, 3.83 GiB Linux VM
and a loopback TCP connection. Compare formats within each backend. The
different deployment paths and ordinary scheduling noise limit comparisons
between engines and small differences between single runs. The fixture uses
Desktop's current two-window, two-icon schema. Larger layouts would write
more data per interaction.

The domain payload column sums the actual length of the stored event data
column for that event type. SQLite and PostgreSQL encode different portions
of the envelope there. Allocated bytes are SQLite page count times page size,
or PostgreSQL total relation size for the events and tenants tables including
their indexes. These figures exclude WAL files and the projection cache.
The raw results include separate activation times, batch latencies, all three
recovery trials and contention percentiles. [Raw measurements](../scripts/benchmarks/desktop-retention-results.edn)

## Reproduce

Use a sibling `grain-example` checkout at `9f0592a`. Run from the Grain root
with Clojure, a JDK and Docker. Each invocation expects a new disposable store.
SQLite creates a temporary file and removes it on exit.

```sh
out=$(mktemp -d)
desktop_bench() {
  clojure -J-Xmx2g -Sdeps '{:paths ["../grain-example/components/desktop-service/src"]}' \
    -M:dev scripts/benchmarks/desktop-retention.clj "$@"
}
for shape in combined operation layout; do
  desktop_bench sqlite "$shape" 20000 "$out/sqlite-$shape.edn"
done
```

For PostgreSQL, create a new local container for the run. The script connects
only to the named benchmark database on the supplied loopback port.

```sh
(
  set -eu
  pg=$(docker run --rm -d -p 127.0.0.1::5432 -e POSTGRES_PASSWORD=desktopbench postgres:17)
  trap 'docker stop "$pg" >/dev/null' EXIT
  until docker exec "$pg" pg_isready -h 127.0.0.1 -U postgres >/dev/null; do sleep 1; done
  address=$(docker port "$pg" 5432/tcp)
  for shape in layout operation combined; do
    docker exec "$pg" createdb -U postgres "desktop_bench_$shape"
    desktop_bench postgres "$shape" 20000 "$out/postgres-$shape.edn" "${address##*:}"
  done
)
```

For the deeper history, run only the combined format with `100000` in place
of `20000` and a separate output path. Use a fresh PostgreSQL container.
[Benchmark source](../scripts/benchmarks/desktop-retention.clj)
