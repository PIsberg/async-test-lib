#!/bin/sh
# Moquette 0.18.2 is not on Maven Central and its JitPack build fails; take the broker from the GitHub release.
set -e
dir="$(dirname "$0")/../../src-cache/moquette"
mkdir -p "$dir/dist"
curl -sSL -o "$dir/bundle.tar.gz" https://github.com/moquette-io/moquette/releases/download/v0.18.2/distribution-0.18.2-bundle.tar.gz
tar -xzf "$dir/bundle.tar.gz" -C "$dir/dist"
