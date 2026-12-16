#!/usr/bin/env bash
# 端到端备份+恢复演练编排：
#   写 pre RPO marker -> backup.sh（可 quiesce）-> 写 post RPO marker -> verify 源库 marker ->
#   restore-drill.sh（隔离恢复+RPO marker 校验+应用级冒烟+RTO）-> 清理源库 marker -> 生成 RPO/RTO 报告。
# 默认全程不触碰生产数据面（仅备份读取生产、写/删 common_audit 中的演练 marker 行）。
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage: backup-dr-drill.sh [options]

options:
  --dataset-label <label>   RPO/RTO 表中的数据集标签（默认 production-small）
  --quiesce                 本次备份强制 BOOKFRIEND_BACKUP_QUIESCE=1
  --no-quiesce              本次备份强制 BOOKFRIEND_BACKUP_QUIESCE=0（online-best-effort）
  --keep                    传给 restore-drill.sh：保留隔离资源用于排查
  --skip-app                传给 restore-drill.sh：仅数据层校验
  --no-mockpay-recon        传给 restore-drill.sh：不触发 mockpay recon run
  --keep-markers            演练后保留源库 RPO marker（默认清理）
  --report-dir <dir>        报告目录（默认 <backup-root>/drill-reports）
  -h, --help

env:
  BOOKFRIEND_BACKUP_DIR             备份根目录（默认 /var/backups/bookfriend）
  BOOKFRIEND_COMPOSE_PROJECT        compose 项目名（默认 bookfriend-platform）
  BOOKFRIEND_COMPOSE_FILES / COMPOSE_FILE  生产 overlay（冒号分隔）
  BOOKFRIEND_BACKUP_QUIESCE         1=停写窗口（生产演练/定时备份建议 1），0=online-best-effort
  BOOKFRIEND_BACKUP_REMOTE          异地目标（rclone:... 或已挂载本地目录）；未配置时仅本机
  BOOKFRIEND_BACKUP_KEEP / REMOTE_KEEP
  BOOKFRIEND_DRILL_*                见 restore-drill.sh --help
  BOOKFRIEND_BACKUP_REPORT_DIR      报告目录（默认 <backup-root>/drill-reports）
EOF
}

project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
report_dir="${BOOKFRIEND_BACKUP_REPORT_DIR:-$backup_root/drill-reports}"
dataset_label="production-small"
keep="0"
skip_app="0"
no_mockpay_recon="0"
keep_markers="0"
quiesce_override=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dataset-label) dataset_label="${2:-}"; shift 2 ;;
    --quiesce) quiesce_override="1"; shift ;;
    --no-quiesce) quiesce_override="0"; shift ;;
    --keep) keep="1"; shift ;;
    --skip-app) skip_app="1"; shift ;;
    --no-mockpay-recon) no_mockpay_recon="1"; shift ;;
    --keep-markers) keep_markers="1"; shift ;;
    --report-dir) report_dir="${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done
if [[ ! "$dataset_label" =~ ^[A-Za-z0-9_.-]{1,48}$ ]]; then
  echo "--dataset-label allows [A-Za-z0-9_.-]{1,48}" >&2
  exit 2
fi
if [[ -n "$quiesce_override" ]]; then
  export BOOKFRIEND_BACKUP_QUIESCE="$quiesce_override"
fi
measurements_file="${BOOKFRIEND_RPO_RTO_FILE:-$report_dir/rpo-rto-measurements.tsv}"

stamp="$(date +%Y%m%d-%H%M%S)"
mkdir -p "$backup_root"
mkdir -p "$backup_root/logs"
chmod 700 "$backup_root/logs" 2>/dev/null || true
mkdir -p "$report_dir"
chmod 700 "$report_dir" 2>/dev/null || true
tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/bf-backup-dr.XXXXXX")"
BF_LOG_FILE="$backup_root/logs/backup-dr-drill.log"
touch "$tmp_dir/start-marker"

lock_dir="$backup_root/.drill.lockdir"
if ! mkdir "$lock_dir" 2>/dev/null; then
  bf_log ERROR "another backup-dr drill is already running (lock dir: $lock_dir; remove only if no drill is alive)"
  rmdir "$tmp_dir" 2>/dev/null || true
  exit 1
fi

drill_start_epoch="$(date +%s)"
pre_token=""
post_token=""
markers_cleaned=0
failed_stage="init"
backup_dir=""
drill_report="$report_dir/restore-drill-$stamp.report"
markdown_report="$report_dir/backup-dr-drill-$stamp.md"

