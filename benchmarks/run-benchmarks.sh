#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p target/local
javac --release 21 -d target/local $(find src/main/java -name '*.java')
# A local rerun writes separately; do not silently overwrite the included audit measurements.
java -cp target/local com.rahulreigns.surgeshield.BenchmarkMain "${1:-48}" "${2:-3}" \
  > benchmarks/local-results.csv 2> benchmarks/local-environment.txt
printf 'Results: benchmarks/local-results.csv\n'
