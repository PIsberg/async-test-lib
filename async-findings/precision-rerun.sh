#!/usr/bin/env bash
# Reruns one async-findings control against a chosen async-test-lib version, for the precision
# table in docs/analysis/async-findings-precision.md (#1942).
#
#   async-findings/precision-rerun.sh <probe> <TestClass> <version> [default|fields|off]
#
# Copies probes/<probe> to a scratch directory, sets the async-test-lib and async-test-agent
# versions, optionally switches the probe's agent to fields=true;collections=true or off, runs the
# one test, and prints the VERDICT and FACT report lines. Extra Maven flags (an isolated local
# repository, for a build of this repository) go in MAVEN_ARGS. The probe itself is not modified.
set -euo pipefail
probe=$1; test=$2; version=$3; mode=${4:-default}
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
cp -r "$here/probes/$probe/pom.xml" "$here/probes/$probe/src" "$work/"
sed -i -E '/async-test-(lib|agent)</s#<version>1[.][0-9]+[.][0-9]+</version>#<version>'"$version"'</version>#' "$work/pom.xml"
case "$mode" in
  fields) sed -i 's#:jar}=includes=#:jar}=fields=true;collections=true;includes=#' "$work/pom.xml" ;;
  off)    sed -i -E 's#<probe.agent>.*</probe.agent>#<probe.agent></probe.agent>#' "$work/pom.xml" ;;
esac
set +e
(cd "$work" && mvn -B test -Dtest="$test" -Dsurefire.failIfNoSpecifiedTests=false ${MAVEN_ARGS:-} > run.log 2>&1)
status=$?
set -e
{ cat "$work/run.log"; cat "$work"/target/surefire-reports/*-output.txt 2>/dev/null || true; } \
  | grep -E "trust=(VERDICT|FACT)" || echo "no VERDICT or FACT report"
echo "maven exit $status, log in $work/run.log"
