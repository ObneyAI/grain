#!/usr/bin/env bash
# Run from the Grain checkout. Only the disposable container receives writes.
set -euo pipefail
cd "$(dirname "$0")/../.."
out=artifacts/tenant-poller
mkdir -p "$out"

for cpus in 1 64; do
  clojure -J-XX:ActiveProcessorCount="$cpus" -J-Xmx2g \
    -Sdeps '{:aliases {:poller {:extra-paths ["components/todo-processor-v2/test" "components/control-plane/test"]}}}' \
    -M:dev:poller -e "
    (require '[clojure.test :as test]
             'ai.obney.grain.todo-processor-v2.poller-concurrency-test
             'ai.obney.grain.control-plane.core-test)
    (assert (= $cpus (.availableProcessors (Runtime/getRuntime))))
    (let [result (test/run-tests 'ai.obney.grain.todo-processor-v2.poller-concurrency-test
                                 'ai.obney.grain.control-plane.core-test)]
      (shutdown-agents)
      (when-not (test/successful? result) (System/exit 1)))" \
    2>&1 | tee "$out/cpu-$cpus.log"
done

POSTGRES_PASSWORD=$(openssl rand -hex 24)
export POSTGRES_PASSWORD
container=$(docker run --rm -d -e POSTGRES_PASSWORD -p 127.0.0.1::5432 postgres:16-alpine \
  -c shared_buffers=512MB -c max_wal_size=2GB)
trap 'docker stop -t 5 "$container" >/dev/null' EXIT
for attempt in {1..60}; do
  if docker exec "$container" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then break; fi
  if [[ $attempt == 60 ]]; then echo "PostgreSQL startup timed out" >&2; exit 1; fi
  sleep 1
done
POLLER_PG_PORT=$(docker port "$container" 5432/tcp | cut -d: -f2)
export POLLER_PG_PORT

clojure -J-Xmx1g -M:dev scripts/benchmarks/tenant-poller.clj 2>&1 | tee "$out/sweep.log"
# A clean event history for each trial, with the same JVM across trials.
for trial in warmup adaptive1 cpu1 cpu2 adaptive2 shared; do
  docker exec "$container" createdb -U postgres "$trial"
done
clojure -J-XX:ActiveProcessorCount=12 -J-Xmx3g -M:dev \
  scripts/benchmarks/tenant-poller-load.clj "$out" 2>&1 | tee "$out/load.log"
