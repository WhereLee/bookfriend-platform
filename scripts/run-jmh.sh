#!/usr/bin/env bash
# Builds the test classpath (including test-scoped JMH) and runs MeteringBenchmark.
# Usage: bash scripts/run-jmh.sh [output-json] [extra jmh args...]
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"
OUT="${1:-docs/benchmark/raw-jmh.json}"
if [[ $# -gt 0 ]]; then
  shift
fi

mvn -q -pl gateway-app test-compile dependency:build-classpath \
  -Dmdep.outputFile=target/test-cp.txt -DincludeScope=test

CP_FILE="$ROOT_DIR/gateway-app/target/test-cp.txt"
DEPS="$(cat "$CP_FILE")"
case "$OSTYPE" in
  msys*|cygwin*|win32*) SEP=";" ;;
  *) SEP=":" ;;
esac
CP="gateway-app/target/test-classes${SEP}gateway-app/target/classes${SEP}${DEPS}"

mkdir -p "$(dirname "$OUT")"
java -cp "$CP" org.openjdk.jmh.Main \
  'com.bookfriend.gateway.benchmark.MeteringBenchmark' \
  -wi 3 -i 5 -w 500ms -r 500ms -f 1 \
  -rf json -rff "$OUT" "$@"
