#!/bin/sh
# Builds CRoaring, the C Roaring library, as a shared library at $1.
# Usage: sh native/build.sh OUTPUT [WORK_DIR]
# Fetches the pinned release's single-file sources, checks them against the
# SHA-256 digests GitHub publishes for that release, and compiles them with cc.
# The Jolt RoaringBitmap (jolt_host.jolt) binds this library; the JVM uses
# org.roaringbitmap instead, which writes the same portable format.
set -eu

version=5.6.1
roaring_c=7bd1186b237b73786f0211e59ef8ad5c04803ca5905d726fdcf072df6d1769c8
roaring_h=d5f9263fbd7199882d1156a98256428b3b7a1aba78a1fcdde16790fb7edf3c24

out=$1
work=${2:-$(dirname "$0")/croaring-$version}
mkdir -p "$work" "$(dirname "$out")"

sha256() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

for f in roaring.c roaring.h; do
  want=$(if [ "$f" = roaring.c ]; then echo $roaring_c; else echo $roaring_h; fi)
  if [ ! -f "$work/$f" ] || [ "$(sha256 "$work/$f")" != "$want" ]; then
    curl -fsSL -o "$work/$f" "https://github.com/RoaringBitmap/CRoaring/releases/download/v$version/$f"
  fi
  got=$(sha256 "$work/$f")
  if [ "$got" != "$want" ]; then
    echo "CRoaring $f: expected sha256 $want, got $got" >&2
    rm -f "$work/$f"
    exit 1
  fi
done

${CC:-cc} -O3 -shared -fPIC -o "$out" "$work/roaring.c"
echo "built CRoaring $version -> $out"
