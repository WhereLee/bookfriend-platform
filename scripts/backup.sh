#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

stamp=$(date +%Y%m%d-%H%M%S)
backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
out="$backup_root/$stamp"
mkdir -p "$out"

docker compose exec -T mysql sh -c '
  umask 077
  printf "[client]\nuser=root\npassword=%s\n" "$MYSQL_ROOT_PASSWORD" > /tmp/.bookfriend-mysqldump.cnf
  trap "rm -f /tmp/.bookfriend-mysqldump.cnf" EXIT
  exec mysqldump --defaults-extra-file=/tmp/.bookfriend-mysqldump.cnf --single-transaction --routines --triggers foundation
' | gzip > "$out/foundation.sql.gz"

project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
for name in uploads python-data archive; do
  volume="${project}_${name}"
  if docker volume inspect "$volume" >/dev/null 2>&1; then
    docker run --rm -v "$volume:/data:ro" -v "$out:/backup" alpine:3.20 \
      tar czf "/backup/${name}.tar.gz" -C /data .
  else
    echo "skip volume $name (not found)"
  fi
done

keep="${BOOKFRIEND_BACKUP_KEEP:-7}"
mapfile -t existing < <(find "$backup_root" -mindepth 1 -maxdepth 1 -type d \
  -regextype posix-extended -regex ".*/[0-9]{8}-[0-9]{6}" | sort -r)
for ((i = keep; i < ${#existing[@]}; i++)); do
  [ "${existing[$i]}" = "$out" ] || rm -rf "${existing[$i]}"
done

ls -lh "$out"
