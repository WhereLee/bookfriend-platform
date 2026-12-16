#!/usr/bin/env bash
# 恢复演练：校验备份 -> 隔离 MySQL/Redis/(mockpay)/commerce-core 临时网络 -> 恢复 DB+卷 ->
# 应用级健康/核心接口/既有数据/管理端冒烟 -> 核心对账 SQL -> 归档 manifest 全量校验 ->
# RPO marker 验证 -> RTO/RPO 报告与指标 -> 清理全部临时资源。全程不触碰生产数据/容器。
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage: restore-drill.sh [backup-dir] [options]

options:
  --keep                 保留隔离容器/卷/网络/解包目录用于排查（会打印名称）
  --skip-app             不启动 commerce-core（仅 DB/卷/manifest/对账 SQL 校验）
  --no-mockpay-recon     不触发 mockpay 通道对账 run（仍读取 latest 状态）
  --rpo-pre <token>      备份前写入的 RPO marker token（恢复后必须存在）
  --rpo-post <token>     备份后写入的 RPO marker token（恢复后必须不存在）
  --report <file>        指定报告文件（默认 <backup-dir>/.. 的 drill-reports/restore-drill-<stamp>.report）
  -h, --help

env:
  BOOKFRIEND_BACKUP_DIR                备份根目录（默认 /var/backups/bookfriend）
  BOOKFRIEND_COMPOSE_PROJECT           compose 项目名（默认 bookfriend-platform）
  BOOKFRIEND_COMPOSE_FILES / COMPOSE_FILE  生产 overlay（冒号分隔；如 docker-compose.yml:docker-compose.prod.yml）
  BOOKFRIEND_DRILL_APP                 1=启动隔离 commerce-core（默认），0=仅数据层校验
  BOOKFRIEND_DRILL_APP_IMAGE           演练应用镜像（默认 bookfriend-platform-commerce-core:latest）
  BOOKFRIEND_DRILL_MOCKPAY_IMAGE       演练 mockpay 镜像（存在则启动；默认 bookfriend-platform-mock-payment:latest）
  BOOKFRIEND_DRILL_MOCKPAY             1=尝试启动 mockpay（默认），0=不启动
  BOOKFRIEND_DRILL_RUN_MOCKPAY_RECON   1=smoke 内触发 mockpay recon run（默认，需启动 mockpay），0=跳过
  BOOKFRIEND_DRILL_MYSQL_IMAGE / REDIS_IMAGE / APP_TIMEOUT / MYSQL_TIMEOUT / MOCKPAY_TIMEOUT
  BOOKFRIEND_DRILL_APP_PORT            固定宿主机 127.0.0.1 端口（默认自动选 18081-18120）
  BOOKFRIEND_DRILL_REPORT_DIR          报告目录（默认 <backup-dir>/.. 同级 drill-reports）
  BOOKFRIEND_BACKUP_METRICS_DIR        textfile 指标目录（默认 <backup-root>/metrics）
  BOOKFRIEND_DRILL_KEEP=1              等价 --keep
  BOOKFRIEND_DRILL_RPO_PRE_TOKEN / POST_TOKEN / RPO_SECONDS
  BOOKFRIEND_SKIP_CHECKSUM=1           允许缺少 SHA256SUMS（不推荐）
EOF
}

project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
keep="${BOOKFRIEND_DRILL_KEEP:-0}"
app_enabled="${BOOKFRIEND_DRILL_APP:-1}"
app_image="${BOOKFRIEND_DRILL_APP_IMAGE:-bookfriend-platform-commerce-core:latest}"
mockpay_image="${BOOKFRIEND_DRILL_MOCKPAY_IMAGE:-bookfriend-platform-mock-payment:latest}"
mockpay_enabled="${BOOKFRIEND_DRILL_MOCKPAY:-1}"
run_mockpay_recon="${BOOKFRIEND_DRILL_RUN_MOCKPAY_RECON:-1}"
mysql_image="${BOOKFRIEND_DRILL_MYSQL_IMAGE:-mysql:8.4.13}"
redis_image="${BOOKFRIEND_DRILL_REDIS_IMAGE:-redis:8.12.2}"
mysql_timeout="${BOOKFRIEND_DRILL_MYSQL_TIMEOUT:-90}"
mockpay_timeout="${BOOKFRIEND_DRILL_MOCKPAY_TIMEOUT:-90}"
app_timeout="${BOOKFRIEND_DRILL_APP_TIMEOUT:-180}"
report_dir_default="${BOOKFRIEND_DRILL_REPORT_DIR:-$backup_root/drill-reports}"
metrics_dir="${BOOKFRIEND_BACKUP_METRICS_DIR:-$backup_root/metrics}"
app_port="${BOOKFRIEND_DRILL_APP_PORT:-}"
rpo_pre_token="${BOOKFRIEND_DRILL_RPO_PRE_TOKEN:-}"
rpo_post_token="${BOOKFRIEND_DRILL_RPO_POST_TOKEN:-}"
rpo_seconds_override="${BOOKFRIEND_DRILL_RPO_SECONDS:-}"
report_file_override=""
dir_arg=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --keep) keep=1; shift ;;
    --skip-app) app_enabled=0; shift ;;
    --no-mockpay-recon) run_mockpay_recon=0; shift ;;
    --rpo-pre) rpo_pre_token="${2:-}"; shift 2 ;;
    --rpo-post) rpo_post_token="${2:-}"; shift 2 ;;
    --report) report_file_override="${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    -*) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
    *)
      if [[ -n "$dir_arg" ]]; then
        echo "unexpected argument: $1" >&2
        usage >&2
        exit 2
      fi
      dir_arg="$1"
      shift
      ;;
  esac
