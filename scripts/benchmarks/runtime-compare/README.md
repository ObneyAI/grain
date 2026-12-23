# JVM versus Jolt benchmarks

The same benchmark code runs on the JVM and on [Jolt](../../../docs/jolt.md).
Each benchmark runs in its own fresh process, so one benchmark cannot warm up
or slow down another. Every result names the runtime that produced it.

## Running

```sh
cd scripts/benchmarks/runtime-compare
bb run.bb --out results.edn --events 1000000 --work /tmp/grain-bench
bb report.bb results.edn
```

`run.bb` needs:

- Docker, for a PostgreSQL 16 container on `127.0.0.1:5436`. The script starts
  `grain-bench-pg` if it isn't already running.
- The Clojure CLI.
- Jolt, with the native libraries [`docs/jolt.md`](../../../docs/jolt.md#native-libraries) lists.

On macOS, Homebrew's libpq is keg-only. The runner sets
`DYLD_FALLBACK_LIBRARY_PATH` for Jolt to `/opt/homebrew/opt/libpq/lib`.

`run.bb` options:

| Option | Effect |
| --- | --- |
| `--only a,b` | Run only these benchmarks. |
| `--runtimes jvm` | Run on one runtime only. |
| `--backends sqlite` | Run the event-store and command-processor benchmarks on one store only. |
| `--events N` | Scale every event count to `N`. |
| `--commands N` | Run the command-processor benchmarks with `N` commands instead of the event count. |

One benchmark can also be run by hand:

```sh
clojure -M:jvm -m bench.main event-store '{:backend :sqlite :sqlite-file "/tmp/es.db"}' out.edn
jolt -M:jolt -m bench.main event-store '{:backend :sqlite :sqlite-file "/tmp/es.db"}' out.edn
```

## What is measured

Unless a count is given, event counts are 1,000,000. The benchmark events are
spread over 100,000 items, with ten event types sharing one schema. Each
event carries an `[:item id]` tag. Item IDs are deterministic, so both
runtimes see the same data.

| Benchmark | Component | Measures |
| --- | --- | --- |
| `codec` | event-store-v3, fressian-util | Building 1M events with `->event`, which validates its arguments with malli. Fressian encode and decode of 1M stored events, as bulk rates and as a single-event microbenchmark. |
| `event-store` | event-store-v3 on SQLite and on PostgreSQL | 1M events appended in batches of 1,000, timing only `append`. Then 10,000 single-event appends on top. Then reads: everything, one type in ten, one item by tag, the newest 100 after a position, and `head`. |
| `read-model` | read-model-processor-v2, query-processor | Over a SQLite store holding the seeded 1M events. Cold builds of a keyed model with 100,000 keys and an index, and of an ordinary model. Warm `value`, `page` and `project` reads, and `process-query` with and without a read-model read. Catching up after 10,000 new events. A restart that reads from LMDB with an empty L1. |
| `tailer` | event-tailer, pubsub | The seeded 1M events published to pubsub from the first event, until the tailer has published the last. pubsub drops events when it is overloaded, by design, so the number delivered is recorded beside the rate. |
| `todo-processor` | todo-processor-v2 | The seeded 1M events through a polling processor whose handler does nothing, with one checkpoint per batch. |
| `command-processor` | command-processor-v2 on SQLite and on PostgreSQL | 1M commands, one after another. Each is validated, handled and appends one event. |
| `kv-lmdb` | kv-store-lmdb | 1M 100-byte values written in batches of 1,000, 10,000 single writes, 200,000 random reads, and a full scan. |
| `pubsub` | pubsub | 1M events through one topic to one subscriber, with at most 512 in flight. pubsub's input buffer slides, so a publisher further ahead would lose messages. |
| `cron` | periodic-task | Parsing a cron expression and computing its next 100 fire times. This uses cron-utils on the JVM and `cron.jolt` on Jolt. |
| `webserver` | webserver | Requests to a plain-text route and an EDN route, at concurrency 1 and 32, with and without keep-alive, and with 100 further routes. The load comes from `bench.load`, an HTTP/1.1 client on the JVM that checks the status and body of every response and records failures. Request logging is off on both runtimes. This is Jetty on the JVM and ring-chez-adapter on Jolt. |
| `probe` | all of the above | Time to start a process that loads every benchmarked component, and its peak memory. |

The tailer, todo-processor and read-model benchmarks each start from a fresh
copy of one seeded SQLite database. The seed is written once, by the JVM;
Grain's SQLite format is the same on both runtimes.

For each benchmark process, the runner also records wall time and peak
resident memory, from `/usr/bin/time -l`.

## Reading the results

- **Throughput** results (`:per-second`) cover the whole bulk run.
- **Latency** results time each call and report calls per second, p50, p99
  and maximum.
- **Microbenchmarks** warm up for 3 s, then report the median of five 1 s
  samples.
- The JVM runs with `-Xmx8g`. Its bulk figures include JIT warm-up, which is
  small at 1M events.
- Jolt compiles ahead of time and caches compiled code. Startup figures assume
  warm caches on both runtimes: Jolt's compile cache and the Clojure CLI's
  classpath cache.
- PostgreSQL runs in Docker. On macOS every query crosses the Docker VM's
  network, which adds about 1 to 2 ms to each round trip on both runtimes.
- These benchmarks only measure; they don't change any component's behaviour,
  so no Allium contract applies to them.
