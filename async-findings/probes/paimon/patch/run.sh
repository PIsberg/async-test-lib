#!/bin/bash
# Builds the patched class in front of the released jar and runs Retry with it.
# Usage: patch/run.sh <paimon checkout at release-2.1.1>   (from the probe directory, after "mvn compile
# dependency:build-classpath -Dmdep.outputFile=target/cp.txt")
set -e
python patch/keep-append-drop-compaction.py "$1" target/patch-src
JAVA_HOME="${JAVA_HOME:-C:/Program Files/Java/jdk-21.0.13.1}"
CP="target/classes;$(cat target/cp.txt)"
"$JAVA_HOME/bin/javac" -nowarn --release 21 -proc:none -cp "$CP" -d target/patched target/patch-src/FileStoreCommitImpl.java
"$JAVA_HOME/bin/java" -Dorg.slf4j.simpleLogger.defaultLogLevel=off -cp "target/patched;$CP" com.example.Retry