done

for flag_name in keep app_enabled mockpay_enabled run_mockpay_recon; do
  flag_value="${!flag_name}"
  case "$flag_value" in
    0|1) ;;
    *) echo "$flag_name must be 0 or 1 (got: $flag_value)" >&2; exit 2 ;;
  esac
done
for number_name in mysql_timeout mockpay_timeout app_timeout; do
  number_value="${!number_name}"
  if ! bf_is_uint "$number_value" || (( number_value < 1 )); then
    echo "$number_name must be a positive integer (got: $number_value)" >&2
    exit 2
  fi
done
if [[ -n "$app_port" ]] && { ! bf_is_uint "$app_port" || (( app_port < 1 || app_port > 65535 )); }; then
  echo "BOOKFRIEND_DRILL_APP_PORT must be 1-65535 (got: $app_port)" >&2
  exit 2
fi
for token_name in rpo_pre_token rpo_post_token; do
  token_value="${!token_name}"
  if [[ -n "$token_value" && ! "$token_value" =~ ^[A-Za-z0-9_-]{8,64}$ ]]; then
    echo "invalid RPO marker token for $token_name" >&2
    exit 2
  fi
done
if [[ -n "$rpo_seconds_override" ]] && ! bf_is_uint "$rpo_seconds_override"; then
  echo "BOOKFRIEND_DRILL_RPO_SECONDS must be a non-negative integer" >&2
  exit 2
fi

if [[ -n "$dir_arg" ]]; then
  dir="$dir_arg"
else
  dir="$(ls -1dt "$backup_root"/20* 2>/dev/null | head -1 || true)"
fi
if [[ -z "${dir:-}" || ! -d "$dir" ]]; then
  echo "usage: restore-drill.sh [backup-dir] (no backup found under $backup_root)" >&2
  exit 1
fi
dir="$(cd "$dir" && pwd)"
if [[ ! -f "$dir/foundation.sql.gz" ]]; then
  echo "foundation.sql.gz not found in $dir" >&2
  exit 1
fi

stamp="$(date +%Y%m%d-%H%M%S)"
log_dir="$backup_root/logs"
mkdir -p "$log_dir" 2>/dev/null || true
chmod 700 "$log_dir" 2>/dev/null || true
BF_LOG_FILE="${BOOKFRIEND_DRILL_LOG:-$log_dir/restore-drill.log}"
if [[ -n "$report_file_override" ]]; then
  report_dir="$(dirname "$report_file_override")"
  report_file="$report_file_override"
else
  report_dir="$report_dir_default"
  report_file="$report_dir/restore-drill-$stamp.report"
fi
mkdir -p "$report_dir"
chmod 700 "$report_dir" 2>/dev/null || true
: >"$report_file"
chmod 600 "$report_file"

tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/bf-restore-drill.XXXXXX")"

compose_files_text="${BOOKFRIEND_COMPOSE_FILES:-${COMPOSE_FILE:-}}"
declare -a compose_files=()
if [[ -n "$compose_files_text" ]]; then
  IFS=':' read -r -a compose_files <<<"$compose_files_text"
fi
declare -a compose=(docker compose -p "$project")
for _compose_file in "${compose_files[@]}"; do
  compose+=(-f "$_compose_file")
done

drill_start_epoch="$(date +%s)"
drill_start_ms="$(bf_now_ms)"
failed_stage="init"
measured_rto_seconds=0
measured_rpo_seconds=0
restore_start_ms=""
restore_started_at=""
app_start_seconds=0
smoke_duration_ms=0
db_restore_ms=0
volumes_restore_ms=0
app_c=""
mockpay_c=""
redis_c=""
mysql_c=""
mysql_vol=""
network=""
vol_dir=""
cleanup_done=0

report() {
  printf '%s\n' "$*" >>"$report_file"
  printf '%s\n' "$*"
}

fail_drill() {
  failed_stage="$1"
  shift
  bf_log ERROR "$*"
  exit 1
}

cleanup_resources() {
  local c
  for c in "$app_c" "$mockpay_c" "$redis_c" "$mysql_c"; do
    if [[ -n "$c" ]]; then
      docker rm -f "$c" >/dev/null 2>&1 || true
    fi
  done
  if [[ -n "$mysql_vol" ]]; then
    docker volume rm "$mysql_vol" >/dev/null 2>&1 || true
  fi
  if [[ -n "$network" ]]; then
    docker network rm "$network" >/dev/null 2>&1 || true
  fi
  if [[ -n "$vol_dir" ]]; then
    rm -rf "$vol_dir" 2>/dev/null || true
  fi
  return 0
}

