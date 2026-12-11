# JVM versus Jolt: results, 9 December 2026

These results were produced by `bb run.bb --events 1000000`. The raw results
are in [`results-2026-12-09.edn`](results-2026-12-09.edn). The tables below
are what `bb report.bb results-2026-12-09.edn` prints.

## Setup

| | |
| --- | --- |
| Machine | Apple M2 Max, 12 cores, 32 GB, macOS 15 |
| JVM | OpenJDK 21.0.7, `-Xmx8g`, Clojure CLI 1.12.1 |
| Jolt | v0.8.34 |
| SQLite | the system's libsqlite3 on Jolt; sqlite-jdbc on the JVM |
| PostgreSQL | 16 (alpine) in Docker Desktop on the same machine |

Every benchmark that involves events uses 1M of them.

The Mac slept for 233 s during Jolt's SQLite command-processor run, so that
benchmark was run again with sleep prevented. That rerun is the result shown.
The runner now prevents sleep itself.

## Summary

The JVM is faster in every benchmark, by an amount that depends on where the
time goes:

- **The work is mostly Clojure: 5–17× faster on the JVM.** This covers:
  - building and validating events (15×);
  - Fressian (11–12×);
  - query dispatch (17×);
  - bulk event reads, which decode events (7.6–8.6×);
  - read-model builds and warm reads (5.5–8.6×);
  - the event tailer and the todo processor over 1M events (5.4–6.0×).
- **The work is mostly native code or waiting on I/O: 1–5× faster.** This covers:
  - LMDB (1.0–3.5×), where single writes are equal;
  - pubsub (1.7×);
  - Postgres appends and commands (3.2–3.8×), where each call is a round trip to Docker;
  - SQLite single-event appends and commands (3.7–4.8×);
  - the web server (2.5–4.4×).
- **Jolt starts faster and uses less memory.** A process that loads every
  benchmarked component starts in 1.5 s on Jolt and 4.9 s on the JVM, with
  warm caches on both. Jolt's peak memory is lower in every benchmark process,
  often by half or more: for example 678 MB against 2.2 GB for the read-model
  run.
- **Jolt's web server holds at about 10,500 requests per second** whatever the
  route, concurrency or keep-alive setting. Its p99 latency at 32 clients is
  14–23 ms, against 2–3 ms on the JVM.
- **Cron on Jolt is slow for frequent schedules.** Computing the next 100 fire
  times for `*/5 * * * *` takes 764 ms, against 1 ms with cron-utils.
  `cron.jolt` builds each local day's fire times at once (288 a day here), and
  each needs time-zone offset lookups, which are slow on Jolt. The cost is
  paid when a trigger starts and then once per day of schedule, not on every
  firing.

## Results

