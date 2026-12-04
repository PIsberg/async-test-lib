#!/bin/bash
# Runs Late with the patched ReadWriteTransactionImpl in front of the released jar. Run from the probe directory,
# with JAVA_HOME on JDK 21, after: mvn compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt
set -eu
S=${IGNITE_SRC:-../../src-cache/ignite-3}/modules/transactions/src/main/java/org/apache/ignite/internal/tx/impl/ReadWriteTransactionImpl.java
mkdir -p target/patched target/psrc
python patch/fail-commit-after-timeout.py "$S" target/psrc/ReadWriteTransactionImpl.java
CP="target/classes;$(cat target/cp.txt)"
"$JAVA_HOME/bin/javac" -nowarn -proc:none -d target/patched -cp "$CP" target/psrc/ReadWriteTransactionImpl.java
OPENS=""
for p in java.lang java.lang.invoke java.lang.reflect java.io java.nio java.math java.util java.time jdk.internal.misc jdk.internal.access sun.nio.ch sun.security.x509; do OPENS="$OPENS --add-opens=java.base/$p=ALL-UNNAMED"; done
for c in "$@"; do
  "$JAVA_HOME/bin/java" $OPENS --add-exports=java.base/sun.nio.ch=ALL-UNNAMED --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED -Dio.netty.tryReflectionSetAccessible=true -Dorg.slf4j.simpleLogger.defaultLogLevel=error -cp "target/patched;$CP" com.example.$c > target/patched-$c.log 2>&1
  grep '^RESULT' target/patched-$c.log
done
