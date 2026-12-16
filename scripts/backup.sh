#!/usr/bin/env bash
# 生产备份：互斥锁 -> 可选停写窗口/快照 hook -> mysqldump + 卷 tar -> 恢复写入服务
# -> 元数据/SHA256SUMS -> 保留策略 -> 可选异地复制（校验和 + 远端保留）-> 指标/日志/失败通知。
# 一致性模式：BOOKFRIEND_BACKUP_QUIESCE=1（停写窗口）> BOOKFRIEND_BACKUP_SNAPSHOT_CMD > online-best-effort。
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
keep="${BOOKFRIEND_BACKUP_KEEP:-7}"
quiesce_requested="${BOOKFRIEND_BACKUP_QUIESCE:-0}"
quiesce_services_text="${BOOKFRIEND_BACKUP_QUIESCE_SERVICES:-quota-gateway mock-payment commerce-core}"
snapshot_cmd="${BOOKFRIEND_BACKUP_SNAPSHOT_CMD:-}"
remote_target="${BOOKFRIEND_BACKUP_REMOTE:-}"
remote_keep="${BOOKFRIEND_BACKUP_REMOTE_KEEP:-$keep}"
notify_cmd="${BOOKFRIEND_BACKUP_NOTIFY_CMD:-}"
tar_image="${BOOKFRIEND_BACKUP_TAR_IMAGE:-alpine:3.20}"
metrics_dir="${BOOKFRIEND_BACKUP_METRICS_DIR:-$backup_root/metrics}"
restart_sleep="${BOOKFRIEND_BACKUP_RESTART_SLEEP:-2}"
# 生产 overlay：原生 COMPOSE_FILE 或 BOOKFRIEND_COMPOSE_FILES（冒号分隔）均可；默认仅 base compose。
compose_files_text="${BOOKFRIEND_COMPOSE_FILES:-${COMPOSE_FILE:-}}"
declare -a compose_files=()
if [[ -n "$compose_files_text" ]]; then
  IFS=':' read -r -a compose_files <<<"$compose_files_text"
fi
declare -a compose=(docker compose -p "$project")
for _compose_file in "${compose_files[@]}"; do
  compose+=(-f "$_compose_file")
done
compose_apps=("${compose[@]}" --profile apps)
recovery_cmd="docker compose -p $project"
for _compose_file in "${compose_files[@]}"; do
  recovery_cmd+=" -f $_compose_file"
done
recovery_cmd+=" --profile apps start"

if ! bf_is_uint "$keep" || (( keep < 1 )); then
  keep=7
fi
if ! bf_is_uint "$remote_keep" || (( remote_keep < 1 )); then
  remote_keep="$keep"
fi
case "$quiesce_requested" in
  0|1) ;;
  *) echo "BOOKFRIEND_BACKUP_QUIESCE must be 0 or 1 (got: $quiesce_requested)" >&2; exit 2 ;;
esac

stamp="$(date +%Y%m%d-%H%M%S)"
mkdir -p "$backup_root"
log_dir="$backup_root/logs"
mkdir -p "$log_dir"
chmod 700 "$log_dir" 2>/dev/null || true
BF_LOG_FILE="${BOOKFRIEND_BACKUP_LOG:-$log_dir/backup.log}"

# 互斥：Linux 用 flock；无 flock 时退回原子 mkdir 锁（含陈旧锁风险，见 runbook）。
lock_dir=""
if command -v flock >/dev/null 2>&1; then
  exec 9>"$backup_root/.backup.lock"
  if ! flock -n 9; then
    bf_log ERROR "another backup is already running (lock: $backup_root/.backup.lock)"
    exit 1
  fi
else
  lock_dir="$backup_root/.backup.lockdir"
  if ! mkdir "$lock_dir" 2>/dev/null; then
    bf_log ERROR "another backup is already running (lock dir: $lock_dir; remove it only if no backup process is alive)"
    exit 1
  fi
fi

