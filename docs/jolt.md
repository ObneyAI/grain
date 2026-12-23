# Running Grain on Jolt

[Jolt](https://github.com/jolt-lang/jolt) runs Clojure on Chez Scheme, without
a JVM. A Grain application can start, serve HTTP, append and read events, and
build read models on Jolt from the same source it runs on the JVM. Jolt-only
code lives in `.jolt` files and `:jolt` reader branches, which the JVM does
not load.

Grain needs Jolt 0.8.35 or later, and a few [native libraries](#native-libraries)
installed on the machine.

## Native libraries

On the JVM, Grain's databases arrive as jars. On Jolt, Grain calls their C
libraries, and you install them. Grain never downloads or builds one itself.

| Library | Needed for | Ubuntu / Debian | macOS |
| --- | --- | --- | --- |
| SQLite | either event store: Jolt's database library loads it even when only PostgreSQL is used | `libsqlite3-0` | part of macOS |
| libpq | the PostgreSQL event store and notifier | `libpq5` | `brew install libpq` |
| LMDB | `kv-store-lmdb`, the read-model cache | `liblmdb0` | `brew install lmdb` |
| CRoaring | read models (`read-model-processor-v2`) | `scripts/install-croaring.sh` | `brew install croaring` |

Ubuntu 24.04 packages a CRoaring from 2019, which is too old.
`scripts/install-croaring.sh` builds the release Grain is tested with, after
checking its digest, and installs it under `/usr/local` or the prefix you pass.
It needs `curl` and a C compiler; running Grain does not.

When a library is missing, the application stops as the component that needs it
loads, with an error such as `required native library lmdb not found`. To use
a copy somewhere unusual, name it in a `deps.local.edn` beside the
application's `deps.edn`, with `:darwin` or `:linux`:

```clojure
{:jolt/native [{:name "lmdb" :linux ["/opt/lmdb/lib/liblmdb.so"]}]}
```

In a Dockerfile, a separate stage keeps the compiler out of the image:

```dockerfile
FROM ubuntu:24.04 AS croaring
RUN apt-get update && \
    apt-get install -y --no-install-recommends ca-certificates curl gcc libc6-dev
COPY path/to/grain/scripts/install-croaring.sh /tmp/
RUN sh /tmp/install-croaring.sh /out

FROM ubuntu:24.04
RUN apt-get update && \
    apt-get install -y --no-install-recommends libpq5 liblmdb0 libsqlite3-0
COPY --from=croaring /out/lib/libroaring.so /usr/local/lib/libroaring.so
```

`Dockerfile.cp-test-jolt` is a complete example.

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
                                           :git/sha "887ad44ce5c4081f1966a8234ae7b7a1d8b0e154"}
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
| fressian-util | jolt-fressian, wire-compatible with the JVM, with the same `grain/odt` and `grain/instant` tags and BigDecimal support. |
| kv-store-lmdb | liblmdb through `jolt.ffi` (`core.jolt`, `lmdb.jolt`). The database file format is LMDB's, the same on both runtimes. LMDB conditions raise `ex-info` with `:kv-store/error` (`:map-full`, `:readers-full`) and `:lmdb/rc`. |
| event-store-sqlite-v3 | jolt-lang/db's `next.jdbc` over libsqlite3, through its connection pool with the size HikariCP gets on the JVM (4 by default). Each connection gets the 3000 ms busy timeout and the `foreign_keys` pragma, once, as sqlite-jdbc and HikariCP set them on the JVM. Reads stream row by row. |
| event-store-v3 | Jolt's drivers report no SQLState or SQLite result code, so contention and connection failures are recognised from the error text: SQLite's lock messages, the SQLState in a Postgres error, and libpq's own connection failures, which map to the SQLStates pgjdbc gives them. |
| event-store-postgres-v3 | jolt-lang/db's `next.jdbc` over libpq, through its connection pool, which takes HikariCP's pool options (`maximum-pool-size`, `connection-timeout`, `idle-timeout`, `max-lifetime`) and reports the same pool gauges. Each connection sets libpq's verbose error verbosity once, which puts the SQLState in error text. Reads stream through a cursor. Array parameters bind as vectors. |
| event-notifier-postgres | LISTEN on a jolt-lang/db connection; notifications are read through libpq (`PQconsumeInput`, `PQnotifies`) as soon as they arrive, waiting on the connection's socket with `poll` for up to 100 ms at a time, as pgjdbc's `getNotifications(100)` does on the JVM. |
| periodic-task | A UNIX cron implementation (`cron.jolt`) replaces cron-utils: five fields, lists, ranges, steps, month and day names, day-of-month or day-of-week as in Vixie cron. It accepts the expressions cron-utils' `CronType/UNIX` accepts and gives the same fire times, across daylight-saving transitions too. |
| read-model-processor-v2 | RoaringBitmap over CRoaring, the C Roaring library, through `jolt.ffi` (`jolt_host.jolt`). CRoaring and the Java library share Roaring's portable format, so a bitmap written by one reads in the other; `roaring_bitmap_test.clj` checks it against a sorted set and against bytes written by the Java library, on both runtimes. Key encoding and text search go through `strings.jolt` so keys, their order and search terms match the JVM. Deferred-build ownership reads process start times as the JDK does (`sysctl` on macOS, `/proc` on Linux), to the same millisecond, so JVM and Jolt processes can share an LMDB cache directory. |

## Fibers

A `go` block on Jolt is a fiber. Many fibers share one OS thread, and the
thread can switch between them at any point, not only at a park. Code that
relies on "one thread, one caller" (a `ThreadLocal`, a lock owned by a native
library) is therefore unsafe on a fiber. In Grain:

- an LMDB transaction started from a fiber runs on a thread of its own while
  the fiber waits, which adds a few tens of microseconds;
- the read-model key codec reuses a buffer per thread, but not on a fiber.

## PostgreSQL connection options

On the JVM, HikariCP passes options it does not know to pgjdbc. On Jolt,
the ones libpq has a counterpart for are translated: `:ssl`, `:ssl-mode`,
`:ssl-root-cert`, `:ssl-cert`, `:ssl-key`, `:ssl-password`,
`:channel-binding`, `:application-name`, `:connect-timeout` and `:options`.
As in pgjdbc, `:ssl true` alone means `verify-full`. libpq reads a PEM key,
where pgjdbc reads PKCS-8 DER. Pool settings with no counterpart, such as
`:minimum-idle` and `:pool-name`, are ignored. Any other option fails the
start with an error naming it. The notifier's connection takes the same
options.

## Standalone executables

`scripts/jolt-build/build.sh` builds an application and everything it uses
into one executable, which starts in about half the time `jolt -M:jolt` takes
with warm caches. Throughput is about the same.

```sh
scripts/jolt-build/build.sh path/to/project my.app.main ./my-app
```

It wraps `jolt build`, which cannot yet compile two libraries Grain uses
(ring-buffer and clj-uuid), and changes the forms concerned in copies of their
sources. Options after the output file are passed on.

- The executable needs the same [native libraries](#native-libraries) on its
  host as `jolt` does. `jolt build` lists them.
- With `--opt`, Jolt 0.8.35 breaks functions defined with `definline`: each
  call throws an `ArityException`. Grain uses none; check your own code.
- A namespace that is only required at runtime needs `--include`.

`scripts/jolt-build/smoke-test.sh` builds the control-plane test node this way
and checks that it starts and serves. CI runs it.

## Component tests

```sh
cd scripts/jolt-tests
jolt -M:jolt                 # everything
jolt -M:jolt kv-store-lmdb   # namespaces whose name contains this
```

`src/test_runner.clj` lists the namespaces and the few tests skipped, each with
its reason. The PostgreSQL tests need `PG_EVENT_STORE_TESTS=true` and the `PG_*`
settings the JVM integration tests use.

## Limits

- A Jolt string cannot contain an unpaired surrogate, so the read-model key
  domain on Jolt excludes them; every other string encodes and orders as on
  the JVM.
- On a platform other than macOS and Linux, deferred-build ownership reads
  process start times from `ps`, to the second. Such a Jolt process cannot
  share an LMDB cache directory with JVM processes.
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
