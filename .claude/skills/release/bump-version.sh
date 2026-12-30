#!/usr/bin/env bash
# Bump the async-test-lib version across every file that pins it.
#
#   bash .claude/skills/release/bump-version.sh 1.7.0
#
# Two passes:
#   1. Allowlisted files  — rewrite the current version only where it is a PIN
#                           (<version>, <*.version>, an async-test-* module coordinate, or
#                           asyncTestVersion). Prose that merely mentions the version is
#                           reported, never rewritten: this pass used to be a blind
#                           s/CURRENT/NEW/g, which moved "since 1.7.0" notes onto the new
#                           release and reattributed the broken 1.7.0-RC jars to RCs that
#                           never existed. A surviving PIN is a hard error; surviving prose
#                           is printed for a human to judge.
#   2. (gone)             — examples/ used to carry 300 pins of their own, realigned here by
#                           pattern. They now inherit <async-test.version> from versions/pom.xml,
#                           which pass 1 rewrites, and SatelliteVersionsTest fails the build if
#                           any satellite pins a version again or if versions/pom.xml disagrees
#                           with the reactor version.
#
# docs/CHANGELOG.md and docs/CHANGELOG-ARCHIVE.md are never touched — their version headings are history. Prose stating a
# minimum version ("requires 1.7.0+") is a floor, not a pin, and is also left alone.

set -euo pipefail

NEW="${1:-}"
if [[ -z "$NEW" ]]; then
  echo "usage: bump-version.sh <new-version>" >&2
  exit 2
fi

if [[ ! "$NEW" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-RC[0-9]+|-SNAPSHOT)?$ ]]; then
  echo "error: '$NEW' is not a valid version (expected X.Y.Z, X.Y.Z-RCn, or X.Y.Z-SNAPSHOT)" >&2
  exit 2
fi

REPO_ROOT="$(git rev-parse --show-toplevel)"
cd "$REPO_ROOT"

CURRENT="$(sed -n 's|^[[:space:]]*<version>\(.*\)</version>.*|\1|p' pom.xml | head -1)"
if [[ -z "$CURRENT" ]]; then
  echo "error: could not read current version from pom.xml" >&2
  exit 1
fi

if [[ "$CURRENT" == "$NEW" ]]; then
  echo "error: pom.xml is already at $NEW — nothing to bump" >&2
  exit 1
fi

if git rev-parse -q --verify "refs/tags/v$NEW" >/dev/null; then
  echo "error: tag v$NEW already exists" >&2
  exit 1
fi

ALLOWLIST=(
  pom.xml
  # The reactor modules pin the parent by version; miss one and Maven resolves the
  # PREVIOUS parent from Central instead of the one being released.
  async-test-lib/pom.xml
  async-test-agent/pom.xml
  async-test-analysis/pom.xml
  # gradle.properties is deliberately absent: build.gradle.kts reads the version out of
  # pom.xml, so there is nothing to bump there.
  # The library version every build outside the reactor resolves: the examples, both consumer
  # fixtures, the corpus. Their poms inherit it and their Gradle builds read it, so this one
  # <async-test.version> replaces the ~300 pins those builds used to carry. Leave it behind and
  # each of them resolves the PREVIOUS release from Central instead of the build CI just published.
  versions/pom.xml
  # The fixtures' own <version>, and the language modules' <parent><version>.
  consumer-fixture/pom.xml
  consumer-fixture-langs/pom.xml
  consumer-fixture-langs/kotlin/pom.xml
  consumer-fixture-langs/kotlin-modulepath/pom.xml
  consumer-fixture-langs/groovy/pom.xml
  consumer-fixture-langs/scala/pom.xml
  consumer-fixture-langs/clojure/pom.xml
  consumer-fixture-langs/quickstart/pom.xml
  consumer-fixture-langs/quickstart-plugin/pom.xml
  README.md
  # These docs carry install snippets like README.md; they sat outside the
  # allowlist until 1.9.1 and drifted three releases (pins said 1.6.0).
  docs/USAGE.md
  docs/QUICK_REFERENCE.md
  docs/DISTRIBUTION.md
  skills/async-test-lib/SKILL.md
  # corpus-eval's own <version>. The library version it measures comes from versions/pom.xml
  # above; before that moved there, a pin left behind here would have measured the last release
  # while reporting on this one.
  corpus-eval/pom.xml
)