write_drill_metrics() {
  local status="$1"
  local prom_file="$metrics_dir/bookfriend_restore_drill.prom"
  local now prev_success prev_failure prev_rto prev_rpo last_success last_failure rto rpo content
  now="$(date +%s)"
  prev_success="$(bf_read_prom_value "$prom_file" bookfriend_restore_drill_last_success_timestamp_seconds)"
  prev_failure="$(bf_read_prom_value "$prom_file" bookfriend_restore_drill_last_failure_timestamp_seconds)"
  prev_rto="$(bf_read_prom_value "$prom_file" bookfriend_restore_drill_last_rto_seconds)"
  prev_rpo="$(bf_read_prom_value "$prom_file" bookfriend_restore_drill_last_rpo_seconds)"
  bf_is_uint "$prev_success" || prev_success=0
  bf_is_uint "$prev_failure" || prev_failure=0
  bf_is_uint "$prev_rto" || prev_rto=0
  bf_is_uint "$prev_rpo" || prev_rpo=0
  if [[ "$status" == "1" ]]; then
    last_success="$now"
    last_failure="$prev_failure"
    rto="$measured_rto_seconds"
    rpo="$measured_rpo_seconds"
  else
    last_success="$prev_success"
    last_failure="$now"
    rto="$prev_rto"
    rpo="$prev_rpo"
  fi
  content="# HELP bookfriend_restore_drill_last_status Last restore drill status: 1=success, 0=failure.
# TYPE bookfriend_restore_drill_last_status gauge
bookfriend_restore_drill_last_status $status
# HELP bookfriend_restore_drill_last_success_timestamp_seconds Unix seconds of the last successful restore drill.
# TYPE bookfriend_restore_drill_last_success_timestamp_seconds gauge
bookfriend_restore_drill_last_success_timestamp_seconds $last_success
# HELP bookfriend_restore_drill_last_attempt_timestamp_seconds Unix seconds when the last restore drill started.
# TYPE bookfriend_restore_drill_last_attempt_timestamp_seconds gauge
bookfriend_restore_drill_last_attempt_timestamp_seconds $drill_start_epoch
# HELP bookfriend_restore_drill_last_rto_seconds Measured end-to-end restore RTO seconds of the last successful drill.
# TYPE bookfriend_restore_drill_last_rto_seconds gauge
bookfriend_restore_drill_last_rto_seconds $rto
# HELP bookfriend_restore_drill_last_rpo_seconds Measured RPO upper bound seconds (0 when not measured) of the last successful drill.
# TYPE bookfriend_restore_drill_last_rpo_seconds gauge
bookfriend_restore_drill_last_rpo_seconds $rpo
# HELP bookfriend_restore_drill_last_failure_timestamp_seconds Unix seconds of the last failed restore drill (0 if none).
# TYPE bookfriend_restore_drill_last_failure_timestamp_seconds gauge
bookfriend_restore_drill_last_failure_timestamp_seconds $last_failure"
  if ! bf_write_prom "$metrics_dir" "bookfriend_restore_drill.prom" "$content"; then
    bf_log WARN "failed to write restore drill metrics to $metrics_dir/bookfriend_restore_drill.prom"
  fi
}

