#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

RESULTS_DIR="${1:-benchmarks/results}"
mkdir -p "$RESULTS_DIR"

echo "[1/3] Compiling project and test-classes (including JMH annotation processor)..."
mvn -q test-compile

echo "[2/3] Running end-to-end TCP benchmark suite..."
mvn -q exec:java \
  -Dexec.mainClass="com.rahulreigns.surgeshield.benchmark.SurgeShieldBenchmarkRunner" \
  -Dexec.args="$RESULTS_DIR"

echo "[3/3] Running JMH isolated microbenchmarks..."
mvn -q exec:exec \
  -Dexec.executable="java" \
  -Dexec.classpathScope=test \
  -Dexec.args="-cp %classpath com.rahulreigns.surgeshield.benchmark.CacheMicrobenchmark $RESULTS_DIR/jmh-results.json"

echo "Benchmarks complete. Artifacts written under: $RESULTS_DIR"