# Main carries the next -SNAPSHOT between releases (#2130), so a local install never writes a jar
# under a coordinate Central already serves. The files a user copies from keep naming the last
# release meanwhile: a -SNAPSHOT target leaves them alone, and a release made from a -SNAPSHOT
# moves them from the release README's install snippet names rather than from the reactor version.
USER_FACING=(README.md docs/USAGE.md docs/QUICK_REFERENCE.md docs/DISTRIBUTION.md skills/async-test-lib/SKILL.md)
LAST_RELEASE=""
if [[ "$CURRENT" == *-SNAPSHOT && "$NEW" != *-SNAPSHOT ]]; then
  # What README's install snippet names, not the newest local tag: a clone missing the latest tag
  # would otherwise look for an older version, find none, and leave every snippet behind.
  LAST_RELEASE="$(sed -n 's|.*se\.deversity\.async-test-lib:async-test-lib:\([0-9][0-9.]*\).*|\1|p' README.md | head -1 || true)"
  if [[ -z "$LAST_RELEASE" ]]; then
    echo "error: README.md names no se.deversity.async-test-lib:async-test-lib:X.Y.Z coordinate, so the user-facing pins have no release to move from" >&2
    exit 1
  fi
fi

# {return} the version file $1 pins today, or nothing when this bump leaves it alone
from_version() {
  local f="$1" u
  for u in "${USER_FACING[@]}"; do
    if [[ "$f" == "$u" ]]; then
      if [[ "$NEW" == *-SNAPSHOT ]]; then
        return 0
      fi
      if [[ -n "$LAST_RELEASE" ]]; then
        echo "$LAST_RELEASE"
        return 0
      fi
    fi
  done
  echo "$CURRENT"
}

echo "Bumping $CURRENT -> $NEW"
if [[ "$NEW" == *-SNAPSHOT ]]; then
  echo "(a -SNAPSHOT: ${USER_FACING[*]} keep naming the last release)"
elif [[ -n "$LAST_RELEASE" ]]; then
  echo "(from a -SNAPSHOT: ${USER_FACING[*]} move from the last release, $LAST_RELEASE)"
fi
echo

changed=0
remaining=0
for f in "${ALLOWLIST[@]}"; do
  if [[ ! -f "$f" ]]; then
    echo "  ! $f (missing — skipped)"
    continue
  fi
  FROM="$(from_version "$f")"
  if [[ -z "$FROM" ]]; then
    echo "  = $f (user-facing: kept on the last release)"
    continue
  fi
  hits="$(grep -c -F "$FROM" "$f" || true)"
  if [[ "$hits" -eq 0 ]]; then
    echo "  · $f (no occurrence of $FROM)"
    continue
  fi
  # \Q..\E quotes the dotted version so '.' can't match arbitrary characters. The version is
  # passed through the environment rather than interpolated by the shell, so the perl source
  # below reads as perl rather than as escaped shell.
  #
  # Only <async-test.version> / <async-test-lib.version> count as property pins, not any
  # <foo.version>: consumer-fixture-langs pins clojure-maven-plugin at 1.9.3, and a generic
  # rule bumped that plugin to a version that does not exist the first time it ran.
  #
  # Everything between <oldVersion> and </oldVersion> is skipped. That block is the japicmp
  # API-compatibility baseline, and it must stay pinned to the PREVIOUS release: bumping it to
  # the version being cut makes the gate compare the release against itself, and the coordinate
  # cannot resolve at all because that version is not on Central yet. Re-pinning the baseline is
  # a separate, deliberate step (docs/RELEASE.md section 2), not a side effect of bumping.
  # Without this guard the 1.9.2 bump moved the baseline off the 1.9.1 it had just been
  # re-pinned to, silently undoing the fix that release shipped.
  CURRENT="$FROM" NEW="$NEW" perl -pi -e '
    $in_old = 1 if m{<oldVersion>};
    unless ($in_old) {
      s{(<version>)\Q$ENV{CURRENT}\E(</version>)}{$1$ENV{NEW}$2}g;
      s{(<async-test(?:-lib)?\.version>)\Q$ENV{CURRENT}\E(</async-test(?:-lib)?\.version>)}{$1$ENV{NEW}$2}g;
      s{(async-test-[a-z-]+:)\Q$ENV{CURRENT}\E}{$1$ENV{NEW}}g;
      s{(asyncTestVersion = ")\Q$ENV{CURRENT}\E(")}{$1$ENV{NEW}$2}g;
    }
    $in_old = 0 if m{</oldVersion>};
  ' "$f"
  left="$(grep -c -F "$FROM" "$f" || true)"
  echo "  ✓ $f ($((hits - left)) pin(s) $FROM -> $NEW)"
  changed=$((changed + hits - left))
  remaining=$((remaining + left))
