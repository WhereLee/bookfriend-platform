#!/usr/bin/env bash
# 放大数据 RPO/RTO 实测（仅服务器/Docker 环境；不触碰生产数据）：
#   恢复 source backup 到隔离 MySQL -> 注入放大订单/支付/账本/审计/归档文件/上传文件
#   -> 校验 23 项核心对账 SQL + 归档 manifest -> 以真实备份格式 mysqldump+tar 计时
#   -> 调用 restore-drill.sh 测恢复 DB/卷/应用启动/冒烟/RTO -> 输出报告与 TSV 行。
# 说明：放大备份是离线（无写入）构造，不测 quiesce 停写窗口，RPO 记为 NA（未测）；
#       合成支付早于 V27 且无 channel 关联，mockpay 通道对账将其归为 informational legacy。
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage: amplify-drill.sh [options]

options:
  --source-backup <dir>    种子备份目录（默认取 BOOKFRIEND_BACKUP_DIR 下最新 20* 备份）
  --out <dir>              放大的备份输出目录（默认 <backup-root>/amplified-<stamp>）
  --orders <n>             放大订单数（默认 100000；同步生成 items/payments/pay txns/2 entries）
  --audit-rows <n>         放大 common_audit 行数（默认 100000）
  --archive-files <n>      放大归档文件数 + manifest 行数（默认 1000）
  --upload-files <n>       放大 uploads 文件数（默认 1000）
  --dataset-label <label>  RPO/RTO 表数据集标签（默认 amplified-<orders>-orders）
  --report-dir <dir>       报告目录（默认 <backup-root>/drill-reports）
  --keep                   传给 restore-drill.sh：保留隔离资源
  --skip-app               传给 restore-drill.sh：仅数据层恢复校验（更快）
  --no-mockpay-recon       传给 restore-drill.sh：不触发 mockpay recon run
  --dry-run                只校验参数/种子备份并打印计划（不启动 Docker）
  --print-sql              渲染并打印放大 SQL（不启动 Docker；用于复核/本地 MySQL 验证）
  -h, --help

env:
  BOOKFRIEND_BACKUP_DIR / BOOKFRIEND_DRILL_REPORT_DIR / BOOKFRIEND_DRILL_* （见 restore-drill.sh）
  BOOKFRIEND_AMPLIFY_MYSQL_IMAGE   隔离 MySQL 镜像（默认 mysql:8.4.13）
  BOOKFRIEND_AMPLIFY_MYSQL_TIMEOUT 等待 MySQL 就绪秒数（默认 120）
  BOOKFRIEND_AMPLIFY_MAINTAIN      restore-drill 报告/指标沿用其环境变量
EOF
}

project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
report_dir="${BOOKFRIEND_DRILL_REPORT_DIR:-${BOOKFRIEND_BACKUP_REPORT_DIR:-$backup_root/drill-reports}}"
mysql_image="${BOOKFRIEND_AMPLIFY_MYSQL_IMAGE:-${BOOKFRIEND_DRILL_MYSQL_IMAGE:-mysql:8.4.13}}"
mysql_timeout="${BOOKFRIEND_AMPLIFY_MYSQL_TIMEOUT:-120}"
source_backup=""
out_dir=""
orders=100000
audit_rows=100000
archive_files=1000
upload_files=1000
dataset_label=""
keep=0
skip_app=0
no_mockpay_recon=0
dry_run=0
print_sql=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --source-backup) source_backup="${2:-}"; shift 2 ;;
    --out) out_dir="${2:-}"; shift 2 ;;
    --orders) orders="${2:-}"; shift 2 ;;
    --audit-rows) audit_rows="${2:-}"; shift 2 ;;
    --archive-files) archive_files="${2:-}"; shift 2 ;;
    --upload-files) upload_files="${2:-}"; shift 2 ;;
    --dataset-label) dataset_label="${2:-}"; shift 2 ;;
    --report-dir) report_dir="${2:-}"; shift 2 ;;
    --keep) keep=1; shift ;;
    --skip-app) skip_app=1; shift ;;
    --no-mockpay-recon) no_mockpay_recon=1; shift ;;
    --dry-run) dry_run=1; shift ;;
    --print-sql) print_sql=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

