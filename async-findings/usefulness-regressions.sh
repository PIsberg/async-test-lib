#!/usr/bin/env bash
# Usefulness comparison for one regression build (#2083): runs the build's tests RUNS times under each
# of four runners (one thread, a plain threaded test, @AsyncTest defaults, and the test's own settings)
# and writes OUT/BUILD/<mode>-<run>.tsv, the rows `UsefulnessComparison report` reads. The builds do not
# carry the agent (lmdbjava attaches it itself), so there is no "defaults + agent" mode here.
#
# Usage: async-findings/usefulness-regressions.sh BUILD [RUNS] [OUT]   (RUNS 3, OUT async-findings/target/usefulness)
# MAVEN_ARGS is passed to mvn. A build that needs a setup step (moquette/fetch.sh) needs it first.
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
        if ! mvn -B -f "$(native "$pom")" test -Dasyncfindings.mode="$switch" \
                -Dasyncfindings.out="$(native "$out/$mode-$i.tsv")" \
                -Djunit.jupiter.extensions.autodetection.enabled=true -Dmaven.test.failure.ignore=true \
                ${MAVEN_ARGS:-} > "$out/$mode-$i.log" 2>&1; then
            echo "run $i of $mode did not build; see $out/$mode-$i.log" >&2
            exit 1
        fi
        if [ ! -s "$out/$mode-$i.tsv" ]; then
            echo "run $i of $mode recorded no test; see $out/$mode-$i.log" >&2
            exit 1
        fi
        echo "$build run $i/$runs $mode: $(grep -c $'\tPASS\t' "$out/$mode-$i.tsv") of $(grep -vc '^#' "$out/$mode-$i.tsv") passed, $(( $(date +%s) - start )) s"
    done
done