out="$backup_root/$stamp"
staging="$backup_root/.staging-$stamp-$$"
attempt_epoch="$(date +%s)"
started_at="$(bf_now_iso)"
started_ms="$(bf_now_ms)"
failed_stage="precheck"
consistency="online-best-effort"
quiesce_active=0
quiesce_started_at="-"
quiesce_completed_at="-"
quiesce_started_epoch=0
quiesce_duration_seconds=0
quiesce_services_stopped=""
quiesce_services_skipped=""
quiesce_restore_status="not-needed"
snapshot_status="not-configured"
snapshot_started_at="-"
snapshot_completed_at="-"
snapshot_duration_seconds=0
data_snapshot_started_at="-"
data_snapshot_completed_at="-"
data_snapshot_started_epoch=0
data_snapshot_completed_epoch=0
remote_mode="none"
remote_spec=""
remote_local_abs=""
remote_masked=""
remote_dir=""
backup_files=()
running_writers=()
restart_services=()
declare -a quiesce_services=()
read -r -a quiesce_services <<<"$quiesce_services_text"

write_metrics() {
  local status="$1"
  local prom_file="$metrics_dir/bookfriend_backup.prom"
  local now prev_success prev_failure last_success last_failure duration rpo consistency_flag
  local content
  now="$(date +%s)"
  prev_success="$(bf_read_prom_value "$prom_file" bookfriend_backup_last_success_timestamp_seconds)"
  prev_failure="$(bf_read_prom_value "$prom_file" bookfriend_backup_last_failure_timestamp_seconds)"
  bf_is_uint "$prev_success" || prev_success=0
  bf_is_uint "$prev_failure" || prev_failure=0
  if [[ "$consistency" == "online-best-effort" ]]; then
    consistency_flag=0
  else
    consistency_flag=1
  fi
  if [[ "$status" == "1" ]]; then
    last_success="$now"
    last_failure="$prev_failure"
    duration=$((now - attempt_epoch))
    if (( prev_success > 0 && data_snapshot_completed_epoch >= prev_success )); then
      rpo=$((data_snapshot_completed_epoch - prev_success))
    else
      rpo=0
    fi
  else
    last_success="$prev_success"
    last_failure="$now"
    duration=$((now - attempt_epoch))
    if (( prev_success > 0 && now >= prev_success )); then
      rpo=$((now - prev_success))
    else
      rpo=0
    fi
  fi
  if (( duration < 0 )); then
    duration=0
  fi
  content="# HELP bookfriend_backup_last_status Last backup run status: 1=success, 0=failure.
# TYPE bookfriend_backup_last_status gauge
bookfriend_backup_last_status $status
# HELP bookfriend_backup_last_success_timestamp_seconds Unix seconds of the last successful backup completion.
# TYPE bookfriend_backup_last_success_timestamp_seconds gauge
bookfriend_backup_last_success_timestamp_seconds $last_success
# HELP bookfriend_backup_last_attempt_timestamp_seconds Unix seconds when the last backup attempt started.
# TYPE bookfriend_backup_last_attempt_timestamp_seconds gauge
bookfriend_backup_last_attempt_timestamp_seconds $attempt_epoch
# HELP bookfriend_backup_last_duration_seconds Duration of the last backup attempt in seconds.
# TYPE bookfriend_backup_last_duration_seconds gauge
bookfriend_backup_last_duration_seconds $duration
# HELP bookfriend_backup_last_failure_timestamp_seconds Unix seconds of the last failed backup attempt (0 if none).
# TYPE bookfriend_backup_last_failure_timestamp_seconds gauge
bookfriend_backup_last_failure_timestamp_seconds $last_failure
# HELP bookfriend_backup_last_consistency_quiesced 1 when the last attempt used quiesce/snapshot window, 0 for online-best-effort.
# TYPE bookfriend_backup_last_consistency_quiesced gauge
bookfriend_backup_last_consistency_quiesced $consistency_flag
# HELP bookfriend_backup_last_rpo_seconds Seconds between the previous successful backup and this backup data snapshot (0 if first).
# TYPE bookfriend_backup_last_rpo_seconds gauge
bookfriend_backup_last_rpo_seconds $rpo"
  if ! bf_write_prom "$metrics_dir" "bookfriend_backup.prom" "$content"; then
    bf_log WARN "failed to write backup metrics to $metrics_dir/bookfriend_backup.prom"
  else
    bf_log INFO "metrics written: $metrics_dir/bookfriend_backup.prom status=$status"
  fi
}

