#!/bin/bash
# The @AsyncTest probe on Linux (WSL). Run after "mvn test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt".
# Usage: run-test-wsl.sh <java> <agent: on|off> [jvm options...]
cd "$(dirname "$0")"
JAVA="$1"; MODE="$2"; shift 2
CP="target/test-classes:target/classes:$(tr ';' '\n' < target/cp.txt | tr '\\' '/' | sed -E 's#^([A-Za-z]):#/mnt/\L\1#' | paste -sd:)"
AGENT=()
if [ "$MODE" = on ]; then
  AGENT=("-javaagent:$(tr ':' '\n' <<< "$CP" | grep 'async-test-agent-.*jar$' | head -1)=fields=true;collections=true;includes=com.example;org.apache.hudi")
fi
"$JAVA" "${AGENT[@]}" --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
    -Dlicense.mock.mode=true -Dasync-test.report.full=true -Dorg.slf4j.simpleLogger.defaultLogLevel=off "$@" -cp "$CP" com.example.Run
