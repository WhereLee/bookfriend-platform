#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

id="${1:-}"
if [[ -n "$id" && ! "$id" =~ ^[0-9]+$ ]]; then
  echo "outbox id must be numeric" >&2
  exit 2
fi

if [[ -n "$id" ]]; then
  where="AND id = $id"
else
  where=""
fi

docker compose exec -T mysql sh -c \
  'exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD" foundation' <<SQL
UPDATE common_outbox
SET status = 'NEW', attempts = 0, next_attempt_at = NOW(3), last_error = NULL
WHERE status = 'DEAD' $where;
SELECT id, event_type, status, attempts FROM common_outbox ORDER BY id DESC LIMIT 20;
SQL