run_notify() {
  local rc="$1"
  [[ -n "$notify_cmd" ]] || return 0
  bf_log INFO "running failure notify hook"
  if BOOKFRIEND_BACKUP_FAILURE_STAGE="$failed_stage" \
     BOOKFRIEND_BACKUP_EXIT_CODE="$rc" \
     BOOKFRIEND_BACKUP_LOG_FILE="$BF_LOG_FILE" \
     BOOKFRIEND_BACKUP_STAMP="$stamp" \
     bash -c "$notify_cmd" >>"$BF_LOG_FILE" 2>&1; then
    bf_log INFO "failure notify hook completed"
  else
    bf_log WARN "failure notify hook failed (ignored)"
  fi
}

restore_writers() {
  local svc attempt restart_ok=0 running
  if (( ${#restart_services[@]} == 0 )); then
    quiesce_completed_at="$(bf_now_iso)"
    quiesce_restore_status="not-needed"
    quiesce_active=0
    return 0
  fi
  for attempt in 1 2 3; do
    if "${compose_apps[@]}" start "${restart_services[@]}" >>"$BF_LOG_FILE" 2>&1; then
      restart_ok=1
      break
    fi
    bf_log WARN "writer restart attempt $attempt failed"
    sleep "$restart_sleep"
  done
  for svc in "${restart_services[@]}"; do
    running="$("${compose_apps[@]}" ps -q --status running "$svc" 2>/dev/null || true)"
    if [[ -z "$running" ]]; then
      bf_log ERROR "writer service is not running after restart: $svc"
      restart_ok=0
    fi
  done
  if (( restart_ok != 1 )); then
    quiesce_restore_status="failed"
    bf_log ERROR "manual recovery required (run from repo root): $recovery_cmd ${restart_services[*]}"
    return 1
  fi
  quiesce_completed_at="$(bf_now_iso)"
  quiesce_duration_seconds=$(( $(date +%s) - quiesce_started_epoch ))
  if (( quiesce_duration_seconds < 0 )); then
    quiesce_duration_seconds=0
  fi
  quiesce_restore_status="restored"
  quiesce_active=0
  return 0
}

on_exit() {
  local rc=$?
  trap - EXIT INT TERM
  set +e
  if (( quiesce_active == 1 )); then
    bf_log WARN "exit while writer services are stopped; restoring them"
    if ! restore_writers; then
      bf_log ERROR "writer services could not be restored automatically"
      (( rc == 0 )) && rc=1
    fi
  fi
  if (( rc != 0 )); then
    bf_log ERROR "backup failed stage=$failed_stage exit=$rc stamp=$stamp"
    rm -rf "$staging" 2>/dev/null
    write_metrics 0
    run_notify "$rc"
    if [[ "$quiesce_restore_status" == "failed" && ${#restart_services[@]} -gt 0 ]]; then
      echo "MANUAL RECOVERY (run from repo root): $recovery_cmd ${restart_services[*]}" >&2
    fi
    echo "BACKUP FAILED stage=$failed_stage exit=$rc stamp=$stamp log=$BF_LOG_FILE" >&2
  fi
  if [[ -n "$lock_dir" ]]; then
    rmdir "$lock_dir" 2>/dev/null
  fi
  exit "$rc"
}
trap on_exit EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

setup_remote() {
  if [[ -z "$remote_target" ]]; then
    bf_log WARN "BOOKFRIEND_BACKUP_REMOTE not configured: local-only backup (offsite/DR not covered)"
    return 0
  fi
  case "$remote_target" in
    rclone:*) remote_mode="rclone"; remote_spec="${remote_target#rclone:}" ;;
    file://*) remote_mode="local"; remote_spec="${remote_target#file://}" ;;
    /*|./*|[A-Za-z]:[\\/]*) remote_mode="local"; remote_spec="$remote_target" ;;
    *) bf_die "unsupported BOOKFRIEND_BACKUP_REMOTE (use rclone:<remote>:<path> or a mounted local directory): $(bf_mask_url "$remote_target")" ;;
  esac
  remote_masked="$(bf_mask_url "$remote_target")"
  if [[ "$remote_mode" == "rclone" ]]; then
    command -v rclone >/dev/null 2>&1 || bf_die "BOOKFRIEND_BACKUP_REMOTE uses rclone but rclone is not installed"
    [[ -n "$remote_spec" ]] || bf_die "BOOKFRIEND_BACKUP_REMOTE rclone spec is empty"
    bf_log INFO "remote rclone mode: $remote_masked"
  else
    [[ -d "$remote_spec" ]] || bf_die "BOOKFRIEND_BACKUP_REMOTE local path does not exist (mount the offsite disk first): $remote_spec"
    remote_local_abs="$(cd "$remote_spec" && pwd -P)"
    local backup_abs
    backup_abs="$(cd "$backup_root" && pwd -P)"
    case "$remote_local_abs/" in
      "$backup_abs"/*) bf_die "BOOKFRIEND_BACKUP_REMOTE must not be inside BOOKFRIEND_BACKUP_DIR" ;;
    esac
    case "$backup_abs/" in
      "$remote_local_abs"/*) bf_die "BOOKFRIEND_BACKUP_DIR must not be inside BOOKFRIEND_BACKUP_REMOTE" ;;
    esac
    bf_log INFO "remote local mode: $remote_local_abs (ensure it is a separate mount; script cannot verify)"
  fi
}

sync_remote() {
  local dest i remote_keep_n="$remote_keep"
  local -a remote_dirs=()
  case "$remote_mode" in
    none)
      return 0
      ;;
    local)
      dest="$remote_local_abs/$stamp"
      mkdir -p "$dest" || return 1
      cp -a "$out/." "$dest/" || return 1
      if ! (cd "$dest" && sha256sum -c SHA256SUMS >/dev/null); then
        bf_log ERROR "remote checksum verification failed: $dest"
        return 1
      fi
      remote_dir="$dest"
      mapfile -t remote_dirs < <(find "$remote_local_abs" -mindepth 1 -maxdepth 1 -type d \
        -regextype posix-extended -regex '.*/[0-9]{8}-[0-9]{6}' | sort -r)
      for ((i = remote_keep_n; i < ${#remote_dirs[@]}; i++)); do
        if [[ "${remote_dirs[$i]}" == "$dest" ]]; then
          continue
        fi
        rm -rf "${remote_dirs[$i]}" || bf_log WARN "failed to prune remote backup ${remote_dirs[$i]}"
      done
      bf_log INFO "remote copy ok: $dest checksum=ok"
      ;;
    rclone)
      dest="${remote_spec%/}/$stamp"
      if ! rclone copy "$out" "$dest" --checksum >/dev/null; then
        bf_log ERROR "rclone copy failed: $remote_masked"
        return 1
      fi
      if ! rclone check "$out" "$dest" --one-way >/dev/null; then
        bf_log ERROR "rclone checksum verification failed: $remote_masked"
        return 1
      fi
      remote_dir="$dest"
      mapfile -t remote_dirs < <(rclone lsf --dirs-only --format p "${remote_spec%/}" 2>/dev/null \
        | sed 's#/$##' | grep -E '^[0-9]{8}-[0-9]{6}$' | sort -r || true)
      for ((i = remote_keep_n; i < ${#remote_dirs[@]}; i++)); do
        rclone purge "${remote_spec%/}/${remote_dirs[$i]}" >/dev/null 2>&1 \
          || bf_log WARN "failed to prune remote backup ${remote_dirs[$i]}"
      done
      bf_log INFO "remote copy ok: $remote_masked checksum=ok"
      ;;
  esac
}

# --- precheck ---
bf_require_cmd docker gzip tar sha256sum date awk sed find
setup_remote
if [[ -n "$snapshot_cmd" && "$quiesce_requested" == "1" ]]; then
  bf_log WARN "BOOKFRIEND_BACKUP_SNAPSHOT_CMD is set; snapshot hook takes precedence and quiesce is skipped"
fi
bf_log INFO "backup start stamp=$stamp project=$project quiesce_requested=$quiesce_requested snapshot_hook=$([[ -n "$snapshot_cmd" ]] && echo configured || echo not-configured) remote=$remote_mode keep=$keep"

mkdir -p "$staging"
chmod 700 "$staging"

# --- consistency window ---
failed_stage="consistency-window"
if [[ -n "$snapshot_cmd" ]]; then
  consistency="snapshot-hook"
  snapshot_status="running"
  snapshot_started_at="$(bf_now_iso)"
  snapshot_started_epoch="$(date +%s)"
  bf_log INFO "running BOOKFRIEND_BACKUP_SNAPSHOT_CMD (snapshot hook takes precedence over quiesce)"
  if ! bash -c "$snapshot_cmd" >>"$BF_LOG_FILE" 2>&1; then
    snapshot_status="failed"
    bf_die "snapshot hook failed"
  fi
  snapshot_completed_at="$(bf_now_iso)"
  snapshot_duration_seconds=$(( $(date +%s) - snapshot_started_epoch ))
  snapshot_status="ok"
  bf_log INFO "snapshot hook ok duration_seconds=$snapshot_duration_seconds"
elif [[ "$quiesce_requested" == "1" ]]; then
  consistency="quiesced"
  failed_stage="quiesce-stop"
  for svc in "${quiesce_services[@]}"; do
    if [[ -n "$("${compose_apps[@]}" ps -q --status running "$svc" 2>/dev/null || true)" ]]; then
      running_writers+=("$svc")
    else
      quiesce_services_skipped="${quiesce_services_skipped:+$quiesce_services_skipped }$svc"
    fi
  done
  if (( ${#running_writers[@]} == 0 )); then
    quiesce_started_at="$(bf_now_iso)"
    quiesce_completed_at="$quiesce_started_at"
    quiesce_restore_status="not-needed"
    bf_log WARN "quiesce requested but no writer services are running ($quiesce_services_text); continuing with no writers"
  else
    quiesce_started_epoch="$(date +%s)"
    quiesce_started_at="$(bf_now_iso)"
    quiesce_active=1
    bf_log INFO "stopping writer services: ${running_writers[*]} (skipped: ${quiesce_services_skipped:-none})"
    for svc in "${running_writers[@]}"; do
      if ! "${compose_apps[@]}" stop "$svc" >>"$BF_LOG_FILE" 2>&1; then
        bf_die "failed to stop writer service during quiesce: $svc"
      fi
    done
    quiesce_services_stopped="${running_writers[*]}"
    for ((i = ${#running_writers[@]} - 1; i >= 0; i--)); do
      restart_services+=("${running_writers[$i]}")
    done
    bf_log INFO "writer services stopped; quiesce window started"
  fi
else
  consistency="online-best-effort"
  bf_log WARN "BOOKFRIEND_BACKUP_QUIESCE != 1: consistency=online-best-effort (writers are NOT stopped; restore may need reconciliation)"
fi

# --- data snapshot: mysqldump + volume tars ---
failed_stage="mysql-dump"
data_snapshot_started_at="$(bf_now_iso)"
data_snapshot_started_epoch="$(date +%s)"
bf_log INFO "dumping foundation database"
if ! "${compose[@]}" exec -T mysql sh -c '
  umask 077
  printf "[client]\nuser=root\npassword=%s\n" "$MYSQL_ROOT_PASSWORD" > /tmp/.bookfriend-mysqldump.cnf
  trap "rm -f /tmp/.bookfriend-mysqldump.cnf" EXIT
  exec mysqldump --defaults-extra-file=/tmp/.bookfriend-mysqldump.cnf --single-transaction --routines --triggers foundation
' | gzip >"$staging/foundation.sql.gz"; then
  bf_die "mysqldump failed"
fi
if [[ ! -s "$staging/foundation.sql.gz" ]] || ! gzip -t "$staging/foundation.sql.gz" 2>>"$BF_LOG_FILE"; then
  bf_die "dump file is empty or corrupt"
fi
backup_files=(foundation.sql.gz)
bf_log INFO "dump ok bytes=$(wc -c <"$staging/foundation.sql.gz" | tr -d ' ')"

failed_stage="volumes"
for name in uploads python-data archive; do
  volume="${project}_${name}"
  if docker volume inspect "$volume" >/dev/null 2>&1; then
    if ! docker run --rm -v "$volume:/data:ro" -v "$staging:/backup" "$tar_image" \
      tar czf "/backup/${name}.tar.gz" -C /data .; then
      bf_die "failed to archive volume $volume"
    fi
    if [[ ! -s "$staging/${name}.tar.gz" ]] || ! gzip -t "$staging/${name}.tar.gz" 2>>"$BF_LOG_FILE"; then
      bf_die "volume archive is empty or corrupt: ${name}.tar.gz"
    fi
    backup_files+=("${name}.tar.gz")
    bf_log INFO "volume archived: $name"
  else
    bf_log WARN "skip volume $name (not found)"
  fi
done
data_snapshot_completed_at="$(bf_now_iso)"
data_snapshot_completed_epoch="$(date +%s)"
bf_log INFO "data snapshot completed in $((data_snapshot_completed_epoch - data_snapshot_started_epoch))s"

# --- restore writer services (minimize downtime before metadata/SHA/remote) ---
failed_stage="quiesce-restart"
if [[ -n "$snapshot_cmd" ]]; then
  : # snapshot hook 模式下未停写
elif [[ "$quiesce_requested" == "1" ]]; then
  if (( quiesce_active == 1 )); then
    if ! restore_writers; then
      bf_die "failed to restart writer services after quiesce"
    fi
    bf_log INFO "writer services restarted; quiesce window duration_seconds=$quiesce_duration_seconds"
  fi
fi

# --- metadata + checksums ---
failed_stage="metadata"
revision="$(git rev-parse --short HEAD 2>/dev/null || echo unknown)"
created_at="$(bf_now_iso)"
completed_epoch="$(date +%s)"
backup_duration_seconds=$((completed_epoch - attempt_epoch))
if [[ -n "$remote_target" ]]; then
  remote_configured=1
else
  remote_configured=0
fi
{
  echo "backup_stamp=$stamp"
  echo "started_at=$started_at"
  echo "created_at=$created_at"
  echo "created_at_epoch=$completed_epoch"
  echo "backup_duration_seconds=$backup_duration_seconds"
  echo "git_revision=$revision"
  echo "compose_project=$project"
  echo "files=${backup_files[*]}"
  echo "consistency=$consistency"
  echo "quiesce_requested=$quiesce_requested"
  echo "quiesce_services_stopped=${quiesce_services_stopped:--}"
  echo "quiesce_services_skipped=${quiesce_services_skipped:--}"
  echo "quiesce_started=$quiesce_started_at"
  echo "quiesce_completed=$quiesce_completed_at"
  echo "quiesce_duration_seconds=$quiesce_duration_seconds"
  echo "quiesce_restore_status=$quiesce_restore_status"
  echo "snapshot_hook=$snapshot_status"
  echo "snapshot_started=$snapshot_started_at"
  echo "snapshot_completed=$snapshot_completed_at"
  echo "snapshot_duration_seconds=$snapshot_duration_seconds"
  echo "data_snapshot_started_at=$data_snapshot_started_at"
  echo "data_snapshot_completed_at=$data_snapshot_completed_at"
  echo "data_snapshot_started_epoch=$data_snapshot_started_epoch"
  echo "data_snapshot_completed_epoch=$data_snapshot_completed_epoch"
  echo "data_snapshot_duration_seconds=$((data_snapshot_completed_epoch - data_snapshot_started_epoch))"
  echo "remote_configured=$remote_configured"
  echo "remote_mode=$remote_mode"
  echo "remote_target=${remote_masked:--}"
  echo "remote_retention_keep=$remote_keep"
  echo "hostname=$(hostname 2>/dev/null || echo unknown)"
} >"$staging/metadata.txt"
backup_files+=(metadata.txt)

failed_stage="checksums"
(
  cd "$staging"
  sha256sum "${backup_files[@]}" >SHA256SUMS
)
chmod 600 "${staging}"/* 2>/dev/null || true

failed_stage="publish"
if [[ -e "$out" ]]; then
  bf_die "backup directory already exists: $out"
fi
mv "$staging" "$out"
chmod 700 "$out"
bf_log INFO "backup published: $out"

# --- remote copy + checksum + remote retention ---
failed_stage="remote"
if [[ -n "$remote_target" ]]; then
  if ! sync_remote; then
    bf_die "remote backup failed (local backup is valid at $out)"
  fi
fi

# --- local retention (best effort; runs after remote so a remote failure keeps old local backups) ---
failed_stage="retention"
mapfile -t existing < <(find "$backup_root" -mindepth 1 -maxdepth 1 -type d \
  -regextype posix-extended -regex '.*/[0-9]{8}-[0-9]{6}' | sort -r)
for ((i = keep; i < ${#existing[@]}; i++)); do
  if [[ "${existing[$i]}" == "$out" ]]; then
    continue
  fi
  if rm -rf "${existing[$i]}"; then
    bf_log INFO "pruned local backup ${existing[$i]}"
  else
    bf_log WARN "failed to prune local backup ${existing[$i]}"
  fi
done

failed_stage="metrics"
write_metrics 1
bf_log INFO "backup ok stamp=$stamp dir=$out consistency=$consistency remote=$remote_mode duration_seconds=$backup_duration_seconds"

ls -lh "$out"
echo "backup ok: $out consistency=$consistency quiesce_duration_seconds=$quiesce_duration_seconds remote=$remote_mode${remote_dir:+ remote_dir=$remote_dir}"