for pair in "orders:$orders" "audit_rows:$audit_rows" "archive_files:$archive_files" "upload_files:$upload_files" "mysql_timeout:$mysql_timeout"; do
  name="${pair%%:*}"
  value="${pair#*:}"
  if ! bf_is_uint "$value"; then
    echo "$name must be a non-negative integer (got: $value)" >&2
    exit 2
  fi
done
if (( orders < 1 || orders > 500000 )); then
  echo "--orders must be 1..500000" >&2
  exit 2
fi
if (( audit_rows > 500000 || archive_files > 5000 || upload_files > 5000 )); then
  echo "--audit-rows/--archive-files/--upload-files over safety limit (500000/5000/5000)" >&2
  exit 2
fi
if [[ -z "$dataset_label" ]]; then
  dataset_label="amplified-${orders}-orders"
fi
if [[ ! "$dataset_label" =~ ^[A-Za-z0-9_.-]{1,48}$ ]]; then
  echo "--dataset-label allows [A-Za-z0-9_.-]{1,48}" >&2
  exit 2
fi

if [[ -z "$source_backup" ]]; then
  source_backup="$(ls -1dt "$backup_root"/20* 2>/dev/null | head -1 || true)"
fi
if [[ -z "${source_backup:-}" || ! -d "$source_backup" || ! -f "$source_backup/foundation.sql.gz" ]]; then
  echo "source backup not found: ${source_backup:-<none under $backup_root>}" >&2
  exit 1
fi
source_backup="$(cd "$source_backup" && pwd)"

stamp="$(date +%Y%m%d-%H%M%S)"
if [[ -z "$out_dir" ]]; then
  out_dir="$backup_root/amplified-$stamp"
fi
if [[ "$print_sql" != "1" && "$dry_run" != "1" && -e "$out_dir" ]]; then
  echo "output dir already exists: $out_dir" >&2
  exit 1
fi
prefix="amp$(date +%Y%m%d%H%M%S)"

render_sql() {
  local dest="$1"
  sed -e "s/{{ORDERS}}/${orders}/g" \
      -e "s/{{AUDIT_ROWS}}/${audit_rows}/g" \
      -e "s/{{PREFIX}}/${prefix}/g" \
      scripts/amplify-drill-data.sql >"$dest"
  if grep -q '{{' "$dest"; then
    echo "unresolved placeholder in rendered amplify SQL" >&2
    return 1
  fi
}

if [[ "$print_sql" == "1" ]]; then
  tmp_sql="$(mktemp "${TMPDIR:-/tmp}/bf-amplify-sql.XXXXXX")"
  trap 'rm -f "$tmp_sql"' EXIT
  render_sql "$tmp_sql"
  cat "$tmp_sql"
  exit 0
fi

if [[ "$dry_run" == "1" ]]; then
  echo "amplify_dry_run=1"
  echo "source_backup=$source_backup"
  echo "out_dir=$out_dir"
  echo "orders=$orders"
  echo "audit_rows=$audit_rows"
  echo "archive_files=$archive_files"
  echo "upload_files=$upload_files"
  echo "prefix=$prefix"
  echo "dataset_label=$dataset_label"
  echo "report_dir=$report_dir"
  echo "mysql_image=$mysql_image"
  echo "sql_template=scripts/amplify-drill-data.sql"
  exit 0
fi

bf_require_cmd docker gzip tar sha256sum date awk sed find curl
mkdir -p "$backup_root" "$report_dir" "$backup_root/logs"
chmod 700 "$backup_root/logs" "$report_dir" 2>/dev/null || true
BF_LOG_FILE="$backup_root/logs/amplify-drill.log"
tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/bf-amplify.XXXXXX")"
work_dir="$tmp_dir/work"
archive_work="$work_dir/archive"
uploads_work="$work_dir/uploads"
mkdir -p "$archive_work" "$uploads_work"
mysql_env="$tmp_dir/mysql.env"
mysql_c="bf-amplify-${stamp}-$$-mysql"
mysql_vol="bf-amplify-${stamp}-$$-mysql"
report_file="$report_dir/amplify-restore-drill-$stamp.report"
markdown_report="$report_dir/amplify-drill-$stamp.md"
measurements_file="${BOOKFRIEND_RPO_RTO_FILE:-$report_dir/rpo-rto-measurements.tsv}"
lock_dir="$backup_root/.amplify.lockdir"
lock_acquired=0
started_epoch="$(date +%s)"

