#!/usr/bin/env bash
# backup.sh：quiesce 停写窗口/异常恢复、online-best-effort、snapshot hook、overlay、锁、
# 元数据/SHA、保留策略、异地本地模式、失败指标与通知。全程 fake docker，不依赖真实 Docker。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

work="$TEST_TMP/work"
mkdir -p "$work"
fixtures="$FAKE_DOCKER_FIXTURES"
mkdir -p "$fixtures/archive_src/outbox/2026/12" "$fixtures/uploads_src"
printf 'archive-a\n' >"$fixtures/archive_src/outbox/2026/12/a.jsonl.gz"
printf 'upload-a\n' >"$fixtures/uploads_src/a.txt"
printf -- '-- MySQL dump\nCREATE TABLE t (id INT);\n' >"$fixtures/dump.sql"

export BOOKFRIEND_COMPOSE_PROJECT="bookfriend-platform"
export BOOKFRIEND_BACKUP_KEEP=2
export BOOKFRIEND_BACKUP_RESTART_SLEEP=0
export FAKE_VOLUMES="bookfriend-platform_uploads bookfriend-platform_archive"
export FAKE_RUNNING_APPS="quota-gateway mock-payment commerce-core"
unset COMPOSE_FILE BOOKFRIEND_COMPOSE_FILES BOOKFRIEND_BACKUP_QUIESCE || true

scenario=""
new_scenario() {
  scenario="$1"
  reset_fake_docker
  export BOOKFRIEND_BACKUP_DIR="$work/backups-$scenario"
  export BOOKFRIEND_BACKUP_METRICS_DIR="$BOOKFRIEND_BACKUP_DIR/metrics"
  mkdir -p "$BOOKFRIEND_BACKUP_DIR"
  export FAKE_RUNNING_APPS="quota-gateway mock-payment commerce-core"
  export FAKE_VOLUMES="bookfriend-platform_uploads bookfriend-platform_archive"
  unset BOOKFRIEND_BACKUP_REMOTE BOOKFRIEND_BACKUP_REMOTE_KEEP BOOKFRIEND_BACKUP_NOTIFY_CMD \
    BOOKFRIEND_BACKUP_SNAPSHOT_CMD COMPOSE_FILE BOOKFRIEND_COMPOSE_FILES || true
}

backup_out=""
backup_rc=0
run_backup() {
  set +e
  backup_out="$(env "$@" bash scripts/backup.sh 2>&1)"
  backup_rc=$?
  set -e
}

backup_dirs() {
  find "$BOOKFRIEND_BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d \
    -regextype posix-extended -regex '.*/[0-9]{8}-[0-9]{6}' | sort
}

event_line() {
  grep -nFx -- "$1" "$FAKE_DOCKER_STATE/events.log" 2>/dev/null | head -1 | cut -d: -f1 || true
}

assert_before() {
  local a b
  a="$(event_line "$1")"
  b="$(event_line "$2")"
  if [[ -z "$a" || -z "$b" || "$a" -ge "$b" ]]; then
    fail "expected event [$1] before [$2] (lines: a=$a b=$b; events: $(tr '\n' '|' <"$FAKE_DOCKER_STATE/events.log" 2>/dev/null))"
  fi
}

running_now() {
  if [[ -f "$FAKE_DOCKER_STATE/running" ]]; then
    sort "$FAKE_DOCKER_STATE/running" | tr '\n' ' ' | sed 's/ $//'
  fi
}

metrics_file() {
  printf '%s\n' "$BOOKFRIEND_BACKUP_DIR/metrics/bookfriend_backup.prom"
}

