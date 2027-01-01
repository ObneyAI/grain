# Tenant poller benchmarks

The benchmarks run manually. From the repository root with Java 21, Clojure
CLI, Docker and OpenSSL installed, run

```sh
bash scripts/benchmarks/tenant-poller.sh
```

The script starts a disposable PostgreSQL container on loopback and stops
it on exit. Each run writes logs and a CSV to `artifacts/tenant-poller/`.
Copy that directory before rerunning if you want to compare runs.

- **CPU checks** run the poller and control plane tests with the JVM reporting
  one and 64 processors.
- **Burst and restart** measurements in `sweep.log` cover an unrelated event
  across 80 processors, simulated worker bounds of 4, 8, 12, 16 and 32, and a
  restart during concurrent writes. The restart also runs with a controller.
- **Sustained load** compares adaptive and CPU-based polling in both orders,
  then splits 200 tenants between two pollers sharing one controller. Each
  trial uses a fresh database and the same JVM reporting 12 processors.
  Eight writers offer 5,000 inputs per second for 45 seconds in batches of
  ten. Ten of 80 processors subscribe and one writes an output per input.
  During the middle 15 seconds, ten foreground clients repeatedly hold a
  connection for 20 ms from the same 20-connection pool.

`load.log` shows progress and `results.csv` excludes warm-up. Throughput
includes backlog drain. Checkpoint lag runs from input submission through
checkpoint commit. Connection wait percentages are the share of pool samples
with at least one waiting borrower. Shutdown is timed after drain.

Each measured trial verifies 225,000 inputs, 2,250,000 ordered deliveries,
output IDs, durable checkpoints and clean shutdown. Compare timing results
on similar machines. The offered load is fixed, so these runs do not establish
maximum throughput. The command exits with a nonzero status on a correctness
failure or stall. Timing differences are reported for comparison.