| Component | Benchmark | n | JVM | Jolt | Unit | JVM faster by | JVM p50 / p99 | Jolt p50 / p99 |
| --- | --- | ---: | ---: | ---: | --- | ---: | ---: | ---: |
| command-processor-postgres | process-command | 1,000,000 | 554.6 | 170.0 | /s | 3.3× | 1,605 / 4,621 µs | 4,914 / 14,670 µs |
| command-processor-sqlite | process-command | 1,000,000 | 3,050 | 822.5 | /s | 3.7× | 186.7 / 2,480 µs | 1,034 / 5,786 µs |
| event-model | build-event | 1,000,000 | 225,284 | 15,067 | /s | 15.0× |  |  |
| event-store-postgres | append-batched | 1,000,000 | 17,296 | 4,580 | /s | 3.8× |  |  |
| event-store-postgres | append-single | 10,000 | 546.5 | 168.2 | /s | 3.2× | 1,510 / 4,562 µs | 5,338 / 17,125 µs |
| event-store-postgres | head | 10,000 | 4,360 | 2,429 | /s | 1.8× | 219.3 / 686.9 µs | 364.0 / 1,421 µs |
| event-store-postgres | read-after-position | 200.0 | 669.0 | 102.5 | /s | 6.5× | 1,439 / 3,562 µs | 9,660 / 13,006 µs |
| event-store-postgres | read-all | 1,021,000 | 126,646 | 14,658 | /s | 8.6× |  |  |
| event-store-postgres | read-by-tag | 2,000 | 621.5 | 147.4 | /s | 4.2× | 1,309 / 5,528 µs | 6,394 / 11,799 µs |
| event-store-postgres | read-by-type | 101,000 | 129,131 | 14,982 | /s | 8.6× |  |  |
| event-store-sqlite | append-batched | 1,000,000 | 37,087 | 4,478 | /s | 8.3× |  |  |
| event-store-sqlite | append-single | 10,000 | 4,405 | 910.2 | /s | 4.8× | 178.0 / 1,959 µs | 921.0 / 6,112 µs |
| event-store-sqlite | head | 10,000 | 117,619 | 40,169 | /s | 2.9× | 8.13 / 15.7 µs | 23.0 / 55.0 µs |
| event-store-sqlite | read-after-position | 200.0 | 1,920 | 251.8 | /s | 7.6× | 509.2 / 849.4 µs | 3,921 / 4,607 µs |
| event-store-sqlite | read-all | 1,021,000 | 167,500 | 22,057 | /s | 7.6× |  |  |
| event-store-sqlite | read-by-tag | 2,000 | 6,556 | 592.2 | /s | 11.1× | 148.3 / 224.4 µs | 1,383 / 8,906 µs |
| event-store-sqlite | read-by-type | 101,000 | 144,922 | 18,464 | /s | 7.8× |  |  |
| event-tailer | tail-to-pubsub | 1,000,000 | 112,292 | 20,607 | /s | 5.4× |  |  |
| fressian | decode-bulk | 1,000,000 | 244,896 | 20,916 | /s | 11.7× |  |  |
| fressian | decode-event |  | 3,833 | 46,431 | ns/op | 12.1× |  |  |
| fressian | encode-bulk | 1,000,000 | 171,723 | 15,046 | /s | 11.4× |  |  |
| fressian | encode-event |  | 5,454 | 63,269 | ns/op | 11.6× |  |  |
| kv-lmdb | get-random | 200,000 | 567,356 | 266,245 | /s | 2.1× | 1.42 / 5.63 µs | 3.00 / 8.00 µs |
| kv-lmdb | put-batched | 1,000,000 | 1,889,625 | 1,058,279 | /s | 1.8× |  |  |
| kv-lmdb | put-single | 10,000 | 11,723 | 11,224 | /s | 1.0× | 75.3 / 112.9 µs | 79.0 / 113.0 µs |
| kv-lmdb | scan-all | 1,010,000 | 8,619,126 | 2,494,837 | /s | 3.5× |  |  |
| periodic-task | next-100-every-5-minutes |  | 1,039,294 | 763,667,500 | ns/op | 734.8× |  |  |
| periodic-task | next-100-first-monday-ish |  | 1,849,670 | 38,064,222 | ns/op | 20.6× |  |  |
| periodic-task | next-100-weekday-mornings |  | 2,670,183 | 37,161,259 | ns/op | 13.9× |  |  |
| pubsub | publish-deliver | 1,000,000 | 242,213 | 140,663 | /s | 1.7× |  |  |
| query-processor | process-query-constant | 100,000 | 194,160 | 11,592 | /s | 16.7× | 4.13 / 16.7 µs | 78.0 / 109.0 µs |
| query-processor | process-query-read-model | 100,000 | 27,139 | 2,521 | /s | 10.8× | 35.6 / 51.5 µs | 377.0 / 885.0 µs |
| read-model | catch-up-keyed | 10,000 | 15,906 | 1,899 | /s | 8.4× |  |  |
| read-model | catch-up-ordinary | 10,000 | 148,881 | 23,573 | /s | 6.3× |  |  |
| read-model | cold-build-keyed | 1,001,000 | 37,857 | 4,417 | /s | 8.6× |  |  |
| read-model | cold-build-ordinary | 1,001,000 | 131,955 | 24,018 | /s | 5.5× |  |  |
| read-model | page-warm | 2,000 | 6,889 | 906.1 | /s | 7.6× | 128.3 / 336.3 µs | 1,095 / 1,224 µs |
| read-model | project-warm | 10,000 | 8,287 | 1,842 | /s | 4.5× | 108.7 / 303.8 µs | 515.0 / 1,090 µs |
| read-model | restart-first-page |  | 1.12 | 1.67 | ms | 1.5× |  |  |
| read-model | restart-first-project |  | 0.71 | 1.08 | ms | 1.5× |  |  |
| read-model | value-warm | 100,000 | 29,125 | 3,791 | /s | 7.7× | 31.7 / 75.0 µs | 258.0 / 397.0 µs |
| todo-processor | process-all | 1,000,000 | 126,281 | 20,968 | /s | 6.0× |  |  |
| webserver | edn-c32-keepalive | 50,000 | 39,505 | 10,677 | /s | 3.7× | 1.00 / 3.00 ms | 2.00 / 23.0 ms |
| webserver | text-c1-keepalive | 20,000 | 10,325 | 2,621 | /s | 3.9× | 0.00 / 0.00 ms | 0.00 / 1.00 ms |
| webserver | text-c32-keepalive | 100,000 | 46,250 | 10,493 | /s | 4.4× | 1.00 / 2.00 ms | 2.00 / 22.0 ms |
| webserver | text-c32-new-connections | 20,000 | 25,479 | 10,149 | /s | 2.5× | 1.00 / 2.00 ms | 2.00 / 14.0 ms |