# ---------- 1. quiesce=1 正常路径 ----------
new_scenario quiesce
run_backup BOOKFRIEND_BACKUP_QUIESCE=1
assert_eq 0 "$backup_rc" "quiesce backup exit (output: $backup_out)"
assert_contains "$backup_out" "backup ok" "backup ok output"
dir="$(backup_dirs | tail -1)"
assert_file "$dir/metadata.txt"
assert_file "$dir/SHA256SUMS"
assert_file "$dir/foundation.sql.gz"
assert_file "$dir/uploads.tar.gz"
assert_file "$dir/archive.tar.gz"
assert_no_file "$dir/python-data.tar.gz"
assert_ok bash -c "cd '$dir' && sha256sum -c SHA256SUMS >/dev/null"
assert_eq "quiesced" "$(kv_get "$dir/metadata.txt" consistency)" "consistency"
assert_eq "1" "$(kv_get "$dir/metadata.txt" quiesce_requested)" "quiesce_requested"
assert_eq "quota-gateway mock-payment commerce-core" "$(kv_get "$dir/metadata.txt" quiesce_services_stopped)" "stopped services"
assert_eq "-" "$(kv_get "$dir/metadata.txt" quiesce_services_skipped)" "skipped services"
assert_eq "restored" "$(kv_get "$dir/metadata.txt" quiesce_restore_status)" "restore status"
assert_eq "foundation.sql.gz uploads.tar.gz archive.tar.gz" "$(kv_get "$dir/metadata.txt" files)" "files list"
assert_eq "not-configured" "$(kv_get "$dir/metadata.txt" snapshot_hook)" "snapshot hook"
assert_eq "none" "$(kv_get "$dir/metadata.txt" remote_mode)" "remote mode default"
assert_eq "0" "$(kv_get "$dir/metadata.txt" remote_configured)" "remote configured default"
assert_kv_uint "$dir/metadata.txt" quiesce_duration_seconds "quiesce duration"
assert_kv_uint "$dir/metadata.txt" backup_duration_seconds "backup duration"
assert_kv_uint "$dir/metadata.txt" data_snapshot_duration_seconds "data snapshot duration"
assert_time_iso() {
  [[ "$1" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2} ]] || fail "not ISO time: $1"
}
assert_time_iso "$(kv_get "$dir/metadata.txt" quiesce_started)"
assert_time_iso "$(kv_get "$dir/metadata.txt" quiesce_completed)"
assert_time_iso "$(kv_get "$dir/metadata.txt" created_at)"
assert_eq "" "$(find "$BOOKFRIEND_BACKUP_DIR" -maxdepth 1 -name '.staging-*' -print)" "no staging leftovers"
assert_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "mysqldump" "dump called"
assert_before "stop quota-gateway" "mysqldump" "gateway stopped before dump"
assert_before "mysqldump" "start commerce-core" "dump before restart"
assert_before "tar archive archive.tar.gz" "start commerce-core" "archive tar before restart"
assert_before "tar uploads uploads.tar.gz" "start commerce-core" "uploads tar before restart"
assert_before "start commerce-core" "start mock-payment" "core restarts before mockpay"
assert_before "start mock-payment" "start quota-gateway" "mockpay restarts before gateway"
assert_eq "commerce-core mock-payment quota-gateway" "$(running_now)" "all writer services running after backup"
assert_contains "$(cat "$FAKE_DOCKER_LOG")" "docker compose -p bookfriend-platform --profile apps stop quota-gateway" "base compose stop"
assert_contains "$backup_out" "BOOKFRIEND_BACKUP_REMOTE not configured" "remote warning"
assert_prom_eq "$(metrics_file)" bookfriend_backup_last_status 1 "metrics status=1"
assert_prom_eq "$(metrics_file)" bookfriend_backup_last_consistency_quiesced 1 "metrics consistency"
assert_prom_eq "$(metrics_file)" bookfriend_backup_last_rpo_seconds 0 "first backup rpo=0"
assert_prom_uint "$(metrics_file)" bookfriend_backup_last_success_timestamp_seconds "metrics success ts"
assert_prom_uint "$(metrics_file)" bookfriend_backup_last_duration_seconds "metrics duration"
assert_file "$BOOKFRIEND_BACKUP_DIR/logs/backup.log"

# ---------- 2. overlay：BOOKFRIEND_COMPOSE_FILES 显式 -f ----------
new_scenario overlay
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 BOOKFRIEND_COMPOSE_FILES="docker-compose.yml:docker-compose.prod.yml"
assert_eq 0 "$backup_rc" "overlay backup exit"
assert_contains "$(cat "$FAKE_DOCKER_LOG")" "docker compose -p bookfriend-platform -f docker-compose.yml -f docker-compose.prod.yml --profile apps stop quota-gateway" "overlay stop args"
assert_contains "$(cat "$FAKE_DOCKER_LOG")" "docker compose -p bookfriend-platform -f docker-compose.yml -f docker-compose.prod.yml exec -T mysql" "overlay dump args"
assert_contains "$(cat "$FAKE_DOCKER_LOG")" "-f docker-compose.yml -f docker-compose.prod.yml --profile apps start commerce-core" "overlay start args"

# ---------- 3. quiesce=0：online-best-effort ----------
new_scenario online
run_backup BOOKFRIEND_BACKUP_QUIESCE=0
assert_eq 0 "$backup_rc" "online backup exit"
dir="$(backup_dirs | tail -1)"
assert_eq "online-best-effort" "$(kv_get "$dir/metadata.txt" consistency)" "online consistency"
assert_eq "not-needed" "$(kv_get "$dir/metadata.txt" quiesce_restore_status)" "online restore status"
assert_eq "0" "$(kv_get "$dir/metadata.txt" quiesce_requested)" "online quiesce requested"
assert_not_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "stop quota-gateway" "online no stop"
assert_not_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "start commerce-core" "online no start"
assert_prom_eq "$(metrics_file)" bookfriend_backup_last_consistency_quiesced 0 "online metrics consistency"
assert_contains "$backup_out" "online-best-effort" "online warning"