cleanup_markers() {
  local -a args=()
  if [[ -n "$pre_token" ]]; then
    args+=(--token "$pre_token")
  fi
  if [[ -n "$post_token" ]]; then
    args+=(--token "$post_token")
  fi
  if (( ${#args[@]} == 0 )); then
    return 0
  fi
  if bash scripts/rpo-marker.sh cleanup "${args[@]}" --compose-project "$project" >>"$BF_LOG_FILE" 2>&1; then
    markers_cleaned=1
    bf_log INFO "source RPO markers cleaned"
    return 0
  fi
  bf_log WARN "failed to clean source RPO markers (pre=$pre_token post=$post_token); they are harmless audit rows"
  return 1
}

finish() {
  local rc=$?
  trap - EXIT INT TERM
  set +e
  if [[ "$keep_markers" != "1" && "$markers_cleaned" != "1" ]]; then
    cleanup_markers
  fi
  rm -rf "$tmp_dir" 2>/dev/null
  rmdir "$lock_dir" 2>/dev/null
  exit "$rc"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

fail_stage() {
  failed_stage="$1"
  shift
  bf_log ERROR "$*"
  exit 1
}

write_failure_markdown() {
  local reason="$1"
  {
    echo "# 备份+恢复演练报告（FAILED）"
    echo
    echo "- 时间：$(date -Iseconds)"
    echo "- 数据集标签：$dataset_label"
    echo "- 备份目录：${backup_dir:-未生成}"
    echo "- 失败阶段：$failed_stage"
    echo "- 失败原因：$reason"
    echo "- 日志：$BF_LOG_FILE"
    echo "- 演练报告：${drill_report}"
    if [[ -n "$pre_token" || -n "$post_token" ]]; then
      echo "- RPO marker：pre=${pre_token:-none} post=${post_token:-none}（源库 marker 默认已清理，除非 --keep-markers）"
    fi
    echo
    echo "> 失败时不要直接重试覆盖现场；先查看日志与隔离资源（如使用 --keep），修复后再重跑。"
  } >"$markdown_report"
}

# 1. pre RPO marker
failed_stage="rpo-pre-marker"
bf_log INFO "backup-dr drill start stamp=$stamp dataset=$dataset_label quiesce=${BOOKFRIEND_BACKUP_QUIESCE:-unset}"
if ! pre_token="$(bash scripts/rpo-marker.sh write --phase pre --label "$dataset_label" --compose-project "$project" 2>>"$BF_LOG_FILE")"; then
  write_failure_markdown "写入 pre RPO marker 失败"
  fail_stage rpo-pre-marker "failed to write pre RPO marker"
fi
pre_token="$(printf '%s' "$pre_token" | tr -d '\r\n')"
if [[ ! "$pre_token" =~ ^[A-Za-z0-9_-]{8,64}$ ]]; then
  write_failure_markdown "pre RPO marker token 异常"
  fail_stage rpo-pre-marker "unexpected pre RPO marker token"
fi
pre_written_epoch="$(date +%s)"
pre_written_at="$(date -Iseconds)"
bf_log INFO "pre RPO marker written at $pre_written_at"

# 2. backup
failed_stage="backup"
bf_log INFO "running backup.sh"
set +e
bash scripts/backup.sh 2>&1 | tee -a "$BF_LOG_FILE"
backup_rc=${PIPESTATUS[0]}
set -e
if (( backup_rc != 0 )); then
  write_failure_markdown "backup.sh 失败（exit=$backup_rc）"
  fail_stage backup "backup.sh failed (exit=$backup_rc)"
fi

# 3. post RPO marker + verify source markers
failed_stage="rpo-post-marker"
post_token="$(bash scripts/rpo-marker.sh write --phase post --label "$dataset_label" --compose-project "$project" 2>>"$BF_LOG_FILE")"
post_token="$(printf '%s' "$post_token" | tr -d '\r\n')"
if [[ ! "$post_token" =~ ^[A-Za-z0-9_-]{8,64}$ ]]; then
  write_failure_markdown "post RPO marker token 异常"
  fail_stage rpo-post-marker "unexpected post RPO marker token"
fi
post_written_epoch="$(date +%s)"
post_written_at="$(date -Iseconds)"
bf_log INFO "post RPO marker written at $post_written_at"
if ! bash scripts/rpo-marker.sh verify --pre "$pre_token" --post "$post_token" --compose-project "$project" >>"$BF_LOG_FILE" 2>&1; then
  write_failure_markdown "source RPO marker 校验失败"
  fail_stage rpo-post-marker "source RPO markers not found after backup"
fi

# 4. locate the backup created by this run
failed_stage="locate-backup"
mapfile -t new_backups < <(find "$backup_root" -mindepth 1 -maxdepth 1 -type d \
  -regextype posix-extended -regex '.*/[0-9]{8}-[0-9]{6}' -newer "$tmp_dir/start-marker" | sort -r)
backup_dir="${new_backups[0]:-}"
if [[ -z "$backup_dir" || ! -f "$backup_dir/metadata.txt" ]]; then
  write_failure_markdown "无法定位本次生成的备份目录"
  fail_stage locate-backup "unable to locate newly created backup under $backup_root"
fi
bf_log INFO "backup dir: $backup_dir"

# 5. restore drill
failed_stage="restore-drill"
drill_args=("$backup_dir" --rpo-pre "$pre_token" --rpo-post "$post_token" --report "$drill_report")
if [[ "$keep" == "1" ]]; then
  drill_args+=(--keep)
fi
if [[ "$skip_app" == "1" ]]; then
  drill_args+=(--skip-app)
fi
if [[ "$no_mockpay_recon" == "1" ]]; then
  drill_args+=(--no-mockpay-recon)
fi
bf_log INFO "running restore-drill.sh"
set +e
bash scripts/restore-drill.sh "${drill_args[@]}" 2>&1 | tee -a "$BF_LOG_FILE"
drill_rc=${PIPESTATUS[0]}
set -e
if (( drill_rc != 0 )); then
  write_failure_markdown "restore-drill.sh 失败（exit=$drill_rc）"
  fail_stage restore-drill "restore-drill.sh failed (exit=$drill_rc)"
fi

# 6. verify markers in restored DB were already done by restore-drill; clean source markers
failed_stage="marker-cleanup"
if [[ "$keep_markers" == "1" ]]; then
  bf_log INFO "--keep-markers set; source RPO markers kept (pre=$pre_token post=$post_token)"
else
  if cleanup_markers; then
    if ! bash scripts/rpo-marker.sh verify --pre "$pre_token" --post "$post_token" --expect-pre absent --expect-post absent --compose-project "$project" >>"$BF_LOG_FILE" 2>&1; then
      bf_log WARN "source RPO marker cleanup verification failed; please inspect common_audit action=RPO_MARKER"
    fi
  fi
fi

# 7. build report
failed_stage="report"
declare -A md=()
while IFS='=' read -r k v; do
  if [[ -n "${k:-}" ]]; then
    md["$k"]="$v"
  fi
done <"$backup_dir/metadata.txt"
declare -A rd=()
while IFS='=' read -r k v; do
  if [[ -n "${k:-}" ]]; then
    rd["$k"]="$v"
  fi
done <"$drill_report"
rd_get() {
  printf '%s' "${rd[$1]:-unknown}"
}
md_get() {
  printf '%s' "${md[$1]:-unknown}"
}
backup_size="$(du -sh "$backup_dir" | cut -f1)"
backup_size_bytes="$(du -sb "$backup_dir" | cut -f1)"
drill_end_epoch="$(date +%s)"
drill_total_seconds=$((drill_end_epoch - drill_start_epoch))
rpo_upper="${rd[rpo_upper_bound_seconds]:-not-measured}"
rto_seconds="${rd[restore_rto_seconds]:-unknown}"
db_restore_ms="${rd[db_restore_ms]:-unknown}"
volumes_restore_ms="${rd[volumes_restore_ms]:-unknown}"
app_start_seconds="${rd[app_start_seconds]:-0}"
smoke_duration_ms="${rd[smoke_duration_ms]:-0}"
backup_duration_seconds="${md[backup_duration_seconds]:-unknown}"
quiesce_duration_seconds="${md[quiesce_duration_seconds]:-0}"
snapshot_duration_seconds="${md[snapshot_duration_seconds]:-0}"
consistency="${md[consistency]:-unknown}"

{
  echo "# 备份+恢复演练 RPO/RTO 实测报告"
  echo
  echo "- 生成时间：$(date -Iseconds)"
  echo "- 数据集标签：$dataset_label"
  echo "- 结果：PASS"
  echo "- 备份目录：$backup_dir（$(du -sh "$backup_dir" | cut -f1)，${backup_size_bytes} bytes）"
  echo "- 备份 stamp：${md[backup_stamp]:-unknown}；一致性模式：$consistency；git：${md[git_revision]:-unknown}"
  echo "- quiesce 停写窗口：${quiesce_duration_seconds}s（requested=${md[quiesce_requested]:-unknown}，stopped=${md[quiesce_services_stopped]:-none}）"
  echo "- snapshot hook：${md[snapshot_hook]:-not-configured}（${snapshot_duration_seconds}s）"
  echo "- 异地复制：remote_mode=${md[remote_mode]:-none}；remote_configured=${md[remote_configured]:-0}；target=${md[remote_target]:-none}"
  echo "- RPO marker：pre=$pre_token（写于 $pre_written_at）；post=$post_token（写于 $post_written_at）"
  echo "- RPO 上界：$rpo_upper 秒（= 数据快照完成时刻 − pre marker 写入时刻；quiesce 且无写入时实际丢失为 0，此值为保守上界）"
  echo "- RTO：$rto_seconds 秒（定义：开始恢复 DB → 应用冒烟+对账完成；不含故障发现/决策时间）"
  echo "- 明细：DB 恢复 ${db_restore_ms}ms；卷恢复 ${volumes_restore_ms}ms；应用启动 ${app_start_seconds}s；冒烟 ${smoke_duration_ms}ms；RPO marker 恢复验证：pre=$(rd_get rpo_marker_pre) / post_in_restore=$(rd_get rpo_marker_post_in_restore)"
  echo "- 对账：recon_sql=$(rd_get recon_sql_ok)；recon_latest=$(rd_get recon_latest_final)；mockpay_recon_latest=$(rd_get mockpay_recon_latest_final)"
  echo "- 归档 manifest：total=$(rd_get archive_manifest_total) ok=$(rd_get archive_manifest_ok) missing=$(rd_get archive_manifest_missing) mismatch=$(rd_get archive_manifest_mismatch) orphans=$(rd_get archive_orphan_files) verification=$(rd_get archive_manifest_verification)"
  echo "- 隔离资源：$(if [[ "$keep" == "1" ]]; then echo "已保留（--keep）"; else echo "已清理"; fi)"
  echo "- 报告：restore-drill：$drill_report；本报告：$markdown_report"
  echo "- 日志：$BF_LOG_FILE"
  echo
  echo "## RPO/RTO 实测表"
  echo
  echo "| 时间 | 数据集 | 备份大小 | 数据量（users/books/orders/payments/refunds/manifests） | 备份耗时(s) | 停写窗口(s) | RPO 上界(s) | DB 恢复(ms) | 应用启动(s) | RTO(s) | 结果 |"
  echo "|---|---|---|---|---|---|---|---|---|---|---|"
  echo "| $(date -Iseconds) | $dataset_label | $backup_size | ${rd[db_users]:-?}/${rd[db_books]:-?}/${rd[db_orders]:-?}/${rd[db_payments]:-?}/${rd[db_refunds]:-?}/${rd[db_manifests]:-?} | $backup_duration_seconds | $quiesce_duration_seconds | $rpo_upper | $db_restore_ms | $app_start_seconds | $rto_seconds | PASS |"
  echo
  echo "> 说明：本表为单次隔离演练实测；小库（当前生产数据量）不能代表放大数据集，放大实测见 amplify-drill 报告。RPO 为 marker 边界上界，不含业务对账/人工确认时间。"
  echo
  echo "## 关键验证项"
  echo
  echo "- 备份：SHA256SUMS 校验通过；quiesce 停写窗口内完成 mysqldump + 卷打包；写入服务已恢复（metadata quiesce_restore_status=$(md_get quiesce_restore_status)）"
  echo "- 恢复：SHA256SUMS → 隔离 MySQL 恢复 → 卷解包 → 应用 readiness → 用户/目录/上传/订单/支付/退款/额度/钱包接口 → 既有数据 token 读取 → 管理端只读/归档 manifest/对账 → 核心对账 SQL → 清理"
  echo "- RPO marker：pre 在恢复库存在，post 在恢复库不存在（见上）"
  echo "- 清理：容器/卷/临时网络/解包目录（如未 --keep）"
} >"$markdown_report"

bf_append_measurement "$measurements_file" "$(date -Iseconds)	$dataset_label	${md[backup_stamp]:-unknown}	$consistency	$backup_size	${rd[db_users]:-?}	${rd[db_books]:-?}	${rd[db_orders]:-?}	${rd[db_payments]:-?}	${rd[db_refunds]:-?}	${rd[db_manifests]:-?}	$backup_duration_seconds	$quiesce_duration_seconds	$snapshot_duration_seconds	$rpo_upper	$db_restore_ms	$volumes_restore_ms	$app_start_seconds	$rto_seconds	PASS	$drill_report"

bf_log INFO "backup-dr drill OK backup=$backup_dir report=$markdown_report rto_seconds=$rto_seconds rpo_upper_bound_seconds=$rpo_upper duration_seconds=$drill_total_seconds"
echo "backup+restore drill OK: backup=$backup_dir"
echo "report=$markdown_report"
echo "restore_drill_report=$drill_report"
echo "measurements=$measurements_file"
