#!/usr/bin/env bash
# Usefulness comparison for one regression build (#2083): runs the build's tests RUNS times under each
# of four runners (one thread, a plain threaded test, @AsyncTest defaults, and the test's own settings)
# and writes OUT/BUILD/<mode>-<run>.tsv, the rows `UsefulnessComparison report` reads. The builds do not
# carry the agent (lmdbjava and datasketches attach it themselves), so there is no "defaults + agent" mode here.
#
# Usage: async-findings/usefulness-regressions.sh BUILD [RUNS] [OUT]   (RUNS 3, OUT async-findings/target/usefulness)
# MAVEN_ARGS is passed to mvn. A build that needs a setup step (async-findings/probes/moquette/fetch.sh)
# needs it first. A mode that does not build or records nothing is reported and the rest still run, so
# one crashed fork costs that run only; the script then exits 1.
# CI runs it for every build when findings-regressions.yml is dispatched with usefulness-runs > 0.
set -euo pipefail

build="$1"
runs="${2:-3}"
root="$(cd "$(dirname "$0")/.." && pwd)"
out="${3:-$root/async-findings/target/usefulness}/$build"
pom="$root/async-findings/regressions/$build/pom.xml"
[ -f "$pom" ] || { echo "no regression build $build" >&2; exit 1; }
rm -rf "$out"
mkdir -p "$out"
out="$(cd "$out" && pwd)" # the forks resolve -Dasyncfindings.out in the build's own directory
failed=0

if command -v cygpath >/dev/null 2>&1; then
    native() { cygpath -m "$1"; }
else
    native() { printf '%s' "$1"; }
fi

for i in $(seq 1 "$runs"); do
    for mode in single plain defaults pinned; do
        switch="$mode"
        [ "$mode" = pinned ] && switch=library
        start=$(date +%s)
        # Failing tests are the data (a defect not caught, a twin that failed), so they must not stop the run.
        # shellcheck disable=SC2086
        # clean: a build's tests may leave data under target/ (tupl's hung rounds), and twelve runs of it
        # filled a CI runner's disk.
        if ! mvn -B -f "$(native "$pom")" clean test -Dasyncfindings.mode="$switch" \
                -Dasyncfindings.out="$(native "$out/$mode-$i.tsv")" \
                -Djunit.jupiter.extensions.autodetection.enabled=true -Dmaven.test.failure.ignore=true \
                ${MAVEN_ARGS:-} > "$out/$mode-$i.log" 2>&1; then
            echo "run $i of $mode did not build; see $out/$mode-$i.log" >&2
            failed=1
        fi
        if [ ! -s "$out/$mode-$i.tsv" ]; then
            echo "run $i of $mode recorded no test; see $out/$mode-$i.log" >&2
            failed=1
            continue
        fi
        echo "$build run $i/$runs $mode: $(grep -c $'\tPASS\t' "$out/$mode-$i.tsv") of $(grep -vc '^#' "$out/$mode-$i.tsv") passed, $(( $(date +%s) - start )) s"
    done
done
exit "$failed"
