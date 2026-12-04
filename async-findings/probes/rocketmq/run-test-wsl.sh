#!/bin/bash
# The @AsyncTest probe on Linux (WSL) with the agent arguments of the pom. Run after
# "mvn test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt".
# Usage: run-test-wsl.sh <java> [jvm options...]
cd "$(dirname "$0")"
JAVA="$1"; shift
CP="target/test-classes:target/classes:$(tr ';' '\n' < target/cp.txt | tr '\\' '/' | sed -E 's#^([A-Za-z]):#/mnt/\L\1#' | paste -sd:)"
AGENT="$(tr ':' '\n' <<< "$CP" | grep 'async-test-agent-.*jar$' | head -1)"
# PATCH=<directory of classes> puts patched classes in front of the released jars
if [ -n "$PATCH" ]; then CP="$PATCH:$CP"; fi
"$JAVA" "-javaagent:$AGENT=fields=true;collections=true;includes=com.example;org.apache.rocketmq.client;org.apache.rocketmq.store" \
    --add-exports=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED \
    -Dlicense.mock.mode=true -Dasync-test.report.full=true -Dlogback.configurationFile=none -Drocketmq.client.logLevel=ERROR "$@" -cp "$CP" com.example.Run
