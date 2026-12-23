#!/bin/sh
# Build the control-plane test node into one executable, run it away from its
# sources, and check that it starts, serves HTTP and joins the control plane.
# Needs the native libraries docs/jolt.md lists, as the executable does, and
# PostgreSQL: PG_HOST, PG_PORT, PG_USER, PG_PASSWORD and PG_DATABASE.
set -eu

here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
node=
stop() {
  [ -z "$node" ] || { kill "$node" 2>/dev/null || true; wait "$node" 2>/dev/null || true; }
  rm -rf "$work"
}
trap stop EXIT

sh "$here/build.sh" "$here/../jolt-node" ai.obney.grain.control-plane-test-base.core "$work/node"

port=${HTTP_PORT:-18099}
cd "$work"
HTTP_PORT=$port NREPL_PORT=${NREPL_PORT:-18098} NODE_HOSTNAME=smoke ./node > node.log 2>&1 &
node=$!

fail() { echo "smoke-test: $1" >&2; tail -40 node.log >&2; exit 1; }

i=0
until curl -fsS "http://127.0.0.1:$port/health" > health 2>/dev/null; do
  i=$((i + 1))
  [ $i -lt 60 ] || fail "the node did not answer within 30 s"
  kill -0 $node 2>/dev/null || fail "the node exited"
  sleep 0.5
done
echo "health: $(cat health)"
grep -q "Node .* started" node.log || fail "the node did not finish starting"
echo "smoke-test: passed"
