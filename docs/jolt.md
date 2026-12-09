# Running Grain on Jolt

[Jolt](https://github.com/jolt-lang/jolt) runs Clojure on Chez Scheme, without
a JVM. A Grain application can start, serve HTTP, append and read events, and
build read models on Jolt from the same source it runs on the JVM. Jolt-only
code lives in `.jolt` files and `:jolt` reader branches, so the JVM build is
unchanged.

## Running an application

Jolt loads a library's Clojure source from the same `deps.edn` coordinates
the JVM uses, but not its Java classes. An application therefore runs on Jolt
through an alias that:

1. adds the `grain-jolt` project, which brings the Jolt libraries Grain's
   components need (HTTP server, native SQLite and PostgreSQL, Fressian,
   `java.time`, `clojure.spec`);
2. replaces the JVM-only libraries in its dependency tree with their Jolt
   ports, with `:override-deps`.

```clojure
:jolt {:override-deps
       {;; next.jdbc's API over native SQLite and PostgreSQL drivers
        com.github.seancorfield/next.jdbc {:git/url "https://github.com/jolt-lang/db.git"
                                           :git/sha "f40d41d99bbd26c91fe1b1cb19d0408ff9f0f8b1"}
        ;; used by clj-uuid
        org.clj-commons/primitive-math {:git/url "https://github.com/jolt-lang/primitive-math.git"
                                        :git/sha "aec7c147d6b88bd7bf5d1000ac46c47eeab8a9ee"}
        org.clojure/tools.logging {:git/url "https://github.com/jolt-lang/logging.git"
                                   :git/sha "c5011343e03e9e92ccacb85fe22f3544a89d3472"}
        com.brunobonacci/mulog {:git/url "https://github.com/jlt-commons/mulog.git"
                                :git/sha "bad02275597f0d40bdaa3ccfc8c6786529aa88ec"}
        ;; only when the application uses aws-api (with aws-api-jolt below)
        com.cognitect.aws/api {:mvn/version "0.8.847"
                               :exclusions [org.clojure/tools.logging]}}
       :extra-deps {obneyai/grain-jolt {:local/root "path/to/grain/projects/grain-jolt"}
                    io.github.jlt-commons/aws-api-jolt {:git/url "https://github.com/jlt-commons/aws-api-jolt.git"
                                                        :git/sha "566220d3c53e695845c28a2cb77607c1fb6ff28d"}}
       :main-opts ["-m" "my.app.main"]}
```

Then `jolt -M:jolt`. An application that depends on Grain through git
coordinates also overrides those coordinates to a checkout that contains this
support.

Set `GRAIN_LOG_LEVEL` (`TRACE` … `ERROR`, default `INFO`) to control the
Pedestal and SLF4J log lines the Jolt webserver prints.

## Conventions

- **Jolt-only files.** A `foo.jolt` next to `foo.clj` replaces it on Jolt and
  is invisible to the JVM. Use it when a namespace is mostly host-specific.
- **Reader conditionals.** Jolt reads both `:jolt` and `:clj` branches and
  takes the first that matches, so `:jolt` always comes first:
  `#?(:jolt … :clj …)`. Use a `.cljc` file when only a few forms differ.
- **Missing Java classes.** A component that needs a JDK or library class
  Jolt lacks registers a stand-in in a `.jolt` namespace and names the class
  under `:jolt/provides` in its `deps.edn`. Jolt loads that namespace on the
  first reference to the class.
- **Strings.** Jolt strings are indexed by code point; the JVM's by UTF-16
  code unit. `.length`, `.charAt` and `String(int[], int, int)` differ. Code
  whose output depends on UTF-16 units (the read-model key codec, text diffs)
  goes through a helper with a Jolt implementation.

## What each component does on Jolt

| Component | On Jolt |
| --- | --- |
| webserver | Pedestal's interceptor chain on ring-chez-adapter, one fiber per connection, instead of Jetty. Pedestal's metrics, tracing and SLF4J are stubbed (`jolt/pedestal_host.jolt`). SSE streams are written as chunked bodies. |
| datastar | Closed-channel checks read core.async's channel record, as Jolt's core.async has no `closed?` protocol method. |
| schema-util | `::channel` validates against core.async's `ReadPort`. |
| fressian-util | jolt-fressian, wire-compatible with the JVM, with the same `grain/odt` and `grain/instant` tags and BigDecimal support. |
| kv-store-lmdb | liblmdb through `jolt.ffi` (`core.jolt`, `lmdb.jolt`). The database file format is LMDB's, the same on both runtimes. A system liblmdb is used when present; otherwise the `lmdb-native` task extracts the platform build from lmdbjava's native jar, the library the JVM loads, on first use. LMDB conditions raise `ex-info` with `:kv-store/error` (`:map-full`, `:readers-full`) and `:lmdb/rc`. |
| event-store-sqlite-v3 | jolt-lang/db's `next.jdbc` over libsqlite3, through its connection pool with the size HikariCP gets on the JVM (4 by default). Each connection gets the 3000 ms busy timeout and the `foreign_keys` pragma, once, as sqlite-jdbc and HikariCP set them on the JVM. Reads stream row by row. |
| event-store-v3 | Jolt's drivers report no SQLState or SQLite result code, so contention and connection failures are recognised from the error text: SQLite's lock messages, the SQLState in a Postgres error, and libpq's own connection failures, which map to the SQLStates pgjdbc gives them. |
| event-store-postgres-v3 | jolt-lang/db's `next.jdbc` over libpq, through its connection pool, which takes HikariCP's pool options (`maximum-pool-size`, `connection-timeout`, `idle-timeout`, `max-lifetime`) and reports the same pool gauges. Each connection sets libpq's verbose error verbosity once, which puts the SQLState in error text. Reads stream through a cursor. Array parameters bind as vectors. |
| event-notifier-postgres | LISTEN on a jolt-lang/db connection; notifications are read through libpq (`PQconsumeInput`, `PQnotifies`) as soon as they arrive, waiting on the connection's socket with `poll` for up to 100 ms at a time, as pgjdbc's `getNotifications(100)` does on the JVM. |
| periodic-task | A UNIX cron implementation (`cron.jolt`) replaces cron-utils: five fields, lists, ranges, steps, month and day names, day-of-month or day-of-week as in Vixie cron. It accepts the expressions cron-utils' `CronType/UNIX` accepts and gives the same fire times, across daylight-saving transitions too. |
| read-model-processor-v2 | RoaringBitmap, `java.util.HexFormat` and `ThreadLocalRandom` stand-ins (`jolt_host.jolt`). The RoaringBitmap stand-in keeps Roaring's array and bitset containers (arrays grow in place; small sets combine by sorted merge), reads and writes Roaring's portable format, and produces the same bytes as the JVM for bitmaps without run containers; `roaring_bitmap_test.clj` checks it against Roaring on both runtimes. Key encoding and text search go through `strings.jolt` so keys, their order and search terms match the JVM. Deferred-build ownership reads process start times as the JDK does (`sysctl` on macOS, `/proc` on Linux), to the same millisecond, so JVM and Jolt processes can share an LMDB cache directory. |

## Limits

- A Jolt string cannot contain an unpaired surrogate, so the read-model key
  domain on Jolt excludes them; every other string encodes and orders as on
  the JVM.
- On a platform other than macOS and Linux, deferred-build ownership reads
  process start times from `ps`, to the second. Such a Jolt process cannot
  share an LMDB cache directory with JVM processes.
- Jolt 0.8.34 evaluates the arguments of a constructor or instance-method
  call right to left; function and static-method calls are left to right as
  in Clojure. `(UUID. (.getLong in) (.getLong in))` swaps the halves. Bind
  side-effecting arguments in a `let` before an interop call.
- A self-call inside a `defn` is direct on Jolt, where the JVM goes through
  the var, so `with-redefs` of that var does not see it. Call through the var
  (`(#'f …)`) where tests observe a function's inner calls.
- PostgreSQL needs libpq. On macOS Homebrew installs it keg-only, so point
  the loader at it: `DYLD_FALLBACK_LIBRARY_PATH=$(brew --prefix libpq)/lib`. macOS drops `DYLD_*` variables when
  it starts a system binary such as `nohup` or `env`, so set the variable in
  the shell that runs `jolt` itself.
- mulog's `:console-json` publisher (mulog-adv-console) needs Jackson, which
  Jolt lacks; use `:console` or another publisher.

## Live scenario suite

`scripts/live-test.clj` runs three control-plane nodes in Docker against one
PostgreSQL and drives them over nREPL: work distribution, graceful and hard
failover, scaling, a PostgreSQL restart, a network partition, periodic-task
deduplication, tenant routing, retention, tailing and read-model caching. With
`CP_TEST_RUNTIME=jolt` the nodes run on Jolt instead of the JVM; the runner
itself stays on the JVM.

```sh
CP_TEST_RUNTIME=jolt clojure -M:dev scripts/live-test.clj
```

The Jolt node is `bases/control-plane-test-base` resolved through
`scripts/jolt-node/deps.edn` and built by `Dockerfile.cp-test-jolt`. Jolt's
nREPL server binds loopback only, so the image publishes it with socat.
