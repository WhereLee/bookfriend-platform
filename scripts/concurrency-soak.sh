#!/usr/bin/env bash
# 并发轮次浸泡：默认 1000 轮（CI 默认 100 轮，本地默认 25 轮）。
# 需要 Docker（Testcontainers MySQL），首次运行会拉取镜像。
set -euo pipefail
cd "$(dirname "$0")/.."

rounds="${1:-1000}"
if ! [[ "$rounds" =~ ^[0-9]+$ ]] || [[ "$rounds" -lt 1 ]]; then
  echo "usage: scripts/concurrency-soak.sh [rounds>=1]" >&2
  exit 2
fi

export BOOKFRIEND_CONCURRENCY_ROUNDS="$rounds"
echo "P0 soak: BOOKFRIEND_CONCURRENCY_ROUNDS=$rounds"
mvn -B -ntp -pl foundation-app-core -am verify \
  -Dtest=NoSuchUnitTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dit.test=P0HardeningFlowIT -Dfailsafe.failIfNoSpecifiedTests=false
