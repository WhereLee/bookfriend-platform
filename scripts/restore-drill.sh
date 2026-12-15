#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
if [[ $# -ge 1 ]]; then
  dir="$1"
else
  dir=$(ls -1dt "$backup_root"/20* 2>/dev/null | head -1 || true)
fi
if [[ -z "${dir:-}" || ! -d "$dir" ]]; then
  echo "usage: restore-drill.sh [backup-dir] (no backup found under $backup_root)" >&2
  exit 1
fi
if [[ ! -f "$dir/foundation.sql.gz" ]]; then
  echo "foundation.sql.gz not found in $dir" >&2
  exit 1
fi
dir=$(cd "$dir" && pwd)

echo "=== verify backup files ==="
if [[ -f "$dir/SHA256SUMS" ]]; then
  (cd "$dir" && sha256sum -c SHA256SUMS)
else
  echo "SHA256SUMS missing, hashing files without verification" >&2
fi
gzip -t "$dir/foundation.sql.gz"
for f in "$dir"/*.tar.gz; do
  if [[ -f "$f" ]]; then
    tar tzf "$f" >/dev/null
  fi
done

db_summary_sql='
  SELECT CONCAT(
    "tables=", (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema="foundation"),
    " flyway=", (SELECT MAX(CAST(version AS UNSIGNED)) FROM flyway_schema_history),
    " users=", (SELECT COUNT(*) FROM acct_users),
    " orders=", (SELECT COUNT(*) FROM ord_orders),
    " payments=", (SELECT COUNT(*) FROM pay_payments),
    " refunds=", (SELECT COUNT(*) FROM pay_refunds),
    " recon=", (SELECT COUNT(*) FROM recon_reports)
  );
'
prod_container=$(docker compose ps -q mysql 2>/dev/null || true)
if [[ -n "$prod_container" && "$(docker inspect -f '{{.State.Running}}' "$prod_container" 2>/dev/null || true)" == "true" ]]; then
  echo "=== production reference counts ==="
  docker exec "$prod_container" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N foundation -e '$db_summary_sql'" 2>/dev/null
fi

echo "=== isolated restore ==="
stamp=$(date +%Y%m%d-%H%M%S)
tmp_pw=$(openssl rand -hex 16)
container="bf-restore-drill-${stamp}-$$"
volume="bf-restore-drill-${stamp}-$$"
vol_dir=$(mktemp -d /tmp/bf-restore-vol.XXXXXX)
cleanup() {
  docker rm -f "$container" >/dev/null 2>&1 || true
  docker volume rm "$volume" >/dev/null 2>&1 || true
  rm -rf "$vol_dir"
}
trap cleanup EXIT

docker run -d --name "$container" \
  -e MYSQL_ROOT_PASSWORD="$tmp_pw" -e MYSQL_DATABASE=foundation \
  -v "$volume:/var/lib/mysql" mysql:8.4.13 >/dev/null
for attempt in $(seq 1 60); do
  if docker exec "$container" mysqladmin ping -h127.0.0.1 -uroot -p"$tmp_pw" --silent >/dev/null 2>&1; then
    break
  fi
  sleep 1
done

restore_start=$(date +%s%3N)
gunzip -c "$dir/foundation.sql.gz" | docker exec -i "$container" sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" foundation' 2>/dev/null
restore_end=$(date +%s%3N)
docker exec "$container" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N foundation -e '$db_summary_sql'" 2>/dev/null
echo "db_restore_ms=$((restore_end - restore_start))"

echo "=== restore volumes to isolated directory ==="
for name in uploads python-data archive; do
  if [[ -f "$dir/$name.tar.gz" ]]; then
    mkdir -p "$vol_dir/$name"
    tar xzf "$dir/$name.tar.gz" -C "$vol_dir/$name"
    echo "$name files=$(find "$vol_dir/$name" -type f | wc -l) bytes=$(du -sb "$vol_dir/$name" | cut -f1)"
  else
    echo "$name skipped (archive not found)"
  fi
done

echo "=== archive manifest spot-check ==="
manifest=$(docker exec "$container" sh -c "mysql -uroot -p\"\$MYSQL_ROOT_PASSWORD\" -N foundation -e 'SELECT CONCAT(file_path, \" \", sha256) FROM common_archive_manifests ORDER BY id DESC LIMIT 1;'" 2>/dev/null || true)
if [[ -n "$manifest" ]]; then
  mpath=${manifest%% *}
  msha=${manifest##* }
  if [[ -f "$vol_dir/archive/$mpath" ]]; then
    actual=$(sha256sum "$vol_dir/archive/$mpath" | awk '{print $1}')
    if [[ "$actual" == "$msha" ]]; then
      echo "manifest_sha_ok=yes path=$mpath"
    else
      echo "manifest_sha_ok=no path=$mpath" >&2
      exit 1
    fi
  else
    echo "manifest_file_missing_in_restored_volume path=$mpath" >&2
    exit 1
  fi
else
  echo "manifest=none"
fi

echo "restore drill completed successfully for $dir"
