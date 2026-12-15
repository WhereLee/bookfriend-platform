#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

dump="${1:?usage: restore.sh <foundation.sql.gz> [compose-service]}"
service="${2:-mysql}"
dir=$(dirname "$dump")
project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"

pre_stamp=$(date +%Y%m%d-%H%M%S)
pre_out="$dir/pre-restore-$pre_stamp"
mkdir -p "$pre_out"
docker compose exec -T "$service" sh -c '
  umask 077
  printf "[client]\nuser=root\npassword=%s\n" "$MYSQL_ROOT_PASSWORD" > /tmp/.bookfriend-mysqldump.cnf
  trap "rm -f /tmp/.bookfriend-mysqldump.cnf" EXIT
  exec mysqldump --defaults-extra-file=/tmp/.bookfriend-mysqldump.cnf --single-transaction --routines --triggers foundation
' | gzip > "$pre_out/foundation.sql.gz"
echo "pre-restore safety dump: $pre_out/foundation.sql.gz"

gunzip -c "$dump" | docker compose exec -T "$service" sh -c '
  umask 077
  printf "[client]\nuser=root\npassword=%s\n" "$MYSQL_ROOT_PASSWORD" > /tmp/.bookfriend-mysql.cnf
  trap "rm -f /tmp/.bookfriend-mysql.cnf" EXIT
  exec mysql --defaults-extra-file=/tmp/.bookfriend-mysql.cnf foundation
'

restore_volume() {
  local archive="$1" volume="$2"
  if [ -f "$archive" ]; then
    docker volume create "$volume" >/dev/null
    docker run --rm -v "$volume:/data" -v "$archive:/backup/archive.tar.gz:ro" alpine:3.20 \
      sh -c 'tar xzf /backup/archive.tar.gz -C /data'
    echo "restored volume $volume <- $archive"
  else
    echo "skip volume $volume ($archive not found)"
  fi
}

restore_volume "$dir/uploads.tar.gz" "${project}_uploads"
restore_volume "$dir/python-data.tar.gz" "${project}_python-data"
restore_volume "$dir/archive.tar.gz" "${project}_archive"

echo "restored $dump into service=$service; run reconciliation before declaring success"
