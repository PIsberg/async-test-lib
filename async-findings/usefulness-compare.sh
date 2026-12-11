#!/usr/bin/env bash
# Usefulness comparison (#1936): runs every corpus-eval test that pins an async-findings defect,
# and its twin, under five runners (one thread, a plain threaded test, @AsyncTest defaults with and
# without the agent, and the test's own settings), RUNS times each in a fresh JVM, and regenerates
# docs/analysis/async-findings-usefulness.md from the results. Then it runs each defect once under a
# controlled schedule and, when a round failed, RUNS more times on the seed it printed (#1943).
#
# Usage: async-findings/usefulness-compare.sh [RUNS]     (default 10)
# MAVEN_ARGS is passed to mvn, e.g. a local repository holding this branch's library build.
# REGRESSION_ROWS names the regression builds' rows (one directory per build, from the usefulness-<build>
# artifacts of findings-regressions.yml dispatched with usefulness-runs; #2083), adding their section.
# The library and agent resolve from the Maven repository, so install the branch first.
set -euo pipefail

runs="${1:-10}"
root="$(cd "$(dirname "$0")/.." && pwd)"
out="$root/corpus-eval/target/usefulness"
rm -rf "$out"
mkdir -p "$out"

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

common=(-Dlicense.mock.mode=true -Dasync-test.strict-detectors=true -Djdk.attach.allowAttachSelf=true)
mode_args() {
    case "$1" in
        single)         echo "-Dasyncfindings.mode=single -Dasynctest.agent=off" ;;
        plain)          echo "-Dasyncfindings.mode=plain -Dasynctest.agent=off" ;;
        defaults)       echo "-Dasyncfindings.mode=defaults -Dasynctest.agent=off" ;;
        defaults-agent) echo "-Dasyncfindings.mode=defaults -javaagent:$agent" ;;
        pinned)         echo "-Dasyncfindings.mode=library -javaagent:$agent=fields=true,collections=true -Dasynctest.agent=fields=true,collections=true" ;;
    esac
}

for i in $(seq 1 "$runs"); do
    for mode in single plain defaults defaults-agent pinned; do
        start=$(date +%s)
        # shellcheck disable=SC2046
        if ! java "${common[@]}" $(mode_args "$mode") -cp "$cp" com.example.corpus.UsefulnessComparison \
                run "$(native "$out/$mode-$i.tsv")" > "$out/$mode-$i.log" 2>&1; then
            echo "run $i of $mode failed; see $out/$mode-$i.log" >&2
            exit 1
        fi
        echo "run $i/$runs $mode: $(grep -c PASS "$out/$mode-$i.tsv") passed, $(( $(date +%s) - start )) s"
    done
done

start=$(date +%s)
# shellcheck disable=SC2046
if ! java "${common[@]}" $(mode_args pinned) -cp "$cp" com.example.corpus.UsefulnessComparison \
        replay "$(native "$out/replay.tsv")" "$runs" > "$out/replay.log" 2>&1; then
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
