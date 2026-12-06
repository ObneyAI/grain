# SQLite and PostgreSQL on the same Linux host

At 20,000 combined writes, the ratio of median single-writer throughput was
2.3× in SQLite's favor on the shared host. The earlier macOS-to-Docker setup
gave 8.9× at the same workload size. Moving the JVM also changed the resources
and filesystem available to SQLite, so the change in the ratio cannot be
assigned entirely to PostgreSQL networking.

| Interactions | Writers | Store | Trials | Commits/s, median (min–max) | Write p95 (ms) | Compaction (s) | Cold recovery after compaction (ms) |
| ---: | ---: | --- | ---: | ---: | ---: | ---: | ---: |
| 20,000 | 1 | PostgreSQL | 4 | 636 (315–1,021) | 3.42 | 2.45 | 608 |
| 20,000 | 1 | SQLite | 4 | 1,480 (1,258–1,940) | 1.70 | 1.42 | 155 |
| 20,000 | 4 | PostgreSQL | 4 | 1,411 (323–1,641) | 6.81 | 2.47 | 747 |
| 20,000 | 4 | SQLite | 4 | 2,223 (1,942–2,464) | 4.68 | 1.44 | 137 |
| 100,000 | 1 | PostgreSQL | 1 | 1,430 | 0.82 | 54.05 | 242 |
| 100,000 | 1 | SQLite | 1 | 1,574 | 0.76 | 23.02 | 181 |

The p95 column is the median of the per-trial write p95s. Compaction excludes
activation. Recovery covers all 100 accounts and uses the median of three
fresh-cache rebuild times per trial, then the median across trials.

Four writers on distinct accounts increased median throughput for both
engines. SQLite completed 1.6× as many writes per second as PostgreSQL
under that load. PostgreSQL's four trials ranged from 323 to 1,641 commits/s,
so the median has substantial run-to-run uncertainty.

The single pair at 100,000 writes had a throughput ratio of 1.10×. SQLite
compacted that history in 23 s and PostgreSQL in 54 s. Each retired 94,980
records and their transaction markers and recovered the same layouts. The
difference between workload depths and the spread at 20,000 writes make a
single engine-wide speed multiplier a poor basis for sizing. These trials
cover one tenant and separately timed write, compaction and recovery phases.
Production sizing would also depend on concurrent tenants, the proportion of
reads and writes, simultaneous compaction, and the available disk.
[Per-trial measurements](../scripts/benchmarks/desktop-retention-matched-results.edn)

## What the comparison measures

These runs measure Grain's combined Desktop event (the operation and the
resulting layout). Every interaction gets its own transaction. A PostgreSQL
commit includes Grain's tenant lock, predecessor check, domain event and
transaction marker. SQLite uses its write queue and the same conditional
append contract. The client uses the public store and projection APIs in both
cases.

- The application and both databases shared one ARM64 Linux VM with two vCPUs
  and 3.83 GiB RAM. PostgreSQL used TCP loopback inside the VM. Both database
  directories and LMDB projection caches used Docker volumes on the same
  ext4 device.
  Other development services shared the VM, so trial ranges matter.
- The client used Temurin 21.0.13.1 and a 2 GiB maximum heap for both stores.
  PostgreSQL was 17.12 and SQLite JDBC was 3.46.1.3. PostgreSQL had
  `fsync`, `synchronous_commit` and `full_page_writes` enabled. SQLite 3.46.1
  reported WAL journal mode and `synchronous=FULL` on a Grain connection. The benchmark
  used Desktop source from commit `9f0592a` of the sibling repository.
- Each trial used a fresh JVM, database and projection caches. At 20,000
  interactions we paired the engines four times per writer configuration and
  reversed which engine ran first in successive pairs. Only one workload ran
  at a time. One additional 100,000-interaction pair used a single writer.
- One tenant held 100 accounts. The four-writer workload gave each writer 25
  distinct accounts, preserving order within each account. Each phase waited
  for all four writers before starting the next. This preserved the age cutoff
  and allowed the harness to check that independent accounts produced zero CAS
  conflicts. The original single-account contention test is a separate phase.
- Timings exclude the first 1,000 commits. Before and after compaction, the
  harness rebuilt each of the 100 layouts from a fresh projection cache and
  compared the complete state with full operation replay. Cold recovery refers
  to the projection cache. The database and OS caches could be warm.

## Reproduce

Use the [existing benchmark setup](desktop-retention-benchmark.md#reproduce)
with the client and PostgreSQL inside one Linux host. Keep both data directories
and the JVM temporary directory on persistent storage of the same class.
The original classpath needs Grain sources, the pinned Desktop source and
Grain's dev dependencies. Run the following from the Grain root inside Linux.

```sh
clojure -J-Xmx2g -J-Djava.io.tmpdir=/benchdata \
  -Sdeps '{:paths ["../grain-example/components/desktop-service/src"]}' \
  -M:dev scripts/benchmarks/desktop-retention.clj \
  postgres combined 20000 /tmp/pg-four.edn 5432 --four-writers
```

For SQLite use `sqlite` in the backend position and a different output file.
Omit `--four-writers` for the single-writer case. Prepare a fresh disposable
`desktop_bench_combined` PostgreSQL database before every trial. The public
benchmark always checks for an empty store. Keep PostgreSQL running during
the SQLite trials as well. [Benchmark source](../scripts/benchmarks/desktop-retention.clj)
