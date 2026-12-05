#!/usr/bin/env bash
# Reopen matrix: LmdbStore written and read again with each index setting, per RDF4J version.
# Needs target/cp-<version>.txt from: mvn -Drdf4j.version=<v> dependency:build-classpath -Dmdep.outputFile=target/cp-<v>.txt
# Usage: JAVA_HOME=<jdk 25> ./reopen.sh 6.0.0 6.0.1 6.1.0
set -u
cd "$(dirname "$0")"
SEP=':'; case "$(uname)" in MINGW*|MSYS*) SEP=';' ;; esac
run() { # version jvm-options args...
  local v=$1 o=$2; shift 2
  timeout 100 "$JAVA_HOME/bin/java" --enable-native-access=ALL-UNNAMED --add-opens java.base/java.nio=ALL-UNNAMED \
    -Dorg.slf4j.simpleLogger.defaultLogLevel=warn $o -cp "target/classes$SEP$(cat target/cp-$v.txt)" \
    com.example.Reopen "$@" 2>&1 | grep -a '^RESULT' | cut -c1-200
}
for v in "$@"; do
  for o in "" "-DtripleIndexes=spoc,posc" "-DtermIndexes=spoc,cspo" "-DtripleIndexes=spoc,posc -DtermIndexes=spoc,cspo"; do
    echo "== $v [${o:-default config}]"
    run "$v" "$o"
  done
done
