#!/bin/bash
# Runs a compiled class of this probe on Linux (WSL), using the classpath Maven resolved on Windows. The broker
# refuses writes when the disk holding its store is more than 90 % used; raising the store's disk ratios did not
# lift that on the machine this was written on.
# Usage: run-wsl.sh <java> <class> [jvm options...]
cd "$(dirname "$0")"
JAVA="$1"; CLASS="$2"; shift 2
CP="target/classes:$(tr ';' '\n' < target/cp.txt | tr '\\' '/' | sed -E 's#^([A-Za-z]):#/mnt/\L\1#' | paste -sd:)"
# PATCH=<directory of classes> puts patched classes in front of the released jars
if [ -n "$PATCH" ]; then CP="$PATCH:$CP"; fi
"$JAVA" --add-exports=java.base/sun.nio.ch=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED --add-opens=java.base/java.lang=ALL-UNNAMED -Dlogback.configurationFile=none -Drocketmq.client.logLevel=ERROR "$@" -cp "$CP" "com.example.$CLASS"
