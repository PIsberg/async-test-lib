#!/usr/bin/env bash
# Run right after every Maven cache restore (#890, #2151). Deletes this library's own artifacts of
# the version the checkout builds, so a restored build of that version cannot stand in for the one
# built from this commit if its install is skipped or fails part way. Older versions stay cached:
# japicmp's baseline, the previous release, is among them, and a per-leg fetch from Central is what
# Central answered with 429 (#1570).
#
# A '!~/.m2/repository/se/deversity' line in the cache paths does not do this: actions/cache globs
# with implicitDescendants: false, so ~/.m2/repository is one match archived whole (#2151).
set -euo pipefail

# The root pom's first <version> is the reactor's (WorkflowMavenCacheTest pins that).
version=$(awk -F'[<>]' '/<version>/ { print $3; exit }' pom.xml)
if [ -z "$version" ]; then
  echo "drop-restored-library: no <version> in pom.xml" >&2
  exit 1
fi
rm -rf "$HOME"/.m2/repository/se/deversity/async-test-lib/*/"$version"
echo "drop-restored-library: dropped se.deversity.async-test-lib:*:$version from the restored cache"
