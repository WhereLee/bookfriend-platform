#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

source="${1:?usage: restore.sh <backup-dir|foundation.sql.gz> [compose-service]}"
service="${2:-mysql}"
if [[ -d "$source" ]]; then
  dir="$source"
  dump="$dir/foundation.sql.gz"
else
  dump="$source"
  dir=$(dirname "$dump")
fi
if [[ ! -f "$dump" ]]; then
  echo "backup dump not found: $dump" >&2
  exit 1
fi

if [[ -f "$dir/SHA256SUMS" ]]; then
  (cd "$dir" && sha256sum -c SHA256SUMS)
elif [[ "${BOOKFRIEND_SKIP_CHECKSUM:-0}" != "1" ]]; then
  echo "SHA256SUMS missing in $dir; set BOOKFRIEND_SKIP_CHECKSUM=1 to override" >&2
  exit 1
else
  echo "warning: SHA256SUMS missing, skipping checksum verification" >&2
fi

umask 077
project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
pre_stamp=$(date +%Y%m%d-%H%M%S)
pre_out="$dir/pre-restore-$pre_stamp"
mkdir -p "$pre_out"
chmod 700 "$pre_out"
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
  local archive="$1"
  local volume="$2"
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

docker compose exec -T "$service" sh -c '
  umask 077
  mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N foundation -e "
    SELECT CONCAT(
      \"tables=\", (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=\"foundation\"),
      \" users=\", (SELECT COUNT(*) FROM acct_users),
      \" orders=\", (SELECT COUNT(*) FROM ord_orders),
      \" payments=\", (SELECT COUNT(*) FROM pay_payments),
      \" refunds=\", (SELECT COUNT(*) FROM pay_refunds)
    );"
' 2>/dev/null

echo "restored $dump into service=$service; run reconciliation before declaring success"
