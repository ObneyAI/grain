#!/bin/sh
# Install the Jolt release Grain is tested with, verified against its pinned
# digest, on Linux. Used by CI and Dockerfile.cp-test-jolt.
#
# Usage: sh scripts/install-jolt.sh [PREFIX]   (default /usr/local)
set -eu

version=0.8.35
prefix=${1:-/usr/local}
case "$(uname -m)" in
  x86_64) arch=x86_64 digest=774b9df94720c9949cd8c3a4587c620b8d18098df4c29ff9a61dbb41f49e620f ;;
  aarch64|arm64) arch=aarch64 digest=b705d7c0d476b6ac345258476e76c44db3741f0aa2a67cab256f8fa9c1dc2d72 ;;
  *) echo "no Jolt digest pinned for $(uname -m)" >&2; exit 1 ;;
esac

name=jolt-v${version}-${arch}-linux
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
curl -fsSL --retry 3 -o "$work/jolt.tgz" \
  "https://github.com/jolt-lang/jolt/releases/download/v${version}/${name}.tar.gz"
echo "$digest  $work/jolt.tgz" | sha256sum -c - >/dev/null
mkdir -p "$prefix/lib/jolt" "$prefix/bin"
tar xzf "$work/jolt.tgz" -C "$prefix/lib/jolt"
ln -sf "$prefix/lib/jolt/$name/jolt" "$prefix/bin/jolt"
"$prefix/bin/jolt" --version
