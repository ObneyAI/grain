#!/bin/sh
# Build a Jolt application that uses Grain into one executable.
#
#   build.sh <project dir> <main namespace> <output file> [jolt build option ...]
#
# The project needs a :jolt alias (docs/jolt.md). `jolt build` compiles every
# namespace ahead of time, and two libraries Grain uses have forms it cannot
# compile yet, though they load from source:
#
#   amalloy/ring-buffer 1.3.1 (through mulog)  saves *unchecked-math* in a var
#   danlentz/clj-uuid 0.2.0                    calls functions at read time, #=()
#
# Their sources are copied out of their jars with only those forms changed, and
# put ahead of the jars for the build. Nothing in the project is modified.
set -eu

[ $# -ge 3 ] || { sed -n '2,5p' "$0" >&2; exit 2; }
project=$(cd "$1" && pwd) main=$2 out=$3
shift 3
case $out in /*) ;; *) out=$(pwd)/$out ;; esac
jolt=${JOLT:-jolt}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

cd "$project"
# Resolving the project's dependencies fetches the jars.
"$jolt" -A:jolt -P >/dev/null
m2=${MAVEN_REPO:-$HOME/.m2/repository}

# patch <jar> <path in jar> <sed script>
patch() {
  mkdir -p "$work/$(dirname "$2")"
  unzip -p "$m2/$1" "$2" > "$work/original"
  sed -e "$3" "$work/original" > "$work/$2"
  if cmp -s "$work/original" "$work/$2"; then
    echo "build.sh: nothing to change in $2; is this patch still needed?" >&2
    exit 1
  fi
}
patch amalloy/ring-buffer/1.3.1/ring-buffer-1.3.1.jar amalloy/ring_buffer.clj '/\*unchecked-math\*/d'
for f in clj_uuid.clj clj_uuid/bitmop.clj; do
  patch danlentz/clj-uuid/0.2.0/clj-uuid-0.2.0.jar "$f" 's/#=(/(/g'
done
rm "$work/original"

"$jolt" -Sdeps "{:aliases {:grain/build {:extra-paths [\"$work\"]}}}" \
  -A:jolt:grain/build build -m "$main" -o "$out" "$@"