cleanup() {
  local rc=$?
  trap - EXIT INT TERM
  set +e
  if [[ -n "$mysql_c" ]]; then
    docker rm -f "$mysql_c" >/dev/null 2>&1 || true
  fi
  if [[ -n "$mysql_vol" ]]; then
    docker volume rm "$mysql_vol" >/dev/null 2>&1 || true
  fi
  if (( lock_acquired == 1 )); then
    rmdir "$lock_dir" 2>/dev/null || true
  fi
  rm -rf "$tmp_dir" 2>/dev/null
  exit "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if ! mkdir "$lock_dir" 2>/dev/null; then
  bf_log ERROR "another amplify drill is already running ($lock_dir)"
  exit 1
fi
lock_acquired=1

fail_amp() {
  bf_log ERROR "$*"
  {
    echo "# 放大数据 RPO/RTO 实测报告（FAILED）"
    echo
    echo "- 时间：$(date -Iseconds)"
    echo "- 种子备份：$source_backup"
    echo "- 放大输出：$out_dir"
    echo "- 原因：$*"
    echo "- 日志：$BF_LOG_FILE"
    echo "- 放大备份目录保留用于排查（不含有效 SHA256SUMS 时不会被 restore-drill 当作有效备份）。"
  } >"$markdown_report"
  exit 1
}

# 校验种子备份
if [[ ! -f "$source_backup/SHA256SUMS" ]]; then
  fail_amp "source backup missing SHA256SUMS: $source_backup"
fi
if ! (cd "$source_backup" && sha256sum -c SHA256SUMS >>"$BF_LOG_FILE" 2>&1); then
  fail_amp "source backup checksum verification failed"
fi
if ! gzip -t "$source_backup/foundation.sql.gz"; then
  fail_amp "source backup foundation.sql.gz is corrupt"
fi
if [[ -f "$source_backup/archive.tar.gz" ]]; then
  tar xzf "$source_backup/archive.tar.gz" -C "$archive_work" || fail_amp "failed to extract source archive volume"
fi
if [[ -f "$source_backup/uploads.tar.gz" ]]; then
  tar xzf "$source_backup/uploads.tar.gz" -C "$uploads_work" || fail_amp "failed to extract source uploads volume"
fi
bf_log INFO "amplify drill start source=$source_backup out=$out_dir orders=$orders audit=$audit_rows archive=$archive_files uploads=$upload_files prefix=$prefix"

# 隔离 MySQL
tmp_pw="$(if command -v openssl >/dev/null 2>&1; then openssl rand -hex 16; else head -c 16 /dev/urandom | sha256sum | cut -c1-32; fi)"
cat >"$mysql_env" <<EOF
MYSQL_ROOT_PASSWORD=$tmp_pw
MYSQL_DATABASE=foundation
TZ=Asia/Shanghai
EOF
chmod 600 "$mysql_env"
docker run -d --name "$mysql_c" --env-file "$mysql_env" -v "$mysql_vol:/var/lib/mysql" "$mysql_image" >/dev/null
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
  fail_amp "isolated mysql not ready after ${mysql_timeout}s"
fi
bf_log INFO "restoring source backup into isolated mysql"
gunzip -c "$source_backup/foundation.sql.gz" | docker exec -i "$mysql_c" sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" foundation' >>"$BF_LOG_FILE" 2>&1

# 放大 SQL
sql_file="$tmp_dir/amplify.sql"
render_sql "$sql_file"
bf_log INFO "applying amplify SQL"
amplify_start_ms="$(bf_now_ms)"
if ! docker exec -i "$mysql_c" sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation' <"$sql_file" >>"$BF_LOG_FILE" 2>&1; then
  fail_amp "amplify SQL failed (see $BF_LOG_FILE)"
fi
amplify_ms=$(( $(bf_now_ms) - amplify_start_ms ))
bf_log INFO "amplify SQL applied in ${amplify_ms}ms"

# 放大归档文件 + manifest（真实 SHA-256）
ym="$(date +%Y/%m)"
amp_archive_dir="$archive_work/amplify/$ym"
mkdir -p "$amp_archive_dir"
manifest_sql="$tmp_dir/manifests.sql"
: >"$manifest_sql"
flush_manifest_batch() {
  if (( ${#manifest_values[@]} > 0 )); then
    printf 'INSERT INTO common_archive_manifests (archive_type, file_path, row_count, sha256, size_bytes, created_at) VALUES %s;\n' \
      "$(IFS=,; echo "${manifest_values[*]}")" >>"$manifest_sql"
    manifest_values=()
  fi
}
declare -a manifest_values=()
if (( archive_files > 0 )); then
  for ((i = 1; i <= archive_files; i++)); do
    rel="amplify/$ym/amp-$(printf '%04d' "$i").jsonl.gz"
    abs="$archive_work/$rel"
    printf '{"amplify":%d,"kind":"archive","n":%d}\n' "$i" "$i" | gzip -c >"$abs"
    sha="$(bf_sha256_file "$abs")"
    size="$(wc -c <"$abs" | tr -d ' ')"
    manifest_values+=("('amplify_drill','$rel',1,'$sha',$size,NOW(3))")
    if (( ${#manifest_values[@]} >= 100 )); then
      flush_manifest_batch
    fi
  done
  flush_manifest_batch
  if ! docker exec -i "$mysql_c" sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" foundation' <"$manifest_sql" >>"$BF_LOG_FILE" 2>&1; then
    fail_amp "amplified archive manifest insert failed"
  fi
fi
bf_log INFO "generated amplified archive files: $archive_files manifest rows"

# 放大上传文件
if (( upload_files > 0 )); then
  for ((i = 1; i <= upload_files; i++)); do
    f="$uploads_work/amp-upload-$(printf '%05d' "$i").txt"
    {
      printf 'amplified upload %06d\n' "$i"
      head -c 2048 /dev/zero | tr '\0' 'x'
      printf '\n'
    } >"$f"
  done
fi
bf_log INFO "generated amplified upload files: $upload_files"

# 放大数据校验：核心对账 SQL + 归档 manifest
if ! bash scripts/recon-sql-check.sh --container "$mysql_c" >>"$BF_LOG_FILE" 2>&1; then
  fail_amp "amplified data failed core recon SQL checks (see $BF_LOG_FILE)"
fi
if ! bash scripts/verify-archive-manifests.sh --archive-dir "$archive_work" --mysql-container "$mysql_c" >>"$BF_LOG_FILE" 2>&1; then
  fail_amp "amplified archive manifest verification failed (see $BF_LOG_FILE)"
fi
bf_log INFO "amplified data verified: recon SQL 23 checks + archive manifests"

# 构造备份格式（离线、无写入；不含 quiesce）
mkdir -p "$out_dir"
chmod 700 "$out_dir"
bf_log INFO "dumping amplified database"
dump_start_ms="$(bf_now_ms)"
if ! docker exec "$mysql_c" sh -c '
  umask 077
  printf "[client]\nuser=root\npassword=%s\n" "$MYSQL_ROOT_PASSWORD" > /tmp/.bookfriend-amplify.cnf
  trap "rm -f /tmp/.bookfriend-amplify.cnf" EXIT
  exec mysqldump --defaults-extra-file=/tmp/.bookfriend-amplify.cnf --single-transaction --routines --triggers foundation
' | gzip >"$out_dir/foundation.sql.gz"; then
  fail_amp "amplified mysqldump failed"
fi
gzip -t "$out_dir/foundation.sql.gz" || fail_amp "amplified dump corrupt"
dump_end_ms="$(bf_now_ms)"
dump_ms=$(( dump_end_ms - dump_start_ms ))
tar_start_ms="$(bf_now_ms)"
tar czf "$out_dir/archive.tar.gz" -C "$archive_work" .
tar czf "$out_dir/uploads.tar.gz" -C "$uploads_work" .
tar_end_ms="$(bf_now_ms)"
tar_ms=$(( tar_end_ms - tar_start_ms ))
backup_duration_ms=$(( tar_end_ms - dump_start_ms ))
data_done_epoch=$(( $(date +%s) ))
cat >"$out_dir/metadata.txt" <<EOF
backup_stamp=$stamp
dataset=$dataset_label
source_backup=$(basename "$source_backup")
amplified_orders=$orders
amplified_audit_rows=$audit_rows
amplified_archive_files=$archive_files
amplified_upload_files=$upload_files
amplify_prefix=$prefix
amplify_insert_ms=$amplify_ms
started_at=$(date -Iseconds)
created_at=$(date -Iseconds)
created_at_epoch=$data_done_epoch
data_snapshot_started_epoch=$(( data_done_epoch - (backup_duration_ms / 1000) ))
data_snapshot_completed_epoch=$data_done_epoch
backup_duration_seconds=$(( backup_duration_ms / 1000 ))
git_revision=$(git rev-parse --short HEAD 2>/dev/null || echo unknown)
compose_project=$project
files=foundation.sql.gz archive.tar.gz uploads.tar.gz
consistency=offline-isolated
quiesce_requested=0
quiesce_services_stopped=-
quiesce_services_skipped=-
quiesce_started=-
quiesce_completed=-
quiesce_duration_seconds=0
quiesce_restore_status=not-needed
snapshot_hook=not-configured
snapshot_started=-
snapshot_completed=-
snapshot_duration_seconds=0
remote_configured=0
remote_mode=none
remote_target=-
remote_retention_keep=0
hostname=$(hostname 2>/dev/null || echo unknown)
EOF
(
  cd "$out_dir"
  sha256sum foundation.sql.gz archive.tar.gz uploads.tar.gz metadata.txt >SHA256SUMS
)
chmod 600 "$out_dir"/* 2>/dev/null || true
bf_log INFO "amplified backup built: $out_dir dump_ms=$dump_ms tar_ms=$tar_ms size=$(du -sh "$out_dir" | cut -f1)"

# 恢复演练（含应用级验证；RPO marker 不适用）
drill_args=("$out_dir" --report "$report_file")
if [[ "$keep" == "1" ]]; then
  drill_args+=(--keep)
fi
if [[ "$skip_app" == "1" ]]; then
  drill_args+=(--skip-app)
fi
if [[ "$no_mockpay_recon" == "1" ]]; then
  drill_args+=(--no-mockpay-recon)
fi
bf_log INFO "running restore-drill.sh for amplified backup"
set +e
bash scripts/restore-drill.sh "${drill_args[@]}" 2>&1 | tee -a "$BF_LOG_FILE"
drill_rc=${PIPESTATUS[0]}
set -e
if (( drill_rc != 0 )); then
  fail_amp "restore-drill.sh failed for amplified backup (exit=$drill_rc; report: $report_file)"
fi

declare -A rd=()
while IFS='=' read -r k v; do
  if [[ -n "${k:-}" ]]; then
    rd["$k"]="$v"
  fi
done <"$report_file"
rd_get() {
  printf '%s' "${rd[$1]:-unknown}"
}
backup_size="$(du -sh "$out_dir" | cut -f1)"
backup_size_bytes="$(du -sb "$out_dir" | cut -f1)"
end_epoch="$(date +%s)"
total_seconds=$((end_epoch - started_epoch))
rto="${rd[restore_rto_seconds]:-unknown}"
db_restore_ms="${rd[db_restore_ms]:-unknown}"
app_start="${rd[app_start_seconds]:-0}"

{
  echo "# 放大数据 RPO/RTO 实测报告"
  echo
  echo "- 生成时间：$(date -Iseconds)"
  echo "- 数据集标签：$dataset_label"
  echo "- 结果：PASS"
  echo "- 种子备份：$source_backup"
  echo "- 放大备份：$out_dir（$(du -sh "$out_dir" | cut -f1)，${backup_size_bytes} bytes）"
  echo "- 放大规模：orders=+$orders（items/payments/pay txns 各 +$orders，pay entries +$((orders * 2))）、common_audit=+$audit_rows、archive files=+$archive_files（含 manifest）、upload files=+$upload_files"
  echo "- 放大 SQL 注入耗时：${amplify_ms}ms；备份耗时（dump ${dump_ms}ms + tar ${tar_ms}ms）：${backup_duration_ms}ms"
  echo "- 一致性：offline-isolated（隔离库无写入，无 quiesce 窗口）；RPO：NA（未测；RPO 上界由 backup-dr-drill.sh 的 marker 演练测量）"
  echo "- RTO：$rto 秒（DB 恢复 ${db_restore_ms}ms；应用启动 ${app_start}s）；演练总耗时 ${total_seconds}s"
  echo "- 校验：核心对账 SQL 23 项通过；归档 manifest 全量通过；恢复库表行数（users/books/orders/payments/refunds/manifests）=${rd[db_users]:-?}/${rd[db_books]:-?}/${rd[db_orders]:-?}/${rd[db_payments]:-?}/${rd[db_refunds]:-?}/${rd[db_manifests]:-?}"
  echo "- 归档 manifest 校验：total=$(rd_get archive_manifest_total) ok=$(rd_get archive_manifest_ok) missing=$(rd_get archive_manifest_missing) mismatch=$(rd_get archive_manifest_mismatch) orphans=$(rd_get archive_orphan_files) verification=$(rd_get archive_manifest_verification)"
  echo "- 应用冒烟：app_level=$(if [[ "$skip_app" == "1" ]]; then echo skipped; else echo "$(rd_get smoke_ok) (smoke_ok)"; fi)；mockpay recon=$(rd_get smoke_mockpay_recon_run)"
  echo "- 报告：restore-drill：$report_file；本报告：$markdown_report"
  echo "- 日志：$BF_LOG_FILE"
  echo
  echo "## RPO/RTO 实测表（放大数据）"
  echo
  echo "| 时间 | 数据集 | 备份大小 | 数据量（users/books/orders/payments/refunds/manifests） | 备份耗时(s) | 停写窗口(s) | RPO 上界(s) | DB 恢复(ms) | 应用启动(s) | RTO(s) | 结果 |"
  echo "|---|---|---|---|---|---|---|---|---|---|---|"
  echo "| $(date -Iseconds) | $dataset_label | $backup_size | ${rd[db_users]:-?}/${rd[db_books]:-?}/${rd[db_orders]:-?}/${rd[db_payments]:-?}/${rd[db_refunds]:-?}/${rd[db_manifests]:-?} | $(awk -v ms="$backup_duration_ms" 'BEGIN { printf "%.3f", ms/1000 }') | 0（offline，无 quiesce） | NA | $db_restore_ms | $app_start | $rto | PASS |"
  echo
  echo "> 说明：放大数据为隔离库离线构造（180 天前的合成订单/支付），不代表生产在线写入负载；生产小库实测见 backup-dr-drill 报告。"
  echo
  echo "## 边界"
  echo
  echo "- 合成支付无 channel 关联且早于 V27：mockpay 通道对账会将其计入 legacyPaymentsIgnored（informational）；其余对账检查仍真实执行。"
  echo "- 放大演练不测在线 quiesce 停写窗口与真实 RPO；RPO 由 backup-dr-drill.sh 的 pre/post marker 测量。"
  echo "- recon SQL 的 orderPaymentLedgerConsistency 已改写为集合查询以适配 10 万订单；Java ReconService 原相关子查询在放大数据上会变慢（生产小库无影响），如未来数据量增长建议为该查询补索引/改集合查询。"
} >"$markdown_report"

bf_append_measurement "$measurements_file" "$(date -Iseconds)	$dataset_label	$stamp	offline-isolated	$backup_size	${rd[db_users]:-?}	${rd[db_books]:-?}	${rd[db_orders]:-?}	${rd[db_payments]:-?}	${rd[db_refunds]:-?}	${rd[db_manifests]:-?}	$(awk -v ms="$backup_duration_ms" 'BEGIN { printf "%.3f", ms/1000 }')	0	0	NA	$db_restore_ms	${rd[volumes_restore_ms]:-unknown}	$app_start	$rto	PASS	$report_file"

bf_log INFO "amplify drill OK out=$out_dir report=$markdown_report rto=$rto orders=+$orders audit=+$audit_rows archive=+$archive_files"
echo "amplify drill OK: out=$out_dir"
echo "report=$markdown_report"
echo "restore_drill_report=$report_file"
echo "measurements=$measurements_file"
