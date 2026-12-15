#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

umask 077

stamp=$(date +%Y%m%d-%H%M%S)
backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
mkdir -p "$backup_root"
exec 9>"$backup_root/.backup.lock"
if command -v flock >/dev/null 2>&1 && ! flock -n 9; then
  echo "another backup is already running" >&2
  exit 1
fi
out="$backup_root/$stamp"
mkdir -p "$out"
chmod 700 "$out"

docker compose exec -T mysql sh -c '
  umask 077
  printf "[client]\nuser=root\npassword=%s\n" "$MYSQL_ROOT_PASSWORD" > /tmp/.bookfriend-mysqldump.cnf
  trap "rm -f /tmp/.bookfriend-mysqldump.cnf" EXIT
  exec mysqldump --defaults-extra-file=/tmp/.bookfriend-mysqldump.cnf --single-transaction --routines --triggers foundation
' | gzip > "$out/foundation.sql.gz"

project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
backup_files=(foundation.sql.gz)
for name in uploads python-data archive; do
  volume="${project}_${name}"
  if docker volume inspect "$volume" >/dev/null 2>&1; then
    docker run --rm -v "$volume:/data:ro" -v "$out:/backup" alpine:3.20 \
      tar czf "/backup/${name}.tar.gz" -C /data .
    backup_files+=("${name}.tar.gz")
  else
    echo "skip volume $name (not found)"
  fi
done

revision=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)
cat > "$out/metadata.txt" <<EOF
created_at=$(date -Iseconds)
git_revision=$revision
compose_project=$project
files=${backup_files[*]}
EOF
backup_files+=(metadata.txt)

(
  cd "$out"
  sha256sum "${backup_files[@]}" > SHA256SUMS
)
chmod 600 "$out"/*

keep="${BOOKFRIEND_BACKUP_KEEP:-7}"
mapfile -t existing < <(find "$backup_root" -mindepth 1 -maxdepth 1 -type d \
  -regextype posix-extended -regex ".*/[0-9]{8}-[0-9]{6}" | sort -r)
for ((i = keep; i < ${#existing[@]}; i++)); do
  [ "${existing[$i]}" = "$out" ] || rm -rf "${existing[$i]}"
done

ls -lh "$out"