# ---------- 4. snapshot hook 优先于 quiesce ----------
new_scenario snapshot
snap_file="$work/snapshot.ok"
rm -f "$snap_file"
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 "BOOKFRIEND_BACKUP_SNAPSHOT_CMD=touch $snap_file"
assert_eq 0 "$backup_rc" "snapshot backup exit (output: $backup_out)"
assert_file "$snap_file"
dir="$(backup_dirs | tail -1)"
assert_eq "snapshot-hook" "$(kv_get "$dir/metadata.txt" consistency)" "snapshot consistency"
assert_eq "ok" "$(kv_get "$dir/metadata.txt" snapshot_hook)" "snapshot hook status"
assert_prom_eq "$(metrics_file)" bookfriend_backup_last_consistency_quiesced 1 "snapshot metrics consistency"
assert_not_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "stop quota-gateway" "snapshot no stop"
assert_contains "$backup_out" "snapshot hook takes precedence" "snapshot precedence warning"

# ---------- 5. 停写期间失败：trap 恢复服务 + 失败指标/通知 + 保留上次成功时间 ----------
new_scenario faildump
run_backup BOOKFRIEND_BACKUP_QUIESCE=1
assert_eq 0 "$backup_rc" "faildump seed success"
success_ts="$(prom_get "$(metrics_file)" bookfriend_backup_last_success_timestamp_seconds)"
assert_prom_uint "$(metrics_file)" bookfriend_backup_last_success_timestamp_seconds "seed success ts"
reset_fake_docker
# fake docker 重新初始化 running 列表（沿用 env）；保留 backup dir 以验证 last_success 保留
notify_file="$work/notify.txt"
rm -f "$notify_file"
notify_cmd="printf 'notify-stage=%s\\n' \"\$BOOKFRIEND_BACKUP_FAILURE_STAGE\" > $notify_file"
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 FAKE_FAIL_DUMP=1 "BOOKFRIEND_BACKUP_NOTIFY_CMD=$notify_cmd"
assert_eq 1 "$backup_rc" "failed dump exit"
assert_contains "$backup_out" "BACKUP FAILED stage=mysql-dump" "failure stage in output"
assert_contains "$backup_out" "backup failed stage=mysql-dump" "failure log"
assert_eq "commerce-core mock-payment quota-gateway" "$(running_now)" "services restored after dump failure"
assert_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "start quota-gateway" "trap restarted gateway"
assert_eq "" "$(find "$BOOKFRIEND_BACKUP_DIR" -maxdepth 1 -name '.staging-*' -print)" "staging cleaned on failure"
assert_eq 1 "$(backup_dirs | wc -l | tr -d ' ')" "failed run published no new backup dir"
assert_prom_eq "$(metrics_file)" bookfriend_backup_last_status 0 "failure metrics status=0"
assert_eq "$success_ts" "$(prom_get "$(metrics_file)" bookfriend_backup_last_success_timestamp_seconds)" "last success preserved"
assert_prom_uint "$(metrics_file)" bookfriend_backup_last_failure_timestamp_seconds "failure ts"
assert_file "$notify_file"
assert_contains "$(cat "$notify_file")" "notify-stage=mysql-dump" "notify hook env"

# ---------- 6. 恢复写入服务失败：退出非 0、人工恢复命令带 overlay、指标失败 ----------
new_scenario restartfail
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 FAKE_FAIL_START=1 BOOKFRIEND_COMPOSE_FILES="docker-compose.yml:docker-compose.prod.yml"
assert_eq 1 "$backup_rc" "restart failure exit"
assert_contains "$backup_out" "manual recovery required" "manual recovery log"
assert_contains "$backup_out" "MANUAL RECOVERY" "manual recovery output"
assert_contains "$backup_out" "docker compose -p bookfriend-platform -f docker-compose.yml -f docker-compose.prod.yml --profile apps start commerce-core mock-payment quota-gateway" "manual recovery command includes overlay"
assert_eq "" "$(backup_dirs)" "restart failure published no backup"
assert_prom_eq "$(metrics_file)" bookfriend_backup_last_status 0 "restart failure metrics status=0"
assert_eq "0" "$(running_now | grep -c 'quota-gateway' || true)" "gateway down when restart failed"

# ---------- 7. tar 失败也恢复服务 ----------
new_scenario tarlfail
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 FAKE_FAIL_TAR_NAME=archive
assert_eq 1 "$backup_rc" "tar failure exit"
assert_contains "$backup_out" "BACKUP FAILED stage=volumes" "tar failure stage"
assert_eq "commerce-core mock-payment quota-gateway" "$(running_now)" "services restored after tar failure"

