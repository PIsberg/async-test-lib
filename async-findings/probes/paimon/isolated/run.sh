#!/bin/bash
# The agent against a class loaded by a loader that cannot see the library. Run from the probe directory after
# "mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt". Needs Git Bash on Windows (";" class paths).
J="${JAVA_HOME:-C:/Program Files/Java/jdk-21.0.13.1}/bin"
out=target/isolated
"$J/javac" --release 21 -d "$out/plugin" isolated/plugin/com/example/iso/Widget.java
"$J/javac" --release 21 -d "$out/app" isolated/app/com/example/Isolated.java
CP="$(cat target/cp.txt)"
AGENT="${AGENT:-$(tr ';' '\n' < target/cp.txt | grep 'async-test-agent-')}"
try() {
  echo "== $1"
  "$J/java" $2 -cp "$out/app;$CP" com.example.Isolated "$out/plugin" 2>&1 | grep -v 'Picked up' | grep -v '^[[:space:]]*at \|more$' | head -6
}
try "no agent" ""
try "agent, no options" "-javaagent:$AGENT"
try "fields=true" "-javaagent:$AGENT=fields=true;includes=com.example"
try "collections=true" "-javaagent:$AGENT=collections=true;includes=com.example"
try "excludes=com.example.iso" "-javaagent:$AGENT=excludes=com.example.iso"