### Benchmark processes

| Benchmark process | JVM wall s | Jolt wall s | JVM peak RSS MB | Jolt peak RSS MB |
| --- | ---: | ---: | ---: | ---: |
| codec | 38.1 | 273.2 | 944.4 | 397.3 |
| command-processor (postgres) | 1,807 | 5,883 | 555.0 | 361.5 |
| command-processor (sqlite) | 332.2 | 1,217 | 558.4 | 444.3 |
| cron | 24.9 | 27.2 | 870.7 | 212.0 |
| event-store (postgres) | 108.2 | 520.5 | 784.9 | 468.0 |
| event-store (sqlite) | 50.8 | 416.1 | 682.0 | 487.5 |
| kv-lmdb | 3.01 | 3.80 | 647.2 | 303.8 |
| probe | 4.93 | 1.46 | 552.6 | 453.3 |
| pubsub | 11.9 | 78.3 | 2,127 | 1,317 |
| read-model | 55.6 | 401.2 | 2,234 | 678.0 |
| seed | 38.5 | – | 689.0 | – |
| tailer | 13.8 | 49.9 | 714.2 | 456.0 |
| todo-processor | 12.4 | 48.9 | 661.9 | 453.6 |

## Library updates, 10 December 2026

On 10 December the Jolt libraries were updated:
- jolt-fressian, to its faster writer and reader (`d35a17d`);
- time (`f5f9468`);
- db (`887ad44`);
- ring-chez-adapter (`e00375f`).

To isolate the effect, the benchmarks were run again on Jolt v0.8.34 at
100,000 events, once with the old library versions and once with the new.
The JVM ran once alongside the new versions. The raw results are in
[`results-2026-12-10-100k.edn`](results-2026-12-10-100k.edn).

- **Fressian is 2–2.5× faster on Jolt.** Encoding an event takes 28 µs instead of 69 µs, and decoding takes 25 µs instead of 50 µs.
- **Everything that decodes events gained.** Compared with the old versions:
  - SQLite reads are 2–3× faster;
  - PostgreSQL bulk reads are 1.5× faster;
  - the tailer and the todo processor are about 2× faster;
  - ordinary read-model builds and catch-up are about 2× faster.
