#!/bin/bash
# Builds one patched class in front of the released jars. Run from the probe directory after "mvn compile".
# Usage: patch/build.sh <rocketmq checkout> <script.py> <output name under target/> [widen]
set -e
python "patch/$2" "$1" "target/$3-src" $4
JAVA_HOME="${JAVA_HOME:-C:/Program Files/Java/jdk-21.0.13.1}"
"$JAVA_HOME/bin/javac" -nowarn --release 21 -cp "$(cat target/cp.txt)" -d "target/$3" target/$3-src/*.java
