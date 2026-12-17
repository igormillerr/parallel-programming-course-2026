#!/usr/bin/env bash
# Build and run the Java experiment orchestrator. Python is only needed for plotting.
set -euo pipefail
cd "$(dirname "$0")"
./build.sh
exec java -cp out com.miller.tools.Stage2BenchmarkMain "$@"
