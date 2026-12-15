#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

topic="${1:-bookfriend.events}"
limit="${2:-100}"
dlt="${topic}.DLT"
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT

docker compose exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server localhost:9092 \
  --topic "$dlt" \
  --from-beginning \
  --max-messages "$limit" \
  --timeout-ms 5000 \
  --property print.key=false \
  --property print.headers=false \
  --property print.value=true > "$tmp" 2>/dev/null || true

if [[ ! -s "$tmp" ]]; then
  echo "no DLT messages in $dlt"
  exit 0
fi

docker compose exec -T kafka /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server localhost:9092 \
  --topic "$topic" < "$tmp"

echo "replayed $(wc -l < "$tmp") DLT message(s) from $dlt to $topic"