done

echo
echo "Rewrote $changed pin(s) across ${#ALLOWLIST[@]} allowlisted file(s)."

# The rewrite above is deliberately pin-shaped, so prose that merely mentions the version
# survives. That is the point: a "since 1.7.0" floor or a historical note about which jars
# were broken must NOT move with the release. Report them so a human judges each one.
if [[ "$remaining" -gt 0 ]]; then
  echo
  echo "$remaining prose mention(s) of the old version left alone — check each one:"
  for f in "${ALLOWLIST[@]}"; do
    [[ -f "$f" ]] || continue
    FROM="$(from_version "$f")"
    [[ -n "$FROM" ]] || continue
    grep -n -F "$FROM" "$f" 2>/dev/null | sed "s|^|  - $f:|" || true
  done
fi

# A pin left behind is the dangerous case: the build would resolve the PREVIOUS release.
# Skips the <oldVersion> block for the same reason the rewrite does: a baseline still on
# the old version is correct, not a missed pin.
missed=""
for f in "${ALLOWLIST[@]}"; do
  [[ -f "$f" ]] || continue
  FROM="$(from_version "$f")"
  [[ -n "$FROM" ]] || continue
  hit="$(CURRENT="$FROM" FILE="$f" perl -ne '
    $in_old = 1 if m{<oldVersion>};
    print "$ENV{FILE}:$.:$_"
      if !$in_old
      && /(?:<version>|<async-test(?:-lib)?\.version>|async-test-[a-z-]+:|asyncTestVersion = ")\Q$ENV{CURRENT}\E/;
    $in_old = 0 if m{</oldVersion>};
  ' "$f")"
  # Not `[[ ... ]] && missed=...`: under `set -e` a false test as the last command in the loop
  # body would abort the script on the common case of finding nothing.
  if [[ -n "$hit" ]]; then
    missed="${missed}${hit}"
  fi
done
if [[ -n "$missed" ]]; then
  echo
  echo "error: pin-shaped occurrences of the old version survived the rewrite:" >&2
  echo "$missed" | sed 's/^/  - /' >&2
  exit 1
fi

# Surface anything else still referencing the old version, so a human can judge it.
echo
# A -SNAPSHOT bump leaves the last release in place on purpose, so only $CURRENT is worth a look;
# a release from a -SNAPSHOT moved the user-facing files from $LAST_RELEASE, so that is the one
# a snippet outside the allowlist would still name.
REPORTED="$CURRENT"
if [[ -n "$LAST_RELEASE" ]]; then
  REPORTED="$LAST_RELEASE"
fi
echo "Other tracked files still mentioning $REPORTED (review manually — NOT auto-bumped):"
others="$(git grep -l -F "$REPORTED" -- . \
  ':(exclude)docs/CHANGELOG.md' \
  ':(exclude)docs/CHANGELOG-ARCHIVE.md' \
  "${ALLOWLIST[@]/#/:(exclude)}" 2>/dev/null || true)"
if [[ -z "$others" ]]; then
  echo "  (none)"
else
  echo "$others" | sed 's/^/  - /'
fi

echo
echo "Excluded by design: docs/CHANGELOG.md and docs/CHANGELOG-ARCHIVE.md (history) and minimum-version prose ('requires X+')."
echo "Next: update docs/CHANGELOG.md, then run the verify gates."
