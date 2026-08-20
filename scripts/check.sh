#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT
javac --release 21 -d "$build" $(find src/main/java -name '*.java') \
  src/test/java/com/rahulreigns/surgeshield/Checks.java
java -cp "$build" com.rahulreigns.surgeshield.Checks
