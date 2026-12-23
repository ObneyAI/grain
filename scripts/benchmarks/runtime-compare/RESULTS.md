# JVM versus Jolt: results, 9 December 2026

> **Correction, 23 December 2026:** the web server figures in every section
> before 23 December are wrong. ApacheBench counted each of the JVM's
> keep-alive requests twice and was itself the bottleneck, and Jolt logged
> every request while the JVM logged none. Use the
> [23 December results](#1m-events-with-schemas-compiled-once-23-december-2026).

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


## Jolt 0.8.35, 16 December 2026

Jolt 0.8.35 includes the fixes Grain was waiting for, so Grain now requires it
and drops the workarounds they replace. All three runs below used 100,000
events on the same machine, on mains power, one after another:

- the JVM, on Grain `cac5cb4`;
- Jolt 0.8.35, on Grain `cac5cb4`;
- Jolt 0.8.34, on Grain `fd1385e`, the commit before, because 0.8.34 cannot
  run `cac5cb4`.

The 0.8.35 column therefore includes both the new Jolt and the removal of
Grain's workarounds. The SQLite event-store rows are the median of three
alternating runs per Jolt version, because the single run showed one outlier
(read-by-tag). The raw results are in
[`results-2026-12-16-jolt-0.8.35.edn`](results-2026-12-16-jolt-0.8.35.edn).

Above 1, "0.8.35 vs 0.8.34" means 0.8.35 is faster, and "JVM faster than
0.8.35 by" means the JVM is faster.

| Component | Benchmark | Unit | JVM | Jolt 0.8.34 | Jolt 0.8.35 | 0.8.35 vs 0.8.34 | JVM faster than 0.8.35 by |
| --- | --- | --- | ---: | ---: | ---: | ---: | ---: |
| command-processor-postgres | process-command | /s | 450.3 | 162.6 | 208.8 | 1.28× | 2.16× |
| command-processor-sqlite | process-command | /s | 3,156 | 972.2 | 935.4 | 0.96× | 3.37× |
| event-model | build-event | /s | 165,427 | 14,029 | 14,350 | 1.02× | 11.53× |
| event-store-postgres | append-batched | /s | 14,698 | 5,422 | 5,341 | 0.99× | 2.75× |
| event-store-postgres | append-single | /s | 554.4 | 123.2 | 247.2 | 2.01× | 2.24× |
| event-store-postgres | head | /s | 4,004 | 2,475 | 3,287 | 1.33× | 1.22× |
| event-store-postgres | read-after-position | /s | 709.1 | 111.7 | 173.7 | 1.55× | 4.08× |
| event-store-postgres | read-all | /s | 105,860 | 27,992 | 31,755 | 1.13× | 3.33× |
| event-store-postgres | read-by-tag | /s | 170.3 | 131.5 | 199.4 | 1.52× | 0.85× |
| event-store-postgres | read-by-type | /s | 138,342 | 28,245 | 31,753 | 1.12× | 4.36× |
| event-store-sqlite | append-batched | /s | 38,736 | 6,294 | 6,944 | 1.10× | 5.58× |
| event-store-sqlite | append-single | /s | 4,612 | 1,174 | 1,281 | 1.09× | 3.60× |
| event-store-sqlite | head | /s | 113,642 | 41,689 | 42,785 | 1.03× | 2.66× |
| event-store-sqlite | read-after-position | /s | 1,956 | 743.6 | 1,056 | 1.42× | 1.85× |
| event-store-sqlite | read-all | /s | 138,621 | 84,152 | 144,780 | 1.72× | 0.96× |
| event-store-sqlite | read-by-tag | /s | 16,199 | 2,270 | 2,570 | 1.13× | 6.30× |
| event-store-sqlite | read-by-type | /s | 142,854 | 83,732 | 115,730 | 1.38× | 1.23× |
| event-tailer | tail-to-pubsub | /s | 104,939 | 54,200 | 86,518 | 1.60× | 1.21× |
| fressian | decode-bulk | /s | 227,903 | 79,396 | 142,369 | 1.79× | 1.60× |
| fressian | decode-event | ns/op | 3,814 | 12,093 | 6,710 | 1.80× | 1.76× |
| fressian | encode-bulk | /s | 169,088 | 74,418 | 99,549 | 1.34× | 1.70× |
| fressian | encode-event | ns/op | 5,508 | 11,044 | 8,170 | 1.35× | 1.48× |
| kv-lmdb | get-random | /s | 780,071 | 268,686 | 292,051 | 1.09× | 2.67× |
| kv-lmdb | put-batched | /s | 1,237,732 | 880,181 | 901,551 | 1.02× | 1.37× |
| kv-lmdb | put-single | /s | 13,612 | 11,233 | 11,971 | 1.07× | 1.14× |
| kv-lmdb | scan-all | /s | 3,380,260 | 2,335,407 | 2,222,402 | 0.95× | 1.52× |
| periodic-task | next-100-every-5-minutes | ns/op | 1,119,347 | 797,057,500 | 37,488,889 | 21.26× | 33.49× |
| periodic-task | next-100-first-monday-ish | ns/op | 1,910,741 | 37,278,481 | 39,401,808 | 0.95× | 20.62× |
| periodic-task | next-100-weekday-mornings | ns/op | 2,704,061 | 36,693,893 | 38,804,654 | 0.95× | 14.35× |
| process | codec | wall s | 21.4 | 34.5 | 33.1 | 1.04× | 1.54× |
| process (postgres) | command-processor | wall s | 226.7 | 616.3 | 480.0 | 1.28× | 2.12× |
| process (sqlite) | command-processor | wall s | 35.7 | 103.9 | 107.9 | 0.96× | 3.02× |
| process | cron | wall s | 24.9 | 27.3 | 24.8 | 1.10× | 1.00× |
| process (postgres) | event-store | wall s | 46.0 | 138.8 | 91.0 | 1.53× | 1.98× |
| process (sqlite) | event-store | wall s | 11.0 | 37.7 | 34.2 | 1.10× | 3.11× |
| process | kv-lmdb | wall s | 2.28 | 2.87 | 2.27 | 1.26× | 1.00× |
| process | probe | wall s | 5.92 | 2.78 | 2.02 | 1.37× | 0.34× |
| process | pubsub | wall s | 4.50 | 9.51 | 9.15 | 1.04× | 2.03× |
| process | read-model | wall s | 20.2 | 91.1 | 80.9 | 1.13× | 3.99× |
| process | seed | wall s | 7.70 | 8.09 | 8.16 | 0.99× | 1.06× |
| process | tailer | wall s | 7.15 | 4.69 | 3.49 | 1.34× | 0.49× |
| process | todo-processor | wall s | 5.54 | 2.79 | 2.18 | 1.28× | 0.39× |
| pubsub | publish-deliver | /s | 109,313 | 128,802 | 120,993 | 0.94× | 0.90× |
| query-processor | process-query-constant | /s | 205,557 | 11,986 | 12,999 | 1.08× | 15.81× |
| query-processor | process-query-read-model | /s | 27,654 | 3,265 | 3,665 | 1.12× | 7.55× |
| read-model | catch-up-keyed | /s | 16,748 | 2,979 | 3,283 | 1.10× | 5.10× |
| read-model | catch-up-ordinary | /s | 148,909 | 83,399 | 125,827 | 1.51× | 1.18× |
| read-model | cold-build-keyed | /s | 27,231 | 5,952 | 6,623 | 1.11× | 4.11× |
| read-model | cold-build-ordinary | /s | 144,144 | 85,709 | 121,966 | 1.42× | 1.18× |
| read-model | page-warm | /s | 6,692 | 1,500 | 1,925 | 1.28× | 3.48× |
| read-model | project-warm | /s | 8,360 | 1,848 | 1,935 | 1.05× | 4.32× |
| read-model | restart-first-page | ms | 0.84 | 1.08 | 0.83 | 1.30× | 0.98× |
| read-model | restart-first-project | ms | 0.71 | 0.91 | 0.85 | 1.08× | 1.19× |
| read-model | value-warm | /s | 28,955 | 5,338 | 6,171 | 1.16× | 4.69× |
| todo-processor | process-all | /s | 89,026 | 58,517 | 81,239 | 1.39× | 1.10× |
| webserver | edn-c32-keepalive | /s | 39,814 | 11,636 | 11,415 | 0.98× | 3.49× |
| webserver | text-c1-keepalive | /s | 10,933 | 2,681 | 2,828 | 1.05× | 3.87× |
| webserver | text-c32-keepalive | /s | 46,173 | 11,155 | 9,884 | 0.89× | 4.67× |
| webserver | text-c32-new-connections | /s | 25,431 | 11,307 | 10,946 | 0.97× | 2.32× |

| Benchmark process | JVM peak MB | 0.8.34 peak MB | 0.8.35 peak MB |
| --- | ---: | ---: | ---: |
| codec | 789.6 | 408.1 | 342.2 |
| command-processor (postgres) | 551.7 | 434.8 | 305.2 |
| command-processor (sqlite) | 549.7 | 446.6 | 374.3 |
| cron | 703.7 | 214.0 | 199.0 |
| event-store (postgres) | 539.9 | 500.4 | 366.0 |
| event-store (sqlite) | 626.0 | 514.8 | 376.6 |
| kv-lmdb | 423.9 | 230.4 | 219.4 |
| probe | 560.1 | 461.7 | 326.3 |
| pubsub | 870.8 | 398.0 | 295.5 |
| read-model | 1,010 | 610.3 | 594.3 |
| seed | 645.6 | 655.5 | 708.5 |
| tailer | 658.6 | 444.4 | 353.0 |
| todo-processor | 571.9 | 462.2 | 349.1 |

What moved:

- Cron's `*/5 * * * *` schedule went from 797 ms to 37 ms for 100 fire times,
  from Jolt's faster time-zone lookups. Its other two schedules are unchanged
  at about 38 ms, 14–21× the JVM.
- Fressian decoding is 1.8× faster, and encoding 1.35×.
- Event reads are 1.1–1.7× faster on both stores. Jolt reads all events from
  SQLite as fast as the JVM.
- On Postgres, single appends doubled and reads by tag reached the JVM's
  rate. These rows are single runs, and Postgres round trips varied by up to
  20% between runs on 10 December, so treat them as approximate.
- Ordinary read-model builds and catch-up, the tailer and the todo processor
  are 1.4–1.6× faster, each within about 1.2× of the JVM.
- Peak memory fell in nearly every benchmark process, by up to 30%.
- Event building (malli validation), keyed read models, the query processor
  and the web server barely changed. They remain 3–16× slower than on the
  JVM.

## 1M events on Jolt 0.8.35, 20 December 2026

Every benchmark that involves events uses 1M of them, on SQLite or PostgreSQL. Each benchmark runs in its own fresh process on each runtime. The harness is in `scripts/benchmarks/runtime-compare/` (`bb run.bb`, then `bb report.bb`); the method is in `README.md` there, and the raw results are in `results-2026-12-20-1m.edn`.

### Setup

| | |
| --- | --- |
| Machine | Apple M2 Max, 12 cores, 32 GB, macOS 15.7, on mains power |
| JVM | OpenJDK 21.0.7, `-Xmx8g`, Clojure CLI 1.12.1 |
| Jolt | v0.8.35 |
| Grain | `5d0bd6c`: RoaringBitmap over CRoaring 5.6.1, jolt-fressian `4aea2d9`, time v0.0.22, db 0.6.0 |
| SQLite | the system's libsqlite3 on Jolt; sqlite-jdbc on the JVM |
| PostgreSQL | 16 (alpine) in Docker Desktop on the same machine |

- **Command processor:** 10,000 commands, timed after 1,000 untimed warm-up commands. Each command does the same work however many came before it, so a larger run measures the same latency.
- **Postgres event store and web server:** the median of three runs, alternating between runtimes. Single runs of these vary by 25% or more. The web server runs had nothing else running, Postgres included.

### Summary

The JVM is still faster in every benchmark, but on Jolt the work that decodes events has nearly caught up:

- **Within 2× of the JVM:**
  - Fressian (1.5–1.7×);
  - bulk SQLite reads (1.2–1.8×);
  - ordinary read-model builds and catch-up (1.2×);
  - the event tailer (1.4×) and the todo processor (1.5×), each over 1M events;
  - LMDB writes (1.0–1.5×), pubsub (1.8×), and the first read after a restart (1.0–1.2×).
- **2–6× slower:**
  - everything on Postgres (1.5–4.0×), where every call is a round trip into Docker;
  - SQLite appends (3.4–5.9×) and reads by tag (3.5×);
  - the command processor (2.7× on Postgres, 4.2× on SQLite);
  - keyed read models (2.7–5.3×) and warm read-model reads (3.8–4.9×);
  - LMDB random reads and scans (2.2–3.7×);
  - the web server (2.5–4.7×).
- **The largest gaps:**
  - query dispatch (17×; 7× for a query that reads a read model);
  - building and validating events (15×), which is mostly malli;
  - cron (14–37×), computing the next 100 fire times.
- **Startup and memory favour Jolt.** A process that loads every benchmarked component starts in 1.7 s on Jolt and 4.9 s on the JVM. Jolt's peak memory is lower in every benchmark process but the SQLite event store, often by half or more: for example 553 MB against 1.7 GB for the read-model run.
- **Jolt's web server holds at about 10,000 requests per second** at 32 clients, whatever the route or keep-alive setting. Its p99 there is 17–39 ms, against 2–3 ms on the JVM.

### Results

| Component | Benchmark | n | JVM | Jolt | Unit | JVM faster by | JVM p50 / p99 | Jolt p50 / p99 |
| --- | --- | ---: | ---: | ---: | --- | ---: | ---: | ---: |
| command-processor-postgres | process-command | 10,000 | 552.5 | 206.2 | /s | 2.7× | 1,468 / 4,945 µs | 4,183 / 11,707 µs |
| command-processor-sqlite | process-command | 10,000 | 4,481 | 1,058 | /s | 4.2× | 196.1 / 812.4 µs | 808.0 / 4,795 µs |
| event-model | build-event | 1,000,000 | 235,488 | 15,266 | /s | 15.4× |  |  |
| event-store-postgres | append-batched | 1,000,000 | 17,536 | 5,682 | /s | 3.1× |  |  |
| event-store-postgres | append-single | 10,000 | 532.2 | 243.8 | /s | 2.2× | 1,583 / 5,438 µs | 3,626 / 10,784 µs |
| event-store-postgres | head | 10,000 | 4,258 | 2,839 | /s | 1.5× | 217.1 / 939.4 µs | 302.0 / 1,350 µs |
| event-store-postgres | read-after-position | 200.0 | 631.7 | 166.1 | /s | 3.8× | 1,394 / 4,475 µs | 5,768 / 11,007 µs |
| event-store-postgres | read-all | 1,021,000 | 126,048 | 31,142 | /s | 4.0× |  |  |
| event-store-postgres | read-by-tag | 2,000 | 669.5 | 212.7 | /s | 3.1× | 1,380 / 3,106 µs | 4,406 / 8,653 µs |
| event-store-postgres | read-by-type | 101,000 | 95,918 | 32,398 | /s | 3.0× |  |  |
| event-store-sqlite | append-batched | 1,000,000 | 36,428 | 6,140 | /s | 5.9× |  |  |
| event-store-sqlite | append-single | 10,000 | 3,982 | 1,188 | /s | 3.4× | 184.7 / 2,013 µs | 706.0 / 5,350 µs |
| event-store-sqlite | head | 10,000 | 112,610 | 42,384 | /s | 2.7× | 8.46 / 12.6 µs | 22.0 / 33.0 µs |
| event-store-sqlite | read-after-position | 200.0 | 1,861 | 1,039 | /s | 1.8× | 523.7 / 1,046 µs | 905.0 / 1,670 µs |
| event-store-sqlite | read-all | 1,021,000 | 169,183 | 130,503 | /s | 1.3× |  |  |
| event-store-sqlite | read-by-tag | 2,000 | 6,285 | 1,818 | /s | 3.5× | 153.4 / 259.7 µs | 509.0 / 1,448 µs |
| event-store-sqlite | read-by-type | 101,000 | 147,261 | 119,987 | /s | 1.2× |  |  |
| event-tailer | tail-to-pubsub | 1,000,000 | 119,518 | 87,655 | /s | 1.4× |  |  |
| fressian | decode-bulk | 1,000,000 | 246,032 | 142,670 | /s | 1.7× |  |  |
| fressian | decode-event |  | 3,803 | 6,616 | ns/op | 1.7× |  |  |
| fressian | encode-bulk | 1,000,000 | 176,348 | 110,488 | /s | 1.6× |  |  |
| fressian | encode-event |  | 5,298 | 7,818 | ns/op | 1.5× |  |  |
| kv-lmdb | get-random | 200,000 | 562,600 | 257,833 | /s | 2.2× | 1.46 / 5.25 µs | 4.00 / 8.00 µs |
| kv-lmdb | put-batched | 1,000,000 | 1,390,798 | 954,093 | /s | 1.5× |  |  |
| kv-lmdb | put-single | 10,000 | 12,825 | 12,502 | /s | 1.0× | 76.3 / 143.0 µs | 79.0 / 131.0 µs |
| kv-lmdb | scan-all | 1,010,000 | 8,648,587 | 2,366,154 | /s | 3.7× |  |  |
| periodic-task | next-100-every-5-minutes |  | 1,054,867 | 39,447,808 | ns/op | 37.4× |  |  |
| periodic-task | next-100-first-monday-ish |  | 1,859,416 | 38,629,192 | ns/op | 20.8× |  |  |
| periodic-task | next-100-weekday-mornings |  | 2,718,169 | 37,740,741 | ns/op | 13.9× |  |  |
| pubsub | publish-deliver | 1,000,000 | 230,232 | 128,165 | /s | 1.8× |  |  |
| query-processor | process-query-constant | 100,000 | 239,732 | 13,914 | /s | 17.2× | 3.42 / 17.0 µs | 63.0 / 87.0 µs |
| query-processor | process-query-read-model | 100,000 | 27,272 | 3,774 | /s | 7.2× | 35.1 / 51.9 µs | 250.0 / 336.0 µs |
| read-model | catch-up-keyed | 10,000 | 17,546 | 3,299 | /s | 5.3× |  |  |
| read-model | catch-up-ordinary | 10,000 | 143,997 | 124,791 | /s | 1.2× |  |  |
| read-model | cold-build-keyed | 1,001,000 | 39,163 | 14,437 | /s | 2.7× |  |  |
| read-model | cold-build-ordinary | 1,001,000 | 145,343 | 126,107 | /s | 1.2× |  |  |
| read-model | page-warm | 2,000 | 7,454 | 1,974 | /s | 3.8× | 120.5 / 309.8 µs | 496.0 / 687.0 µs |
| read-model | project-warm | 10,000 | 8,824 | 1,991 | /s | 4.4× | 103.1 / 281.2 µs | 466.0 / 1,190 µs |
| read-model | restart-first-page |  | 0.76 | 0.90 | ms | 1.2× |  |  |
| read-model | restart-first-project |  | 1.04 | 1.02 | ms | 1.0× |  |  |
| read-model | value-warm | 100,000 | 31,301 | 6,329 | /s | 4.9× | 29.3 / 70.1 µs | 153.0 / 209.0 µs |
| todo-processor | process-all | 1,000,000 | 127,814 | 88,130 | /s | 1.5× |  |  |
| webserver | edn-c32-keepalive | 50,000 | 41,449 | 10,053 | /s | 4.1× | 1.00 / 3.00 ms | 2.00 / 32.0 ms |
| webserver | text-c1-keepalive | 20,000 | 10,734 | 2,700 | /s | 4.0× | 0.00 / 0.00 ms | 0.00 / 1.00 ms |
| webserver | text-c32-keepalive | 100,000 | 45,919 | 9,770 | /s | 4.7× | 1.00 / 2.00 ms | 1.00 / 39.0 ms |
| webserver | text-c32-new-connections | 20,000 | 24,445 | 9,941 | /s | 2.5× | 1.00 / 2.00 ms | 2.00 / 17.0 ms |

#### Benchmark processes

| Benchmark process | JVM wall s | Jolt wall s | JVM peak RSS MB | Jolt peak RSS MB |
| --- | ---: | ---: | ---: | ---: |
| codec | 37.5 | 169.6 | 924.7 | 361.0 |
| command-processor (postgres) | 24.1 | 53.6 | 543.3 | 306.8 |
| command-processor (sqlite) | 6.57 | 11.3 | 547.4 | 372.5 |
| cron | 24.9 | 24.8 | 867.3 | 216.8 |
| event-store (postgres) | 116.4 | 386.7 | 618.0 | 413.8 |
| event-store (sqlite) | 53.1 | 270.3 | 691.0 | 842.5 |
| kv-lmdb | 3.14 | 3.85 | 643.3 | 316.9 |
| probe | 4.90 | 1.66 | 552.2 | 323.2 |
| pubsub | 11.8 | 79.1 | 2,227 | 1,416 |
| read-model | 52.2 | 146.6 | 1,704 | 552.8 |
| seed | 41.3 | – | 799.4 | – |
| tailer | 19.2 | 19.8 | 686.3 | 325.0 |
| todo-processor | 12.3 | 12.3 | 672.5 | 363.4 |

### Since 9 December

On 9 December the same suite ran on Jolt 0.8.34, at 1M commands with no warm-up. The last column is how much faster Jolt is now than then. Between the two runs came Jolt 0.8.35, the faster jolt-fressian and db 0.6.0, and CRoaring for RoaringBitmap.

| Component | Benchmark | JVM faster by, 9 Dec | JVM faster by, now | Jolt speed-up since 9 Dec |
| --- | --- | ---: | ---: | ---: |
| command-processor-postgres | process-command | 3.3× | 2.7× | 1.21× |
| command-processor-sqlite | process-command | 3.7× | 4.2× | 1.29× |
| event-model | build-event | 15.0× | 15.4× | 1.01× |
| event-store-postgres | append-batched | 3.8× | 3.1× | 1.24× |
| event-store-postgres | append-single | 3.2× | 2.2× | 1.45× |
| event-store-postgres | head | 1.8× | 1.5× | 1.17× |
| event-store-postgres | read-after-position | 6.5× | 3.8× | 1.62× |
| event-store-postgres | read-all | 8.6× | 4.0× | 2.12× |
| event-store-postgres | read-by-tag | 4.2× | 3.1× | 1.44× |
| event-store-postgres | read-by-type | 8.6× | 3.0× | 2.16× |
| event-store-sqlite | append-batched | 8.3× | 5.9× | 1.37× |
| event-store-sqlite | append-single | 4.8× | 3.4× | 1.31× |
| event-store-sqlite | head | 2.9× | 2.7× | 1.06× |
| event-store-sqlite | read-after-position | 7.6× | 1.8× | 4.13× |
| event-store-sqlite | read-all | 7.6× | 1.3× | 5.92× |
| event-store-sqlite | read-by-tag | 11.1× | 3.5× | 3.07× |
| event-store-sqlite | read-by-type | 7.8× | 1.2× | 6.50× |
| event-tailer | tail-to-pubsub | 5.4× | 1.4× | 4.25× |
| fressian | decode-bulk | 11.7× | 1.7× | 6.82× |
| fressian | decode-event | 12.1× | 1.7× | 7.02× |
| fressian | encode-bulk | 11.4× | 1.6× | 7.34× |
| fressian | encode-event | 11.6× | 1.5× | 8.09× |
| kv-lmdb | get-random | 2.1× | 2.2× | 0.97× |
| kv-lmdb | put-batched | 1.8× | 1.5× | 0.90× |
| kv-lmdb | put-single | 1.0× | 1.0× | 1.11× |
| kv-lmdb | scan-all | 3.5× | 3.7× | 0.95× |
| periodic-task | next-100-every-5-minutes | 734.8× | 37.4× | 19.36× |
| periodic-task | next-100-first-monday-ish | 20.6× | 20.8× | 0.99× |
| periodic-task | next-100-weekday-mornings | 13.9× | 13.9× | 0.98× |
| pubsub | publish-deliver | 1.7× | 1.8× | 0.91× |
| query-processor | process-query-constant | 16.7× | 17.2× | 1.20× |
| query-processor | process-query-read-model | 10.8× | 7.2× | 1.50× |
| read-model | catch-up-keyed | 8.4× | 5.3× | 1.74× |
| read-model | catch-up-ordinary | 6.3× | 1.2× | 5.29× |
| read-model | cold-build-keyed | 8.6× | 2.7× | 3.27× |
| read-model | cold-build-ordinary | 5.5× | 1.2× | 5.25× |
| read-model | page-warm | 7.6× | 3.8× | 2.18× |
| read-model | project-warm | 4.5× | 4.4× | 1.08× |
| read-model | restart-first-page | 1.5× | 1.2× | 1.85× |
| read-model | restart-first-project | 1.5× | 1.0× | 1.05× |
| read-model | value-warm | 7.7× | 4.9× | 1.67× |
| todo-processor | process-all | 6.0× | 1.5× | 4.20× |
| webserver | edn-c32-keepalive | 3.7× | 4.1× | 0.94× |
| webserver | text-c1-keepalive | 3.9× | 4.0× | 1.03× |
| webserver | text-c32-keepalive | 4.4× | 4.7× | 0.93× |
| webserver | text-c32-new-connections | 2.5× | 2.5× | 0.98× |

The gains are largest where events are decoded: Fressian, SQLite reads, ordinary read models, the tailer and the todo processor are 3–8× faster. Cron's `*/5 * * * *` schedule is 19× faster, from Jolt's time-zone fix. Event building, query dispatch, LMDB, pubsub and the web server moved by 20% or less.

## 1M events with schemas compiled once, 23 December 2026

Every benchmark that involves events uses 1M of them, on SQLite or PostgreSQL. Each benchmark runs in its own fresh process on each runtime. The harness is in `scripts/benchmarks/runtime-compare/` (`bb run.bb`, then `bb report.bb`); the method is in `README.md` there, and the raw results are in `results-2026-12-23-1m.edn`.

### Setup

| | |
| --- | --- |
| Machine | Apple M2 Max, 12 cores, 32 GB, macOS 15.7, on mains power |
| JVM | OpenJDK 21.0.7, `-Xmx8g`, Clojure CLI 1.12.1 |
| Jolt | v0.8.35 |
| Grain | `ad6f0b6`: schemas compiled once, routes expanded once, day-based cron on Jolt |
| SQLite | the system's libsqlite3 on Jolt; sqlite-jdbc on the JVM |
| PostgreSQL | 16 (alpine) in Docker Desktop on the same machine |

- **Command processor:** 10,000 commands, timed after 1,000 untimed warm-up commands. Each command does the same work however many came before it.
- **Postgres event store and web server:** the median of three runs.
- **Web server:** an HTTP/1.1 client on the JVM checks the status and body of every response; none failed. Request logging is off on both runtimes.

### Summary

- **Within 2× of the JVM, or faster:**
  - building and validating events (1.9×);
  - SQLite appends (1.8–2.0×) and reads (1.2–1.7×);
  - the command processor (1.5× on SQLite, 1.7× on Postgres) and Postgres appends (1.3–1.5×);
  - Fressian (1.4–1.7×), pubsub (1.8×) and LMDB writes (1.1–1.7×);
  - ordinary read-model builds and catch-up, the event tailer and the todo processor (1.1–1.2×);
  - cron, where Jolt is 1.3–8× faster than cron-utils on the JVM.
- **2–4× slower:**
  - the web server at 32 clients (2.1–3.2× with keep-alive, 1.4× with a new connection per request) and with one client (2.9×);
  - bulk Postgres reads (3.8–4.0×) and reads after a position (3.5×);
  - keyed read-model builds (2.6×), warm `project` (2.2×) and `page` (3.5×);
  - LMDB random reads and scans (2.3–3.6×), and SQLite `head` (2.8×).
- **The largest gaps:**
  - query dispatch (7.2×; 6.1× for a query that reads a read model);
  - keyed catch-up (5.2×) and warm `value` reads (4.7×).
- **Startup and memory favour Jolt.** A process that loads every benchmarked component starts in 1.3 s on Jolt and 4.9 s on the JVM. Jolt's peak memory is lower in every benchmark process: for example 549 MB against 1.6 GB for the read-model run.
- **Postgres reads by tag are not a reliable comparison.** The JVM's rate ranged from 129 to 289 per second in this run, and was 670 on 20 December.

### Results

| Component | Benchmark | n | JVM | Jolt | Unit | JVM faster by | JVM p50 / p99 | Jolt p50 / p99 |
| --- | --- | ---: | ---: | ---: | --- | ---: | ---: | ---: |
| command-processor-postgres | process-command | 10,000 | 536.7 | 319.5 | /s | 1.7× | 1,597 / 4,613 µs | 2,784 / 7,141 µs |
| command-processor-sqlite | process-command | 10,000 | 3,683 | 2,445 | /s | 1.5× | 170.1 / 2,469 µs | 324.0 / 3,217 µs |
| event-model | build-event | 1,000,000 | 1,187,205 | 613,144 | /s | 1.9× |  |  |
| event-store-postgres | append-batched | 1,000,000 | 25,133 | 18,656 | /s | 1.3× |  |  |
| event-store-postgres | append-single | 10,000 | 523.6 | 341.3 | /s | 1.5× | 1,606 / 4,827 µs | 2,503 / 6,420 µs |
| event-store-postgres | head | 10,000 | 3,921 | 3,129 | /s | 1.3× | 224.3 / 1,274 µs | 297.0 / 1,208 µs |
| event-store-postgres | read-after-position | 200.0 | 727.4 | 205.7 | /s | 3.5× | 1,300 / 2,850 µs | 4,756 / 7,280 µs |
| event-store-postgres | read-all | 1,021,000 | 129,993 | 32,709 | /s | 4.0× |  |  |
| event-store-postgres | read-by-tag | 2,000 | 279.4 | 297.4 | /s | 0.9× | 3,487 / 5,180 µs | 3,143 / 6,076 µs |
| event-store-postgres | read-by-type | 101,000 | 122,531 | 31,855 | /s | 3.8× |  |  |
| event-store-sqlite | append-batched | 1,000,000 | 48,982 | 24,324 | /s | 2.0× |  |  |
| event-store-sqlite | append-single | 10,000 | 4,547 | 2,464 | /s | 1.8× | 167.4 / 1,963 µs | 315.0 / 4,317 µs |
| event-store-sqlite | head | 10,000 | 116,875 | 42,154 | /s | 2.8× | 8.25 / 15.5 µs | 23.0 / 32.0 µs |
| event-store-sqlite | read-after-position | 200.0 | 1,954 | 1,460 | /s | 1.3× | 498.0 / 807.4 µs | 667.0 / 889.0 µs |
| event-store-sqlite | read-all | 1,021,000 | 168,513 | 138,046 | /s | 1.2× |  |  |
| event-store-sqlite | read-by-tag | 2,000 | 6,910 | 4,027 | /s | 1.7× | 140.6 / 227.2 µs | 238.0 / 484.0 µs |
| event-store-sqlite | read-by-type | 101,000 | 143,943 | 119,106 | /s | 1.2× |  |  |
| event-tailer | tail-to-pubsub | 1,000,000 | 106,751 | 89,227 | /s | 1.2× |  |  |
| fressian | decode-bulk | 1,000,000 | 245,530 | 146,046 | /s | 1.7× |  |  |
| fressian | decode-event |  | 3,879 | 6,722 | ns/op | 1.7× |  |  |
| fressian | encode-bulk | 1,000,000 | 174,588 | 108,898 | /s | 1.6× |  |  |
| fressian | encode-event |  | 5,459 | 7,819 | ns/op | 1.4× |  |  |
| kv-lmdb | get-random | 200,000 | 553,963 | 244,902 | /s | 2.3× | 1.46 / 5.79 µs | 4.00 / 8.00 µs |
| kv-lmdb | put-batched | 1,000,000 | 1,835,831 | 1,082,105 | /s | 1.7× |  |  |
| kv-lmdb | put-single | 10,000 | 12,982 | 12,279 | /s | 1.1× | 74.2 / 135.4 µs | 77.0 / 138.0 µs |
| kv-lmdb | scan-all | 1,010,000 | 8,596,790 | 2,420,223 | /s | 3.6× |  |  |
| periodic-task | next-100-every-5-minutes |  | 1,037,869 | 132,559 | ns/op | 0.1× |  |  |
| periodic-task | next-100-first-monday-ish |  | 1,879,191 | 1,498,353 | ns/op | 0.8× |  |  |
| periodic-task | next-100-weekday-mornings |  | 2,697,652 | 1,121,501 | ns/op | 0.4× |  |  |
| pubsub | publish-deliver | 1,000,000 | 223,815 | 124,792 | /s | 1.8× |  |  |
| query-processor | process-query-constant | 100,000 | 464,614 | 64,210 | /s | 7.2× | 1.79 / 7.96 µs | 14.0 / 23.0 µs |
| query-processor | process-query-read-model | 100,000 | 31,816 | 5,183 | /s | 6.1× | 30.5 / 39.8 µs | 184.0 / 257.0 µs |
| read-model | catch-up-keyed | 10,000 | 16,571 | 3,190 | /s | 5.2× |  |  |
| read-model | catch-up-ordinary | 10,000 | 148,116 | 125,453 | /s | 1.2× |  |  |
| read-model | cold-build-keyed | 1,001,000 | 37,848 | 14,548 | /s | 2.6× |  |  |
| read-model | cold-build-ordinary | 1,001,000 | 139,805 | 124,223 | /s | 1.1× |  |  |
| read-model | page-warm | 2,000 | 6,900 | 1,964 | /s | 3.5× | 128.8 / 307.0 µs | 498.0 / 669.0 µs |
| read-model | project-warm | 10,000 | 10,615 | 4,870 | /s | 2.2× | 89.0 / 160.8 µs | 194.0 / 309.0 µs |
| read-model | restart-first-page |  | 0.73 | 0.81 | ms | 1.1× |  |  |
| read-model | restart-first-project |  | 0.97 | 0.44 | ms | 0.5× |  |  |
| read-model | value-warm | 100,000 | 29,421 | 6,206 | /s | 4.7× | 31.5 / 69.2 µs | 156.0 / 210.0 µs |
| todo-processor | process-all | 1,000,000 | 110,330 | 95,766 | /s | 1.2× |  |  |
| webserver | edn-c32-keepalive | 100,000 | 53,881 | 25,138 | /s | 2.1× | 0.36 / 3.64 ms | 0.88 / 6.38 ms |
| webserver | text-c1-keepalive | 20,000 | 14,991 | 5,180 | /s | 2.9× | 0.07 / 0.09 ms | 0.19 / 0.26 ms |
| webserver | text-c32-keepalive | 200,000 | 79,827 | 24,585 | /s | 3.2× | 0.30 / 1.80 ms | 0.99 / 4.47 ms |
| webserver | text-c32-keepalive-100-routes | 200,000 | 77,835 | 24,652 | /s | 3.2× | 0.30 / 1.94 ms | 1.03 / 3.90 ms |
| webserver | text-c32-new-connections | 20,000 | 25,043 | 17,898 | /s | 1.4× | 1.27 / 2.12 ms | 1.45 / 4.28 ms |

#### Benchmark processes

| Benchmark process | JVM wall s | Jolt wall s | JVM peak RSS MB | Jolt peak RSS MB |
| --- | ---: | ---: | ---: | ---: |
| codec | 30.9 | 37.4 | 853.5 | 330.2 |
| command-processor (postgres) | 24.6 | 35.4 | 557.6 | 304.8 |
| command-processor (sqlite) | 7.08 | 5.60 | 556.7 | 330.1 |
| cron | 24.9 | 24.4 | 861.8 | 196.8 |
| event-store (postgres) | 107.5 | 164.7 | 610.2 | 475.0 |
| event-store (sqlite) | 40.6 | 64.6 | 716.6 | 506.7 |
| kv-lmdb | 3.02 | 3.77 | 637.1 | 305.1 |
| probe | 4.91 | 1.29 | 609.0 | 327.5 |
| pubsub | 8.49 | 11.1 | 1,849 | 1,262 |
| read-model | 56.0 | 129.1 | 1,643 | 548.5 |
| seed | 28.3 | – | 621.4 | – |
| tailer | 21.5 | 19.9 | 666.5 | 344.3 |
| todo-processor | 13.6 | 11.6 | 657.4 | 362.3 |

### Since 20 December

Both runs used Jolt 0.8.35 and the same libraries, so the differences come from Grain. Compiling each registered schema once speeds up both runtimes, and Jolt far more, because compiling a malli schema is slow there. Differences of up to about 1.3× in either direction are within the variation between runs. The web server is left out: its earlier figures were wrong.

| Component | Benchmark | JVM faster by, 20 Dec | JVM faster by, now | JVM speed-up | Jolt speed-up |
| --- | --- | ---: | ---: | ---: | ---: |
| command-processor-postgres | process-command | 2.7× | 1.7× | 1.0× | 1.5× |
| command-processor-sqlite | process-command | 4.2× | 1.5× | 0.8× | 2.3× |
| event-model | build-event | 15.4× | 1.9× | 5.0× | 40.2× |
| event-store-postgres | append-batched | 3.1× | 1.3× | 1.4× | 3.3× |
| event-store-postgres | append-single | 2.2× | 1.5× | 1.0× | 1.4× |
| event-store-postgres | head | 1.5× | 1.3× | 0.9× | 1.1× |
| event-store-postgres | read-after-position | 3.8× | 3.5× | 1.2× | 1.2× |
| event-store-postgres | read-all | 4.0× | 4.0× | 1.0× | 1.1× |
| event-store-postgres | read-by-tag | 3.1× | 0.9× | 0.4× | 1.4× |
| event-store-postgres | read-by-type | 3.0× | 3.8× | 1.3× | 1.0× |
| event-store-sqlite | append-batched | 5.9× | 2.0× | 1.3× | 4.0× |
| event-store-sqlite | append-single | 3.4× | 1.8× | 1.1× | 2.1× |
| event-store-sqlite | head | 2.7× | 2.8× | 1.0× | 1.0× |
| event-store-sqlite | read-after-position | 1.8× | 1.3× | 1.0× | 1.4× |
| event-store-sqlite | read-all | 1.3× | 1.2× | 1.0× | 1.1× |
| event-store-sqlite | read-by-tag | 3.5× | 1.7× | 1.1× | 2.2× |
| event-store-sqlite | read-by-type | 1.2× | 1.2× | 1.0× | 1.0× |
| event-tailer | tail-to-pubsub | 1.4× | 1.2× | 0.9× | 1.0× |
| fressian | decode-bulk | 1.7× | 1.7× | 1.0× | 1.0× |
| fressian | decode-event | 1.7× | 1.7× | 1.0× | 1.0× |
| fressian | encode-bulk | 1.6× | 1.6× | 1.0× | 1.0× |
| fressian | encode-event | 1.5× | 1.4× | 1.0× | 1.0× |
| kv-lmdb | get-random | 2.2× | 2.3× | 1.0× | 0.9× |
| kv-lmdb | put-batched | 1.5× | 1.7× | 1.3× | 1.1× |
| kv-lmdb | put-single | 1.0× | 1.1× | 1.0× | 1.0× |
| kv-lmdb | scan-all | 3.7× | 3.6× | 1.0× | 1.0× |
| periodic-task | next-100-every-5-minutes | 37.4× | 0.1× | 1.0× | 297.6× |
| periodic-task | next-100-first-monday-ish | 20.8× | 0.8× | 1.0× | 25.8× |
| periodic-task | next-100-weekday-mornings | 13.9× | 0.4× | 1.0× | 33.7× |
| pubsub | publish-deliver | 1.8× | 1.8× | 1.0× | 1.0× |
| query-processor | process-query-constant | 17.2× | 7.2× | 1.9× | 4.6× |
| query-processor | process-query-read-model | 7.2× | 6.1× | 1.2× | 1.4× |
| read-model | catch-up-keyed | 5.3× | 5.2× | 0.9× | 1.0× |
| read-model | catch-up-ordinary | 1.2× | 1.2× | 1.0× | 1.0× |
| read-model | cold-build-keyed | 2.7× | 2.6× | 1.0× | 1.0× |
| read-model | cold-build-ordinary | 1.2× | 1.1× | 1.0× | 1.0× |
| read-model | page-warm | 3.8× | 3.5× | 0.9× | 1.0× |
| read-model | project-warm | 4.4× | 2.2× | 1.2× | 2.4× |
| read-model | restart-first-page | 1.2× | 1.1× | 1.0× | 1.1× |
| read-model | restart-first-project | 1.0× | 0.5× | 1.1× | 2.3× |
| read-model | value-warm | 4.9× | 4.7× | 0.9× | 1.0× |
| todo-processor | process-all | 1.5× | 1.2× | 0.9× | 1.1× |
