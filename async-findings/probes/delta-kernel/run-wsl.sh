#!/bin/bash
# Runs a compiled class of this probe on Linux (WSL), using the classpath Maven resolved on Windows.
# Usage: run-wsl.sh <java> <class> [classpath file] [directory of classes to put first]
cd "$(dirname "$0")"
CP="target/classes:$(tr ';' '\n' < "${3:-target/cp.txt}" | tr '\\' '/' | sed -E 's#^([A-Za-z]):#/mnt/\L\1#' | paste -sd:)"
if [ -n "$4" ]; then CP="$4:$CP"; fi
"$1" -cp "$CP" "$2"