finish() {
  local rc=$?
  trap - EXIT INT TERM
  set +e
  if [[ "$keep" == "1" ]]; then
    report "drill_keep=1"
    echo "kept resources: app=${app_c:-none} mockpay=${mockpay_c:-none} redis=${redis_c:-none} mysql=${mysql_c:-none} volume=${mysql_vol:-none} network=${network:-none} vol_dir=${vol_dir:-none}" >&2
  else
    cleanup_resources
  fi
  local end_epoch
  end_epoch="$(date +%s)"
  if (( rc == 0 )); then
    report "drill_status=OK"
    report "drill_completed_at=$(bf_now_iso)"
    report "drill_total_seconds=$((end_epoch - drill_start_epoch))"
    report "report_file=$report_file"
    write_drill_metrics 1
    bf_log INFO "restore drill OK backup=$dir report=$report_file rto_seconds=$measured_rto_seconds"
    echo "restore drill completed successfully for $dir (report: $report_file)"
  else
    report "drill_status=FAILED"
    report "failed_stage=$failed_stage"
    report "exit_code=$rc"
    report "drill_completed_at=$(bf_now_iso)"
    report "drill_total_seconds=$((end_epoch - drill_start_epoch))"
    report "report_file=$report_file"
    write_drill_metrics 0
    bf_log ERROR "restore drill FAILED stage=$failed_stage exit=$rc backup=$dir report=$report_file"
    echo "RESTORE DRILL FAILED stage=$failed_stage exit=$rc report=$report_file" >&2
  fi
  rm -rf "$tmp_dir" 2>/dev/null
  exit "$rc"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

rand_hex() {
  local bytes="$1"
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex "$bytes"
  else
    head -c "$bytes" /dev/urandom | sha256sum | cut -c1-$((bytes * 2))
  fi
}

pick_port() {
  local p
  for p in $(seq 18081 18120); do
    if ! (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null; then
      echo "$p"
      return 0
    fi
  done
  return 1
}

metadata_get() {
  local key="$1"
  if [[ -f "$dir/metadata.txt" ]]; then
    awk -F= -v k="$key" '$1 == k { sub(/^[^=]*=/, ""); print; exit }' "$dir/metadata.txt"
  fi
}

db_summary_sql='
  SELECT CONCAT(
    "tables=", (SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = "foundation"),
    " flyway=", (SELECT COALESCE(MAX(CAST(version AS UNSIGNED)), 0) FROM flyway_schema_history),
    " users=", (SELECT COUNT(*) FROM acct_users),
    " books=", (SELECT COUNT(*) FROM cat_books),
    " orders=", (SELECT COUNT(*) FROM ord_orders),
    " payments=", (SELECT COUNT(*) FROM pay_payments),
    " refunds=", (SELECT COUNT(*) FROM pay_refunds),
    " recon=", (SELECT COUNT(*) FROM recon_reports),
    " manifests=", (SELECT COUNT(*) FROM common_archive_manifests)
  );
'
summary_value() {
  local summary="$1" key="$2"
  printf '%s\n' "$summary" | tr ' ' '\n' | awk -F= -v k="$key" '$1 == k { print $2; exit }'
}

# ---------------- prechecks ----------------
failed_stage="precheck"
bf_require_cmd docker gzip tar sha256sum date awk sed find
if [[ "$app_enabled" == "1" ]]; then
  bf_require_cmd curl
fi

metadata_state="missing"
if [[ -f "$dir/metadata.txt" ]]; then
  metadata_state="present"
fi
backup_stamp="$(metadata_get backup_stamp)"
backup_created_at="$(metadata_get created_at)"
backup_created_epoch="$(metadata_get created_at_epoch)"
backup_consistency="$(metadata_get consistency)"
data_done_epoch="$(metadata_get data_snapshot_completed_epoch)"
if [[ -z "$backup_created_epoch" || ! "$backup_created_epoch" =~ ^[0-9]+$ ]]; then
  if [[ -n "$backup_created_at" ]]; then
    backup_created_epoch="$(date -d "$backup_created_at" +%s 2>/dev/null || echo 0)"
  else
    backup_created_epoch=0
  fi
fi
if [[ -z "$data_done_epoch" || ! "$data_done_epoch" =~ ^[0-9]+$ ]]; then
  data_done_epoch=0
fi
now_epoch="$(date +%s)"
backup_age_seconds=0
if (( backup_created_epoch > 0 && now_epoch >= backup_created_epoch )); then
  backup_age_seconds=$((now_epoch - backup_created_epoch))
fi

report "backup_dir=$dir"
report "backup_stamp=${backup_stamp:-unknown}"
report "metadata=$metadata_state"
report "backup_consistency=${backup_consistency:-unknown}"
report "backup_created_at=${backup_created_at:-unknown}"
report "backup_age_seconds=$backup_age_seconds"

failed_stage="verify-backup"
if [[ -f "$dir/SHA256SUMS" ]]; then
  if ! (cd "$dir" && sha256sum -c SHA256SUMS >>"$BF_LOG_FILE" 2>&1); then
    fail_drill verify-backup "SHA256SUMS verification failed in $dir"
  fi
  report "sha256sums=ok"
elif [[ "${BOOKFRIEND_SKIP_CHECKSUM:-0}" == "1" ]]; then
  report "sha256sums=skipped"
  bf_log WARN "SHA256SUMS missing; checksum verification skipped (BOOKFRIEND_SKIP_CHECKSUM=1)"
else
  fail_drill verify-backup "SHA256SUMS missing in $dir (set BOOKFRIEND_SKIP_CHECKSUM=1 to override)"
fi
gzip -t "$dir/foundation.sql.gz" || fail_drill verify-backup "foundation.sql.gz is corrupt"
for f in "$dir"/*.tar.gz; do
  if [[ -f "$f" ]]; then
    tar tzf "$f" >/dev/null || fail_drill verify-backup "tar archive is corrupt: $f"
  fi
done
report "gzip_tar_validation=ok"

# ---------------- production reference counts (read-only, optional) ----------------
failed_stage="reference-counts"
prod_summary=""
prod_reference="unavailable"
prod_container="$("${compose[@]}" ps -q mysql 2>/dev/null | head -1 || true)"
if [[ -n "$prod_container" && "$(docker inspect -f '{{.State.Running}}' "$prod_container" 2>/dev/null || true)" == "true" ]]; then
  if prod_summary="$(bf_container_mysql_query "$prod_container" "$db_summary_sql" 2>/dev/null)"; then
    prod_reference="available"
  else
    prod_summary=""
    bf_log WARN "production reference query failed; continuing without reference counts"
  fi
fi
report "prod_reference=$prod_reference"
if [[ -n "$prod_summary" ]]; then
  for kv in $prod_summary; do
    report "prod_${kv}"
  done
fi

# ---------------- isolated mysql + restore ----------------
tmp_pw="$(rand_hex 16)"
mysql_env="$tmp_dir/mysql.env"
cat >"$mysql_env" <<EOF
MYSQL_ROOT_PASSWORD=$tmp_pw
MYSQL_DATABASE=foundation
TZ=Asia/Shanghai
EOF
chmod 600 "$mysql_env"

failed_stage="isolated-network"
network="bf-restore-drill-${stamp}-$$-net"
docker network create "$network" >/dev/null

failed_stage="isolated-mysql-start"
mysql_c="bf-restore-drill-${stamp}-$$-mysql"
mysql_vol="bf-restore-drill-${stamp}-$$-mysql"
docker run -d --name "$mysql_c" --network "$network" --network-alias mysql \
  --env-file "$mysql_env" -v "$mysql_vol:/var/lib/mysql" "$mysql_image" >/dev/null
mysql_ready=0
mysql_deadline=$(( $(date +%s) + mysql_timeout ))
while (( $(date +%s) < mysql_deadline )); do
  if docker exec "$mysql_c" sh -c 'mysqladmin ping -h127.0.0.1 -uroot -p"$MYSQL_ROOT_PASSWORD" --silent' >/dev/null 2>&1; then
    mysql_ready=1
    break
  fi
  sleep 1
done
if (( mysql_ready != 1 )); then
  docker logs --tail 60 "$mysql_c" >>"$BF_LOG_FILE" 2>&1 || true
  fail_drill isolated-mysql-start "isolated mysql not ready after ${mysql_timeout}s"
fi
report "isolated_mysql=ready"

failed_stage="db-restore"
restore_started_at="$(bf_now_iso)"
restore_start_ms="$(bf_now_ms)"
gunzip -c "$dir/foundation.sql.gz" | docker exec -i "$mysql_c" sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" foundation'
db_restore_ms=$(( $(bf_now_ms) - restore_start_ms ))
report "db_restore_ms=$db_restore_ms"

restored_summary="$(bf_container_mysql_query "$mysql_c" "$db_summary_sql")"
for kv in $restored_summary; do
  report "db_${kv}"
done
db_tables="$(summary_value "$restored_summary" tables)"
db_flyway="$(summary_value "$restored_summary" flyway)"
db_users="$(summary_value "$restored_summary" users)"
db_books="$(summary_value "$restored_summary" books)"
db_orders="$(summary_value "$restored_summary" orders)"
db_payments="$(summary_value "$restored_summary" payments)"
db_refunds="$(summary_value "$restored_summary" refunds)"
db_recon="$(summary_value "$restored_summary" recon)"
db_manifests="$(summary_value "$restored_summary" manifests)"

reference_compared=0
reference_match=1
reference_diff=""
if [[ -n "$prod_summary" ]]; then
  for key in users books orders payments refunds recon manifests; do
    pv="$(summary_value "$prod_summary" "$key")"
    rv="$(summary_value "$restored_summary" "$key")"
    if [[ -n "$pv" && -n "$rv" ]]; then
      reference_compared=1
      if [[ "$pv" != "$rv" ]]; then
        reference_match=0
        reference_diff="${reference_diff:+$reference_diff,}$key(prod=$pv,restored=$rv)"
      fi
    fi
  done
fi
if (( reference_compared == 0 )); then
  report "prod_reference_match=unknown"
elif (( reference_match == 1 )); then
  report "prod_reference_match=1"
else
  report "prod_reference_match=0"
  report "prod_reference_diff=$reference_diff"
  bf_log WARN "restored counts differ from current production reference (informational; prod may have newer writes): $reference_diff"
fi

# ---------------- restore volumes ----------------
failed_stage="volumes-restore"
vol_dir="$(mktemp -d "${TMPDIR:-/tmp}/bf-restore-vol.XXXXXX")"
volumes_start_ms="$(bf_now_ms)"
for name in uploads python-data archive; do
  if [[ -f "$dir/$name.tar.gz" ]]; then
    mkdir -p "$vol_dir/$name"
    tar xzf "$dir/$name.tar.gz" -C "$vol_dir/$name"
    files="$(find "$vol_dir/$name" -type f | wc -l | tr -d ' ')"
    bytes="$(du -sb "$vol_dir/$name" | cut -f1)"
    report "${name}_files=$files"
    report "${name}_bytes=$bytes"
  else
    report "${name}_files=skipped"
    bf_log WARN "volume archive not found: $name.tar.gz"
  fi
done
volumes_restore_ms=$(( $(bf_now_ms) - volumes_start_ms ))
report "volumes_restore_ms=$volumes_restore_ms"

failed_stage="uploads-verify"
uploads_files_verified=0
uploads_readable=1
if [[ -d "$vol_dir/uploads" ]]; then
  while IFS= read -r upload_file; do
    uploads_files_verified=$((uploads_files_verified + 1))
    if ! sha256sum "$upload_file" >/dev/null 2>&1; then
      uploads_readable=0
      bf_log ERROR "uploaded file unreadable after restore: $upload_file"
      break
    fi
  done < <(find "$vol_dir/uploads" -type f -print)
fi
report "uploads_files_verified=$uploads_files_verified"
report "uploads_readable=$uploads_readable"
if (( uploads_readable != 1 )); then
  fail_drill uploads-verify "restored uploads contain unreadable files"
fi

# ---------------- archive manifest full verification ----------------
failed_stage="manifest-verify"
set +e
manifest_out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$vol_dir/archive" --mysql-container "$mysql_c" 2>>"$BF_LOG_FILE")"
manifest_rc=$?
set -e
while IFS= read -r line; do
  if [[ -n "$line" ]]; then
    report "$line"
  fi
done <<<"$manifest_out"
if (( manifest_rc != 0 )); then
  fail_drill manifest-verify "archive manifest verification failed (missing/mismatch/invalid paths)"
fi
if printf '%s\n' "$manifest_out" | grep -q '^archive_manifest_verification=ok-with-orphans$'; then
  bf_log WARN "archive volume contains orphan files not referenced by common_archive_manifests (reported, not failing)"
fi

# ---------------- RPO marker verification ----------------
failed_stage="rpo-marker"
if [[ -n "$rpo_pre_token" ]]; then
  rpo_pre_sql="SELECT COUNT(*), COALESCE(CAST(UNIX_TIMESTAMP(MIN(created_at)) AS UNSIGNED), 0) FROM common_audit WHERE action = 'RPO_MARKER' AND INSTR(detail_json, '\"marker\":\"${rpo_pre_token}\"') > 0;"
  rpo_pre_row="$(bf_container_mysql_query "$mysql_c" "$rpo_pre_sql" | head -1 | tr -d '\r')"
  IFS=$'\t' read -r rpo_pre_count rpo_pre_epoch <<<"$rpo_pre_row"
  if ! bf_is_uint "${rpo_pre_count:-}" || (( rpo_pre_count < 1 )); then
    fail_drill rpo-marker "pre-backup RPO marker was not found in restored database"
  fi
  report "rpo_marker_pre=present"
  report "rpo_marker_pre_created_at_epoch=${rpo_pre_epoch:-0}"
else
  report "rpo_marker_pre=not-provided"
  rpo_pre_epoch=0
fi
if [[ -n "$rpo_post_token" ]]; then
  rpo_post_sql="SELECT COUNT(*) FROM common_audit WHERE action = 'RPO_MARKER' AND INSTR(detail_json, '\"marker\":\"${rpo_post_token}\"') > 0;"
  rpo_post_count="$(bf_container_mysql_query "$mysql_c" "$rpo_post_sql" | head -1 | tr -d '\r\n')"
  if ! bf_is_uint "${rpo_post_count:-}" || (( rpo_post_count != 0 )); then
    fail_drill rpo-marker "post-backup RPO marker must NOT be present in restored database (found $rpo_post_count)"
  fi
  report "rpo_marker_post_in_restore=absent"
else
  report "rpo_marker_post_in_restore=not-provided"
fi
if [[ -n "$rpo_pre_token" ]] && bf_is_uint "${rpo_pre_epoch:-}" && (( rpo_pre_epoch > 0 )) && (( data_done_epoch > 0 )); then
  if (( data_done_epoch >= rpo_pre_epoch )); then
    measured_rpo_seconds=$((data_done_epoch - rpo_pre_epoch))
  else
    measured_rpo_seconds=0
  fi
  report "rpo_upper_bound_seconds=$measured_rpo_seconds"
elif [[ -n "$rpo_seconds_override" ]]; then
  measured_rpo_seconds="$rpo_seconds_override"
  report "rpo_upper_bound_seconds=$measured_rpo_seconds"
else
  report "rpo_upper_bound_seconds=not-measured"
fi

# ---------------- core recon SQL checks (DB only) ----------------
failed_stage="recon-sql"
set +e
recon_out="$(bash scripts/recon-sql-check.sh --container "$mysql_c" 2>>"$BF_LOG_FILE")"
recon_rc=$?
set -e
while IFS= read -r line; do
  if [[ -n "$line" ]]; then
    report "$line"
  fi
done <<<"$recon_out"
if (( recon_rc != 0 )); then
  fail_drill recon-sql "core recon SQL checks failed"
fi

recon_latest="$(bf_container_mysql_query "$mysql_c" "SELECT COALESCE((SELECT status FROM recon_reports ORDER BY id DESC LIMIT 1), 'NONE');" 2>/dev/null | head -1 | tr -d '\r\n' || true)"
mockpay_recon_latest="$(bf_container_mysql_query "$mysql_c" "SELECT COALESCE((SELECT status FROM mockpay_recon_reports ORDER BY id DESC LIMIT 1), 'NONE');" 2>/dev/null | head -1 | tr -d '\r\n' || true)"
report "recon_latest=${recon_latest:-UNKNOWN}"
report "mockpay_recon_latest=${mockpay_recon_latest:-UNKNOWN}"
if [[ "$recon_latest" == "MISMATCH" || "$mockpay_recon_latest" == "MISMATCH" ]]; then
  fail_drill recon-latest "restored database contains MISMATCH reconciliation state"
fi

# ---------------- application-level verification ----------------
mockpay_started=0
if [[ "$app_enabled" != "1" ]]; then
  report "app_level=skipped"
else
  failed_stage="app-image"
  if ! docker image inspect "$app_image" >/dev/null 2>&1; then
    fail_drill app-image "app image not found: $app_image (set BOOKFRIEND_DRILL_APP=0 to skip app-level checks)"
  fi
  if [[ "$mockpay_enabled" == "1" ]] && docker image inspect "$mockpay_image" >/dev/null 2>&1; then
    mockpay_started=1
  else
    mockpay_started=0
    run_mockpay_recon=0
    if [[ "$mockpay_enabled" == "1" ]]; then
      bf_log WARN "mockpay image not found ($mockpay_image); starting core without isolated mock-payment"
    fi
  fi

  failed_stage="isolated-redis-start"
  redis_c="bf-restore-drill-${stamp}-$$-redis"
  docker run -d --name "$redis_c" --network "$network" --network-alias redis "$redis_image" \
    redis-server --save "" --appendonly no >/dev/null
  redis_ready=0
  redis_deadline=$(( $(date +%s) + 30 ))
  while (( $(date +%s) < redis_deadline )); do
    if docker exec "$redis_c" redis-cli ping 2>/dev/null | grep -q 'PONG'; then
      redis_ready=1
      break
    fi
    sleep 1
  done
  if (( redis_ready != 1 )); then
    fail_drill isolated-redis-start "isolated redis not ready after 30s"
  fi
  report "isolated_redis=ready"

  drill_jwt_secret="$(rand_hex 32)"
  drill_internal_secret="$(rand_hex 24)"
  drill_channel_secret="$(rand_hex 24)"
  drill_callback_secret="$(rand_hex 24)"
  app_env="$tmp_dir/app.env"
  cat >"$app_env" <<EOF
TZ=Asia/Shanghai
SPRING_PROFILES_ACTIVE=prod
SPRING_DATASOURCE_URL=jdbc:mysql://mysql:3306/foundation?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
SPRING_DATASOURCE_USERNAME=root
SPRING_DATASOURCE_PASSWORD=$tmp_pw
REDIS_HOST=redis
REDIS_PORT=6379
BOOKFRIEND_JWT_SECRET=$drill_jwt_secret
BOOKFRIEND_INTERNAL_AUTH_SECRET=$drill_internal_secret
BOOKFRIEND_PAYMENT_CHANNEL_SECRET=$drill_channel_secret
BOOKFRIEND_PAYMENT_CALLBACK_SECRET=$drill_callback_secret
BOOKFRIEND_PAYMENT_CHANNEL_BASE_URL=http://mock-payment:8091
BOOKFRIEND_PAYMENT_CALLBACK_URL=http://commerce-core:8081/api/payments/mock/callback
BOOKFRIEND_MQ_ENABLED=false
BOOKFRIEND_TRACING_SAMPLING=0
BOOKFRIEND_UPLOADS_DIR=/data/uploads
BOOKFRIEND_ARCHIVE_DIR=/data/archive
EOF
  chmod 600 "$app_env"

  if [[ "$mockpay_started" == "1" ]]; then
    failed_stage="isolated-mockpay-start"
    mockpay_env="$tmp_dir/mockpay.env"
    cat >"$mockpay_env" <<EOF
TZ=Asia/Shanghai
SPRING_PROFILES_ACTIVE=prod
SPRING_DATASOURCE_URL=jdbc:mysql://mysql:3306/foundation?useUnicode=true&characterEncoding=utf8&serverTimezone=Asia/Shanghai
SPRING_DATASOURCE_USERNAME=root
SPRING_DATASOURCE_PASSWORD=$tmp_pw
BOOKFRIEND_PAYMENT_CHANNEL_SECRET=$drill_channel_secret
BOOKFRIEND_PAYMENT_CALLBACK_SECRET=$drill_callback_secret
BOOKFRIEND_MOCKPAY_TEST_MODE=false
BOOKFRIEND_MOCKPAY_PAY_URL_BASE=http://mock-payment:8091
EOF
    chmod 600 "$mockpay_env"
    mockpay_c="bf-restore-drill-${stamp}-$$-mockpay"
    docker run -d --name "$mockpay_c" --network "$network" --network-alias mock-payment \
      --env-file "$mockpay_env" "$mockpay_image" >/dev/null
    mockpay_ready=0
    mockpay_deadline=$(( $(date +%s) + mockpay_timeout ))
    while (( $(date +%s) < mockpay_deadline )); do
      if docker exec "$mockpay_c" curl -fsS --max-time 2 http://127.0.0.1:8091/actuator/health/readiness >/dev/null 2>&1; then
        mockpay_ready=1
        break
      fi
      sleep 1
    done
    if (( mockpay_ready != 1 )); then
      docker logs --tail 60 "$mockpay_c" >>"$BF_LOG_FILE" 2>&1 || true
      fail_drill isolated-mockpay-start "isolated mock-payment not ready after ${mockpay_timeout}s"
    fi
    report "isolated_mockpay=ready"
  else
    report "isolated_mockpay=not-started"
  fi

  failed_stage="app-start"
  if [[ -z "$app_port" ]]; then
    app_port="$(pick_port)" || fail_drill app-start "no free port in 18081-18120 for isolated app"
  fi
  app_c="bf-restore-drill-${stamp}-$$-app"
  app_started_epoch="$(date +%s)"
  docker run -d --name "$app_c" --network "$network" --network-alias commerce-core \
    -p "127.0.0.1:${app_port}:8081" \
    -v "$vol_dir/uploads:/data/uploads" -v "$vol_dir/archive:/data/archive" \
    --env-file "$app_env" "$app_image" >/dev/null
  app_ready=0
  app_deadline=$(( app_started_epoch + app_timeout ))
  while (( $(date +%s) < app_deadline )); do
    if readiness_body="$(curl -fsS --max-time 3 "http://127.0.0.1:${app_port}/actuator/health/readiness" 2>/dev/null)" \
       && printf '%s' "$readiness_body" | grep -q '"status":"UP"'; then
      app_ready=1
      break
    fi
    sleep 2
  done
  app_start_seconds=$(( $(date +%s) - app_started_epoch ))
  if (( app_ready != 1 )); then
    docker logs --tail 100 "$app_c" >>"$BF_LOG_FILE" 2>&1 || true
    fail_drill app-start "isolated commerce-core not ready after ${app_timeout}s on 127.0.0.1:${app_port} (logs: $BF_LOG_FILE)"
  fi
  report "app_ready=ok"
  report "app_start_seconds=$app_start_seconds"
  report "app_port=$app_port"
  report "app_image=$app_image"
  report "mockpay_started=$mockpay_started"
  report "mockpay_recon_run_enabled=$run_mockpay_recon"

  # 提取已恢复数据上下文（真实用户/订单/支付/退款/目录/管理员），供 smoke 用过演练实例自己的 secret 读取。
  failed_stage="context-extract"
  ctx_file="$tmp_dir/drill-context.txt"
  : >"$ctx_file"
  extract_ctx() {
    local prefix="$1" sql="$2" row a b c d e f
    row="$(bf_container_mysql_query "$mysql_c" "$sql" 2>>"$BF_LOG_FILE" | head -1 | tr -d '\r')"
    if [[ -z "$row" ]]; then
      return 0
    fi
    IFS='|' read -r a b c d e f <<<"$row"
    if [[ -z "${f:-}" ]]; then
      return 0
    fi
    {
      echo "${prefix}_user_id=$b"
      echo "${prefix}_username=$c"
      echo "${prefix}_role=$d"
      echo "${prefix}_token_version=$e"
      echo "${prefix}_must_change=$f"
    } >>"$ctx_file"
    printf '%s' "$a"
  }
  book_id="$(extract_ctx book_owner "SELECT CONCAT_WS('|', b.id, u.id, u.username, u.role, u.token_version, u.must_change_password) FROM cat_books b JOIN acct_users u ON u.id = b.owner_user_id WHERE u.status = 'ACTIVE' ORDER BY b.id DESC LIMIT 1;")"
  if [[ -n "$book_id" ]]; then
    echo "book_id=$book_id" >>"$ctx_file"
  fi
  order_id="$(extract_ctx order_owner "SELECT CONCAT_WS('|', o.id, u.id, u.username, u.role, u.token_version, u.must_change_password) FROM ord_orders o JOIN acct_users u ON u.id = o.user_id WHERE u.status = 'ACTIVE' ORDER BY o.id DESC LIMIT 1;")"
  if [[ -n "$order_id" ]]; then
    echo "order_id=$order_id" >>"$ctx_file"
  fi
  payment_no="$(extract_ctx payment_owner "SELECT CONCAT_WS('|', p.payment_no, u.id, u.username, u.role, u.token_version, u.must_change_password) FROM pay_payments p JOIN acct_users u ON u.id = p.user_id WHERE u.status = 'ACTIVE' ORDER BY p.id DESC LIMIT 1;")"
  if [[ -n "$payment_no" ]]; then
    echo "payment_no=$payment_no" >>"$ctx_file"
  fi
  refund_no="$(extract_ctx refund_owner "SELECT CONCAT_WS('|', r.refund_no, u.id, u.username, u.role, u.token_version, u.must_change_password) FROM pay_refunds r JOIN acct_users u ON u.id = r.user_id WHERE u.status = 'ACTIVE' ORDER BY r.id DESC LIMIT 1;")"
  if [[ -n "$refund_no" ]]; then
    echo "refund_no=$refund_no" >>"$ctx_file"
  fi
  admin_row="$(bf_container_mysql_query "$mysql_c" "SELECT CONCAT_WS('|', u.id, u.username, u.role, u.token_version, u.must_change_password) FROM acct_users u WHERE u.role = 'ADMIN' AND u.status = 'ACTIVE' ORDER BY u.id LIMIT 1;" 2>>"$BF_LOG_FILE" | head -1 | tr -d '\r')"
  if [[ -n "$admin_row" ]]; then
    IFS='|' read -r admin_id admin_username admin_role admin_ver admin_must <<<"$admin_row"
    if [[ -n "${admin_must:-}" ]]; then
      {
        echo "admin_id=$admin_id"
        echo "admin_user_id=$admin_id"
        echo "admin_username=$admin_username"
        echo "admin_role=$admin_role"
        echo "admin_token_version=$admin_ver"
        echo "admin_must_change=$admin_must"
      } >>"$ctx_file"
    fi
  fi
  if [[ -n "$book_id" ]]; then report "context_book=present"; else report "context_book=none"; fi
  if [[ -n "$order_id" ]]; then report "context_order=present"; else report "context_order=none"; fi
  if [[ -n "$payment_no" ]]; then report "context_payment=present"; else report "context_payment=none"; fi
  if [[ -n "$refund_no" ]]; then report "context_refund=present"; else report "context_refund=none"; fi
  if [[ -n "${admin_id:-}" ]]; then report "context_admin=present"; else report "context_admin=none"; fi

  failed_stage="app-smoke"
  smoke_args=(--base-url "http://127.0.0.1:${app_port}" --context-file "$ctx_file")
  if [[ "$mockpay_started" == "1" && "$run_mockpay_recon" == "1" ]]; then
    smoke_args+=(--run-mockpay-recon)
  fi
  smoke_start_ms="$(bf_now_ms)"
  set +e
  smoke_out="$(BOOKFRIEND_DRILL_JWT_SECRET="$drill_jwt_secret" bash scripts/restore-drill-app-smoke.sh "${smoke_args[@]}" 2>>"$BF_LOG_FILE")"
  smoke_rc=$?
  set -e
  smoke_duration_ms=$(( $(bf_now_ms) - smoke_start_ms ))
  while IFS= read -r line; do
    if [[ -n "$line" ]]; then
      report "$line"
    fi
  done <<<"$smoke_out"
  if (( smoke_rc != 0 )); then
    fail_drill app-smoke "application smoke failed (see $BF_LOG_FILE)"
  fi
  report "smoke_duration_ms=$smoke_duration_ms"

  failed_stage="recon-latest-final"
  recon_latest_final="$(bf_container_mysql_query "$mysql_c" "SELECT COALESCE((SELECT status FROM recon_reports ORDER BY id DESC LIMIT 1), 'NONE');" 2>/dev/null | head -1 | tr -d '\r\n' || true)"
  mockpay_recon_latest_final="$(bf_container_mysql_query "$mysql_c" "SELECT COALESCE((SELECT status FROM mockpay_recon_reports ORDER BY id DESC LIMIT 1), 'NONE');" 2>/dev/null | head -1 | tr -d '\r\n' || true)"
  report "recon_latest_final=${recon_latest_final:-UNKNOWN}"
  report "mockpay_recon_latest_final=${mockpay_recon_latest_final:-UNKNOWN}"
  if [[ "$recon_latest_final" == "MISMATCH" || "$mockpay_recon_latest_final" == "MISMATCH" ]]; then
    fail_drill recon-latest-final "MISMATCH reconciliation state after application verification"
  fi
fi

failed_stage="rto-summary"
rto_end_ms="$(bf_now_ms)"
measured_rto_seconds=$(( (rto_end_ms - restore_start_ms) / 1000 ))
report "restore_started_at=$restore_started_at"
report "restore_completed_at=$(bf_now_iso)"
report "restore_rto_seconds=$measured_rto_seconds"
report "rto_definition=db-restore-start-to-app-smoke-and-recon-complete; app_start_seconds=${app_start_seconds}"
