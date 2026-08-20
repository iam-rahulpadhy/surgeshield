#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p target/local
javac --release 21 -d target/local $(find src/main/java -name '*.java')
exec java -cp target/local:src/main/resources com.rahulreigns.surgeshield.Main
