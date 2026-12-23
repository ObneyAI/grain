#!/bin/sh
# Build and install CRoaring, the C Roaring library Grain's read models need on
# Jolt, for systems without a recent package of it. The JVM does not use it.
#
# Usage: sh scripts/install-croaring.sh [PREFIX]   (default /usr/local)
#
# Fetches the pinned release's single-file source, checks it against the
# SHA-256 digests GitHub publishes for that release, compiles it, and installs
# PREFIX/lib/libroaring.so (.dylib on macOS). Needs curl and a C compiler.
set -eu

version=5.6.1
roaring_c=7bd1186b237b73786f0211e59ef8ad5c04803ca5905d726fdcf072df6d1769c8
roaring_h=d5f9263fbd7199882d1156a98256428b3b7a1aba78a1fcdde16790fb7edf3c24

prefix=${1:-/usr/local}
cc=${CC:-cc}
for tool in curl "$cc"; do
  command -v "$tool" >/dev/null 2>&1 || { echo "install-croaring: $tool is required" >&2; exit 1; }
done
case "$(uname -s)" in Darwin) ext=dylib ;; *) ext=so ;; esac

sha256() { if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1; }

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
fetch() {
  curl -fsSL --retry 3 -o "$work/$1" "https://github.com/RoaringBitmap/CRoaring/releases/download/v$version/$1"
  got=$(sha256 "$work/$1")
  [ "$got" = "$2" ] || { echo "install-croaring: $1: expected sha256 $2, got $got" >&2; exit 1; }
}
fetch roaring.c "$roaring_c"
fetch roaring.h "$roaring_h"

"$cc" -O3 -shared -fPIC -o "$work/libroaring.$ext" "$work/roaring.c"
mkdir -p "$prefix/lib"
cp "$work/libroaring.$ext" "$prefix/lib/libroaring.$ext"
echo "installed CRoaring $version: $prefix/lib/libroaring.$ext"