# ---------- 8. 锁：已有备份运行 ----------
new_scenario lock
run_backup FAKE_FLOCK_BUSY=1
assert_eq 1 "$backup_rc" "lock busy exit"
assert_contains "$backup_out" "another backup is already running" "lock busy message"
assert_eq "" "$(backup_dirs)" "lock busy no backup"
assert_no_file "$(metrics_file)"

# ---------- 9. 保留策略：本地 keep=2 ----------
new_scenario retention
mkdir -p "$BOOKFRIEND_BACKUP_DIR/20260101-000000" "$BOOKFRIEND_BACKUP_DIR/20260102-000000" "$BOOKFRIEND_BACKUP_DIR/20260103-000000"
printf 'old\n' >"$BOOKFRIEND_BACKUP_DIR/20260101-000000/old.txt"
printf 'keep\n' >"$BOOKFRIEND_BACKUP_DIR/20260103-000000/old.txt"
run_backup BOOKFRIEND_BACKUP_QUIESCE=0 BOOKFRIEND_BACKUP_KEEP=2
assert_eq 0 "$backup_rc" "retention backup exit"
assert_eq 2 "$(backup_dirs | wc -l | tr -d ' ')" "local retention keeps 2"
assert_no_file "$BOOKFRIEND_BACKUP_DIR/20260101-000000"
assert_no_file "$BOOKFRIEND_BACKUP_DIR/20260102-000000"
assert_file "$BOOKFRIEND_BACKUP_DIR/20260103-000000/old.txt"

# ---------- 10. 异地：本地挂载目录模式 + 远端校验 + 远端保留 ----------
new_scenario remote
offsite="$work/offsite"
mkdir -p "$offsite/20260101-000000"
printf 'old remote\n' >"$offsite/20260101-000000/old.txt"
run_backup BOOKFRIEND_BACKUP_QUIESCE=0 "BOOKFRIEND_BACKUP_REMOTE=$offsite" BOOKFRIEND_BACKUP_REMOTE_KEEP=1
assert_eq 0 "$backup_rc" "remote backup exit (output: $backup_out)"
dir="$(backup_dirs | tail -1)"
stamp_name="$(basename "$dir")"
assert_eq "1" "$(kv_get "$dir/metadata.txt" remote_configured)" "remote configured"
assert_eq "local" "$(kv_get "$dir/metadata.txt" remote_mode)" "remote mode local"
assert_eq "$offsite" "$(kv_get "$dir/metadata.txt" remote_target)" "remote target masked"
assert_file "$offsite/$stamp_name/SHA256SUMS"
assert_ok bash -c "cd '$offsite/$stamp_name' && sha256sum -c SHA256SUMS >/dev/null"
assert_no_file "$offsite/20260101-000000"
assert_contains "$backup_out" "remote copy ok" "remote copy log"

# ---------- 11. 异地配置边界错误：不进入停写 ----------
new_scenario badremote
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 BOOKFRIEND_BACKUP_REMOTE="http://example.invalid/backups"
assert_eq 1 "$backup_rc" "bad remote exit"
assert_contains "$backup_out" "unsupported BOOKFRIEND_BACKUP_REMOTE" "bad remote message"
assert_not_contains "$(cat "$FAKE_DOCKER_STATE/events.log" 2>/dev/null || true)" "stop quota-gateway" "bad remote no quiesce"
assert_eq "" "$(cat "$FAKE_DOCKER_STATE/events.log" 2>/dev/null || true)" "bad remote made no docker calls"

# 异地目录不存在
new_scenario missingremote
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 "BOOKFRIEND_BACKUP_REMOTE=$work/not-mounted"
assert_eq 1 "$backup_rc" "missing remote dir exit"
assert_contains "$backup_out" "does not exist" "missing remote message"

# 异地配置在 backup dir 内部：拒绝
new_scenario sameremote
mkdir -p "$BOOKFRIEND_BACKUP_DIR/offsite-inside"
run_backup BOOKFRIEND_BACKUP_QUIESCE=1 "BOOKFRIEND_BACKUP_REMOTE=$BOOKFRIEND_BACKUP_DIR/offsite-inside"
assert_eq 1 "$backup_rc" "remote inside backup dir exit"
assert_contains "$backup_out" "must not be inside" "same fs guard"

# ---------- 12. 缺失卷：警告并跳过 ----------
new_scenario missingvol
run_backup BOOKFRIEND_BACKUP_QUIESCE=0 FAKE_VOLUMES="bookfriend-platform_uploads"
assert_eq 0 "$backup_rc" "missing volume backup exit"
dir="$(backup_dirs | tail -1)"
assert_eq "foundation.sql.gz uploads.tar.gz" "$(kv_get "$dir/metadata.txt" files)" "missing volume files"
assert_contains "$backup_out" "skip volume archive (not found)" "missing volume warning"
assert_no_file "$dir/archive.tar.gz"

echo "test_backup PASS"