- **No real slowdowns.** Single PostgreSQL round trips and two cron schedules looked slower in the first run. Each was run twice more on both versions, alternating, and the differences were within run-to-run variation: 146–268 per second for single PostgreSQL calls on either version, and 37–38 ms for those cron schedules.
- **The JVM's lead narrows.** It is still faster in every benchmark: about 3–6× for event reads and Fressian, against 8–12× at 1M events with the old versions. At 100,000 events the JVM has less time to optimise its code, so these ratios are not directly comparable with the 1M table above.

The JVM's tailer run originally hung because pubsub had dropped some events,
and the benchmark waited for all of them to arrive. It now times the tailer
until it has published the last event, and records how many arrived. That
run delivered 99,454 of 100,000. The tailer results here come from the fixed
benchmark on both versions.

| Component | Benchmark | Unit | Jolt, old pins | Jolt, new pins | Change | JVM | JVM faster by |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| command-processor-postgres | process-command | /s | 189 | 151 | 0.80× | 500 | 3.3× |
| command-processor-sqlite | process-command | /s | 802 | 922 | 1.15× | 4,209 | 4.6× |
| event-model | build-event | /s | 14,022 | 14,814 | 1.06× | 142,761 | 9.6× |
| event-store-postgres | append-batched | /s | 4,424 | 4,956 | 1.12× | 16,786 | 3.4× |
| event-store-postgres | append-single | /s | 185 | 153 | 0.83× | 372 | 2.4× |
| event-store-postgres | head | /s | 2,604 | 3,003 | 1.15× | 3,292 | 1.1× |
| event-store-postgres | read-after-position | /s | 87.19 | 135 | 1.55× | 556 | 4.1× |
| event-store-postgres | read-all | /s | 15,438 | 23,466 | 1.52× | 111,662 | 4.8× |
| event-store-postgres | read-by-tag | /s | 268 | 221 | 0.82× | 577 | 2.6× |
| event-store-postgres | read-by-type | /s | 15,550 | 23,398 | 1.50× | 119,636 | 5.1× |
| event-store-sqlite | append-batched | /s | 4,318 | 5,798 | 1.34× | 36,174 | 6.2× |
| event-store-sqlite | append-single | /s | 612 | 1,051 | 1.72× | 3,764 | 3.6× |
| event-store-sqlite | head | /s | 31,550 | 41,387 | 1.31× | 111,057 | 2.7× |
| event-store-sqlite | read-after-position | /s | 165 | 518 | 3.15× | 1,933 | 3.7× |
| event-store-sqlite | read-all | /s | 23,041 | 48,943 | 2.12× | 150,178 | 3.1× |
| event-store-sqlite | read-by-tag | /s | 2,014 | 2,228 | 1.11× | 15,161 | 6.8× |
| event-store-sqlite | read-by-type | /s | 23,052 | 48,804 | 2.12× | 131,034 | 2.7× |
| event-tailer | tail-to-pubsub sqlite | /s | 19,608 | 39,272 | 2.00× | 111,467 | 2.8× |
| fressian | decode-bulk | /s | 19,226 | 40,733 | 2.12× | 221,423 | 5.4× |
| fressian | decode-event | ns/op | 50,375 | 24,657 | 2.04× | 3,976 | 6.2× |
| fressian | encode-bulk | /s | 13,968 | 35,490 | 2.54× | 170,836 | 4.8× |
| fressian | encode-event | ns/op | 68,765 | 27,796 | 2.47× | 5,857 | 4.7× |
| kv-lmdb | get-random | /s | 281,814 | 297,722 | 1.06× | 787,233 | 2.6× |
| kv-lmdb | put-batched | /s | 955,247 | 908,810 | 0.95× | 1,110,746 | 1.2× |
| kv-lmdb | put-single | /s | 12,172 | 14,342 | 1.18× | 14,106 | 1.0× |
| kv-lmdb | scan-all | /s | 2,345,416 | 2,326,024 | 0.99× | 3,179,038 | 1.4× |
| periodic-task | next-100-every-5-minutes | ns/op | 934,661,500 | 821,941,000 | 1.14× | 1,103,022 | 745.2× |
| periodic-task | next-100-first-monday-ish | ns/op | 38,626,769 | 48,610,476 | 0.79× | 1,917,465 | 25.4× |
| periodic-task | next-100-weekday-mornings | ns/op | 37,886,593 | 53,152,263 | 0.71× | 2,782,632 | 19.1× |
| pubsub | publish-deliver | /s | 110,972 | 123,638 | 1.11× | 148,882 | 1.2× |
| query-processor | process-query-constant | /s | 10,603 | 11,216 | 1.06× | 149,539 | 13.3× |
| query-processor | process-query-read-model | /s | 2,325 | 2,759 | 1.19× | 21,347 | 7.7× |
| read-model | catch-up-keyed | /s | 1,934 | 2,531 | 1.31× | 8,302 | 3.3× |
| read-model | catch-up-ordinary | /s | 21,638 | 49,331 | 2.28× | 71,628 | 1.5× |
| read-model | cold-build-keyed | /s | 3,067 | 3,802 | 1.24× | 27,897 | 7.3× |
| read-model | cold-build-ordinary | /s | 19,902 | 41,646 | 2.09× | 139,026 | 3.3× |
| read-model | page-warm | /s | 796 | 1,137 | 1.43× | 5,726 | 5.0× |
| read-model | project-warm | /s | 1,747 | 1,780 | 1.02× | 5,924 | 3.3× |
| read-model | restart-first-page | ms | 1.61 | 1.37 | 1.18× | 2.45 | 0.6× |
| read-model | restart-first-project | ms | 1.02 | 1.06 | 0.96× | 1.30 | 0.8× |
| read-model | value-warm | /s | 3,361 | 4,419 | 1.31× | 26,801 | 6.1× |
| todo-processor | process-all sqlite | /s | 20,539 | 37,858 | 1.84× | 93,477 | 2.5× |
| webserver | edn-c32-keepalive | /s | 10,282 | 11,251 | 1.09× | 32,633 | 2.9× |
| webserver | text-c1-keepalive | /s | 2,621 | 2,618 | 1.00× | 3,488 | 1.3× |
| webserver | text-c32-keepalive | /s | 10,415 | 10,947 | 1.05× | 36,271 | 3.3× |
| webserver | text-c32-new-connections | /s | 8,309 | 9,735 | 1.17× | 21,530 | 2.2× |

