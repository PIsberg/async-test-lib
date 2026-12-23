#!/usr/bin/env bash
# Replay measurement (#1943): runs each corpus-eval async-findings defect once under a controlled
# schedule and, when a round failed and the runner printed its seed, REPLAYS more times with every
# round on that seed and REPLAYS times on other seeds, then renders
# docs/analysis/async-findings-usefulness.md with the rows usefulness-compare.sh left in
# corpus-eval/target/usefulness. usefulness-compare.sh ends by running it; run it alone to remeasure
# the replays without the five runners (about 15 minutes for 10 on 16 cores). The page's table test
# wants at least 10.
#
# Usage: async-findings/replay-compare.sh [REPLAYS]     (default 10)
# RUN_SEED=1 replays each defect's whole run from the run seed it printed instead (#2216), prints the
# rows and leaves the page alone; FINDINGS="1896 1876" limits it to those findings.
# MAVEN_ARGS and REGRESSION_ROWS as for usefulness-compare.sh. Install the branch first.
set -euo pipefail

replays="${1:-10}"
root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/corpus-eval/target/usefulness"
mkdir -p "$out"
if [ -z "${RUN_SEED:-}" ] && ! ls "$out"/pinned-*.tsv >/dev/null 2>&1; then
    echo "no runner rows in $out; run async-findings/usefulness-compare.sh first" >&2
    exit 1
fi

if command -v cygpath >/dev/null 2>&1; then
    sep=';'
    native() { cygpath -m "$1"; }
else
    sep=':'
    native() { printf '%s' "$1"; }
fi

# shellcheck disable=SC2086
mvn -B -q -f "$(native "$root/corpus-eval/pom.xml")" test-compile dependency:build-classpath \
    -Dmdep.outputFile="$(native "$out/cp.txt")" -Dmdep.includeScope=test ${MAVEN_ARGS:-}
cp="$(native "$root/corpus-eval/target/test-classes")$sep$(native "$root/corpus-eval/target/classes")$sep$(cat "$out/cp.txt")"
agent="$(tr "$sep" '\n' < "$out/cp.txt" | grep -m1 'async-test-agent-[^/\\]*[.]jar$')"
if [ -z "$agent" ]; then
    echo "async-test-agent jar not on the corpus-eval test classpath" >&2
    exit 1
fi

measure() {
    java -Dlicense.mock.mode=true -Dasync-test.strict-detectors=true -Djdk.attach.allowAttachSelf=true \
        -Dasyncfindings.mode=library "-javaagent:$agent=fields=true,collections=true" \
        -Dasynctest.agent=fields=true,collections=true -cp "$cp" com.example.corpus.UsefulnessComparison "$@"
}

if [ -n "${RUN_SEED:-}" ]; then
    # shellcheck disable=SC2086
    if ! measure runseed "$(native "$out/runseed.tsv")" "$replays" ${FINDINGS:-} > "$out/runseed.log" 2>&1; then
        echo "the run seed step failed; see $out/runseed.log" >&2
        exit 1
    fi
    cat "$out/runseed.tsv"
    exit 0
fi

start=$(date +%s)
if ! measure replay "$(native "$out/replay.tsv")" "$replays" > "$out/replay.log" 2>&1; then
    echo "the replay step failed; see $out/replay.log" >&2
    exit 1
fi
echo "replay: $(grep -vc '^#' "$out/replay.tsv") defects, $(( $(date +%s) - start )) s"

regressions=()
if [ -n "${REGRESSION_ROWS:-}" ]; then
    regressions=("$(native "$REGRESSION_ROWS")" "$(native "$root/async-findings/regressions")")
fi
java -cp "$cp" com.example.corpus.UsefulnessComparison report "$(native "$out")" \
    "$(native "$root/docs/analysis/async-findings-usefulness.md")" \
    "$(native "$root/corpus-eval/src/test/java/com/example/corpus")" "${regressions[@]}"
echo "wrote docs/analysis/async-findings-usefulness.md"
