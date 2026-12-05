#!/bin/bash
# Runs a compiled class of this probe on Linux (WSL), using the classpath Maven resolved on Windows. Hudi writes
# through Hadoop's local file system, which on Windows needs winutils.exe, so the probe runs on Linux.
# Usage: run-wsl.sh <java> <class> [jvm options...]
cd "$(dirname "$0")"
JAVA="$1"; CLASS="$2"; shift 2
CP="target/classes:$(tr ';' '\n' < target/cp.txt | tr '\\' '/' | sed -E 's#^([A-Za-z]):#/mnt/\L\1#' | paste -sd:)"
# PATCH=<directory of classes> puts patched classes in front of the released jars
if [ -n "$PATCH" ]; then CP="$PATCH:$CP"; fi
"$JAVA" --add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.util=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED \
    -Dorg.slf4j.simpleLogger.defaultLogLevel=${LOG:-error} "$@" -cp "$CP" "com.example.$CLASS"