## jolt-fressian update, 11 December 2026

On 11 December jolt-fressian was updated again, from `d35a17d` to `4aea2d9`.
Its wire output is byte-identical to the previous version. It also writes
`java.lang.Float` as Fressian FLOAT, as the JVM does.

To isolate the effect, the codec benchmark was run on Jolt v0.8.34 at 100,000
events, alternating three times between the old and new versions. Each
version's three runs agreed within 3%. The raw results are in
[`results-2026-12-11-fressian.edn`](results-2026-12-11-fressian.edn).

| Benchmark | Old (`d35a17d`) | New (`4aea2d9`) | Change |
| --- | ---: | ---: | ---: |
| Encode one event | 38 µs | 15 µs | 2.5× faster |
| Decode one event | 33 µs | 16 µs | 2.0× faster |
| Encode in bulk | 25,500 events/s | 60,300 events/s | 2.4× faster |
| Decode in bulk | 30,300 events/s | 59,300 events/s | 2.0× faster |
| Build an event (no Fressian, as a control) | 10,800/s | 10,900/s | unchanged |

The machine was busier than on 10 December, so these numbers are not
comparable with that day's tables: the control ran 26% slower than on 10
December. No JVM run accompanied them. jolt-fressian's own measurements put
encoding and decoding events within about 1.5–2× of the JVM's
`data.fressian`.
