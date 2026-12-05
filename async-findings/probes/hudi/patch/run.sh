#!/bin/bash
# Builds the patched class in front of the released jars and runs Retry with it, on Linux through WSL.
# Usage: patch/run.sh <hudi checkout at release-1.2.1> <lombok jar>   (from the probe directory, in Git Bash, after
# "mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt")
set -e
python patch/leave-clean-to-other-writer.py "$1" target/patch-src
JAVA_HOME="${JAVA_HOME:-C:/Program Files/Java/jdk-21.0.13.1}"
CP="target/classes;$(cat target/cp.txt)"
rm -rf target/patched
"$JAVA_HOME/bin/javac" -nowarn --release 21 -processorpath "$2" -processor lombok.launch.AnnotationProcessorHider\$AnnotationProcessor \
    -cp "$CP;$2" -d target/patched target/patch-src/CleanActionExecutor.java
MSYS_NO_PATHCONV=1 wsl.exe -d Ubuntu-22.04 --cd "$(cygpath -w "$PWD")" -- env PATCH=target/patched bash run-wsl.sh "${WSL_JAVA:-/home/peter/jdk21/bin/java}" Retry
