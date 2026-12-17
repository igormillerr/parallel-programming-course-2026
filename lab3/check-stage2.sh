#!/usr/bin/env bash
# Runs stage 2 checks on JDK 21, without downloading Gradle/JUnit.
set -euo pipefail
cd "$(dirname "$0")"
./build.sh
mkdir -p build/stage2-check
javac --release 21 -cp out -d build/stage2-check \
  src/test/java/com/miller/Stage2ModelChecks.java \
  src/test/java/com/miller/BlockingAggregatorChecks.java \
  src/test/java/com/miller/BlockingTransportChecks.java \
  src/test/java/com/miller/AsyncAggregatorChecks.java \
  src/test/java/com/miller/AsyncTransportChecks.java

java -cp out:build/stage2-check com.miller.Stage2ModelChecks
java -cp out:build/stage2-check com.miller.BlockingAggregatorChecks
java -cp out:build/stage2-check com.miller.BlockingTransportChecks
java -cp out:build/stage2-check com.miller.AsyncAggregatorChecks
exec java -cp out:build/stage2-check com.miller.AsyncTransportChecks
