#!/usr/bin/env bash
# Run right after every Maven cache restore (#890, #2151). Deletes every version of this library's
# artifacts that a build installed rather than downloaded, so a restored build cannot stand in for
# the one built from this commit if its install is skipped or fails part way, nor be compared
# against as japicmp's baseline once the pom moves past it. A release tag's build, and a main
# from before #2130, built the released number, so a cached copy of a version number is not
# necessarily the release. A version Maven fetched from Central stays cached.
#
# Maven records where each file came from in _remote.repositories: "<file>><repository id>=" for a
# download (central, or central-<hash>), "<file>>=" with an empty id for a local install. A directory
# with an install line, or with no record at all, goes. Gradle's publishToMavenLocal writes no record
# of its own, so no job that restores this cache may run it (WorkflowMavenCacheTest).
#
# A '!~/.m2/repository/se/deversity' line in the cache paths does not do this: actions/cache globs
# with implicitDescendants: false, so ~/.m2/repository is one match archived whole (#2151).
set -euo pipefail

group="$HOME/.m2/repository/se/deversity/async-test-lib"
if [ ! -d "$group" ]; then
  echo "drop-restored-library: no se.deversity.async-test-lib in the local repository (a cache miss restores none)"
  exit 0
fi
dropped=0
for dir in "$group"/*/*/; do
  [ -d "$dir" ] || continue
  marker="$dir/_remote.repositories"
  if [ ! -f "$marker" ] || grep -Eq '>=[[:space:]]*$' "$marker"; then
    rm -rf "$dir"
    dropped=$((dropped + 1))
  fi
done
echo "drop-restored-library: dropped $dropped locally built version director(ies) of se.deversity.async-test-lib"
