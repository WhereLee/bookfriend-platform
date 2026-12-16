#!/usr/bin/env bash
# restore-drill.sh：隔离恢复 + manifest 全量/孤儿校验 + RPO marker + 对账 SQL + 应用冒烟 + RTO + 清理 + 失败路径。
# 使用 fake docker / fake curl，不依赖真实 Docker。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

PRE="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
POST="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
fixtures="$FAKE_DOCKER_FIXTURES"
export BOOKFRIEND_COMPOSE_PROJECT="bookfriend-platform"
export BOOKFRIEND_BACKUP_DIR="$TEST_TMP/backups"
mkdir -p "$BOOKFRIEND_BACKUP_DIR"
export BOOKFRIEND_DRILL_APP_PORT=18099
unset FAKE_RUNNING_APPS FAKE_VOLUMES FAKE_RPO_MARKERS FAKE_CURL_FAIL_PATH FAKE_PROD_MYSQL_RUNNING || true

base_epoch="$(date +%s)"
pre_epoch=$((base_epoch - 10))
data_done_epoch=$((base_epoch + 5))

# ---------- fixtures ----------
mkdir -p "$fixtures/archive_src/outbox/2026/12" "$fixtures/archive_src/business_orders/2026/12"
printf 'alpha\n' >"$fixtures/archive_src/outbox/2026/12/a.jsonl.gz"
printf 'beta\n' >"$fixtures/archive_src/business_orders/2026/12/b.jsonl.gz"
sha_a="$(sha256sum "$fixtures/archive_src/outbox/2026/12/a.jsonl.gz" | awk '{print $1}')"
sha_b="$(sha256sum "$fixtures/archive_src/business_orders/2026/12/b.jsonl.gz" | awk '{print $1}')"
write_manifest_ok() {
  printf 'outbox/2026/12/a.jsonl.gz\t%s\nbusiness_orders/2026/12/b.jsonl.gz\t%s\n' "$sha_a" "$sha_b" >"$fixtures/manifest.tsv"
}
write_manifest_ok

mkdir -p "$fixtures/uploads_src"
printf 'upload-1\n' >"$fixtures/uploads_src/u1.txt"
printf 'upload-2\n' >"$fixtures/uploads_src/u2.txt"

cat >"$fixtures/db_summary.txt" <<'EOF'
tables=42 flyway=29 users=3 books=2 orders=3 payments=2 refunds=1 recon=2 manifests=2
EOF
printf 'OK\n' >"$fixtures/recon_latest.txt"
printf 'OK\n' >"$fixtures/mockpay_recon_latest.txt"
printf '2|3|alice|USER|0|0\n' >"$fixtures/ctx_book.txt"
printf '42|4|bob|USER|2|0\n' >"$fixtures/ctx_order.txt"
printf 'PAY-1001|4|bob|USER|2|0\n' >"$fixtures/ctx_payment.txt"
printf 'REF-2001|4|bob|USER|2|0\n' >"$fixtures/ctx_refund.txt"
printf '1|rootadmin|ADMIN|0|0\n' >"$fixtures/ctx_admin.txt"

write_recon_ok() {
  local checks=(tokenEntriesBalanced payEntriesBalanced userCreditLiability userFrozenLiability
    creditLotConsistency salesPayable settledReservationUsage tokenTxnsBalanced payTxnsBalanced
    unscopedLedgerTransactions usageUserScoped refundClawConsistency userCreditLedgerConsistency
    userFrozenLedgerConsistency userCreditLotConsistency creditLotStatusConsistency
    orderPaymentLedgerConsistency usageDetailConsistency usagePriceConsistency
    unbilledWriteOffConsistency reservationUsagePricingConsistency duplicateReservationUsage
    expiredUnreportedReservations)
  : >"$fixtures/recon.tsv"
  local name
  for name in "${checks[@]}"; do
    printf '%s\t0\t0\n' "$name" >>"$fixtures/recon.tsv"
  done
}
write_recon_ok

# ---------- backup fixture ----------
backup_dir="$TEST_TMP/backup-20261217-020000"
mkdir -p "$backup_dir"
printf -- '-- MySQL dump\nCREATE TABLE t (id INT);\n' | gzip >"$backup_dir/foundation.sql.gz"
tar czf "$backup_dir/archive.tar.gz" -C "$fixtures/archive_src" .
tar czf "$backup_dir/uploads.tar.gz" -C "$fixtures/uploads_src" .
cat >"$backup_dir/metadata.txt" <<EOF
backup_stamp=20261217-020000
created_at=$(date -Iseconds)
created_at_epoch=$base_epoch
data_snapshot_started_epoch=$base_epoch
data_snapshot_completed_epoch=$data_done_epoch
consistency=quiesced
quiesce_requested=1
quiesce_services_stopped=quota-gateway mock-payment commerce-core
quiesce_restore_status=restored
quiesce_duration_seconds=3
snapshot_hook=not-configured
remote_mode=none
remote_configured=0
EOF
(
  cd "$backup_dir"
  sha256sum foundation.sql.gz archive.tar.gz uploads.tar.gz metadata.txt >SHA256SUMS
)

export FAKE_CURL_BOOK_ID=2
export FAKE_CURL_EXPECT_ORDER_OWNER_ID=4
export FAKE_CURL_EXPECT_PAYMENT_OWNER_ID=4
export FAKE_CURL_EXPECT_REFUND_OWNER_ID=4
export FAKE_CURL_EXPECT_ADMIN_ID=1

reset_case() {
  reset_fake_docker
  export FAKE_IMAGES="bookfriend-platform-commerce-core:latest bookfriend-platform-mock-payment:latest"
  export FAKE_CURL_EXPECT_ORDER_OWNER_ID=4
  export FAKE_CURL_EXPECT_PAYMENT_OWNER_ID=4
  export FAKE_CURL_EXPECT_REFUND_OWNER_ID=4
  export FAKE_CURL_EXPECT_ADMIN_ID=1
  export FAKE_RESTORED_MARKERS=$'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t'"$pre_epoch"
  unset FAKE_CURL_FAIL_PATH FAKE_MOCKPAY_RECON_STATUS FAKE_MOCKPAY_RECON_RUN_STATUS FAKE_MOCKPAY_RECON_NONE || true
  rm -rf "$BOOKFRIEND_BACKUP_DIR/metrics"
}

drill_out=""
drill_rc=0
report=""
run_drill() {
  report="$TEST_TMP/report-$1.txt"
  shift
  set +e
  drill_out="$(bash scripts/restore-drill.sh "$@" --report "$report" 2>&1)"
  drill_rc=$?
  set -e
}

metrics() {
  printf '%s\n' "$BOOKFRIEND_BACKUP_DIR/metrics/bookfriend_restore_drill.prom"
}

assert_cleanup_events() {
  local events
  events="$(cat "$FAKE_DOCKER_STATE/events.log")"
  assert_contains "$events" "network-rm bf-restore-drill-" "network removed"
  assert_contains "$events" "volume-rm bf-restore-drill-" "volume removed"
  assert_eq "" "$(cat "$FAKE_DOCKER_STATE/containers" 2>/dev/null)" "containers removed"
  assert_eq "" "$(cat "$FAKE_DOCKER_STATE/running" 2>/dev/null)" "running containers removed"
}

# ---------- 1. happy path ----------
reset_case
run_drill ok "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 0 "$drill_rc" "happy drill exit (output: $drill_out)"
assert_file "$report"
assert_kv_eq "$report" drill_status OK "drill status"
assert_kv_eq "$report" sha256sums ok "sha256sums"
assert_kv_eq "$report" gzip_tar_validation ok "tar validation"
assert_kv_eq "$report" metadata present "metadata"
assert_kv_eq "$report" backup_stamp 20261217-020000 "backup stamp"
assert_kv_uint "$report" db_restore_ms "db restore ms"
assert_kv_eq "$report" db_orders 3 "db orders"
assert_kv_eq "$report" db_manifests 2 "db manifests"
assert_kv_eq "$report" uploads_files_verified 2 "uploads verified"
assert_kv_eq "$report" uploads_readable 1 "uploads readable"
assert_kv_eq "$report" archive_manifest_total 2 "manifest total"
assert_kv_eq "$report" archive_manifest_ok 2 "manifest ok"
assert_kv_eq "$report" archive_manifest_missing 0 "manifest missing"
assert_kv_eq "$report" archive_manifest_mismatch 0 "manifest mismatch"
assert_kv_eq "$report" archive_manifest_verification ok "manifest verification"
assert_kv_eq "$report" rpo_marker_pre present "rpo pre present"
assert_kv_eq "$report" rpo_marker_post_in_restore absent "rpo post absent"
assert_kv_eq "$report" rpo_upper_bound_seconds 15 "rpo upper bound"
assert_kv_eq "$report" recon_sql_ok 1 "recon sql ok"
assert_kv_eq "$report" recon_latest OK "recon latest"
assert_kv_eq "$report" mockpay_recon_latest OK "mockpay recon latest"
assert_kv_eq "$report" app_ready ok "app ready"
assert_kv_eq "$report" mockpay_started 1 "mockpay started"
assert_kv_eq "$report" smoke_ok 1 "smoke ok"
assert_kv_eq "$report" smoke_existing_book_get ok "existing book get"
assert_kv_eq "$report" smoke_existing_order_get ok "existing order get"
assert_kv_eq "$report" smoke_existing_payment_get ok "existing payment get"
assert_kv_eq "$report" smoke_existing_refund_get ok "existing refund get"
assert_kv_eq "$report" smoke_admin_ops_summary ok "admin ops summary"
assert_kv_eq "$report" smoke_mockpay_recon_run OK "mockpay recon run"
assert_kv_eq "$report" smoke_mockpay_recon_latest ok "mockpay recon latest smoke"
assert_kv_eq "$report" recon_latest_final OK "recon latest final"
assert_kv_eq "$report" mockpay_recon_latest_final OK "mockpay recon latest final"
assert_kv_uint "$report" app_start_seconds "app start"
assert_kv_uint "$report" volumes_restore_ms "volumes restore ms"
assert_kv_uint "$report" smoke_duration_ms "smoke ms"
assert_kv_uint "$report" restore_rto_seconds "rto seconds"
assert_kv_uint "$report" drill_total_seconds "drill total seconds"
assert_kv_uint "$report" backup_age_seconds "backup age"
assert_contains "$drill_out" "restore drill completed successfully" "success output"
events="$(cat "$FAKE_DOCKER_STATE/events.log")"
assert_contains "$events" "restore-dump" "restore dump"
assert_contains "$events" "recon-sql" "recon sql invoked"
assert_contains "$events" "run-detached bf-restore-drill-" "app/containers started"
assert_contains "$(cat "$FAKE_CURL_LOG")" "GET /api/orders/42" "existing order endpoint called"
assert_contains "$(cat "$FAKE_CURL_LOG")" "POST /api/admin/payments/mockpay-recon/run" "recon run called"
assert_cleanup_events
assert_prom_eq "$(metrics)" bookfriend_restore_drill_last_status 1 "drill metrics status"
assert_prom_eq "$(metrics)" bookfriend_restore_drill_last_rpo_seconds 15 "drill metrics rpo"
assert_prom_uint "$(metrics)" bookfriend_restore_drill_last_rto_seconds "drill metrics rto"
assert_prom_uint "$(metrics)" bookfriend_restore_drill_last_success_timestamp_seconds "drill metrics success ts"

# ---------- 2. --keep 保留隔离资源 ----------
reset_case
run_drill keep "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST" --keep
assert_eq 0 "$drill_rc" "--keep exit (output: $drill_out)"
assert_kv_eq "$report" drill_keep 1 "--keep reported"
assert_contains "$drill_out" "kept resources:" "--keep output"
[[ -s "$FAKE_DOCKER_STATE/containers" ]] || fail "--keep should keep containers"
kept_vol_dir="$(printf '%s\n' "$drill_out" | sed -n 's/.*vol_dir=\([^ ]*\).*/\1/p' | head -1)"
if [[ -n "$kept_vol_dir" && "$kept_vol_dir" != "none" ]]; then
  rm -rf "$kept_vol_dir"
fi
reset_fake_docker

# ---------- 3. SHA256SUMS 缺失 -> 失败 ----------
no_sha_dir="$TEST_TMP/backup-no-sha"
cp -a "$backup_dir" "$no_sha_dir"
rm -f "$no_sha_dir/SHA256SUMS"
reset_case
run_drill nosha "$no_sha_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "no sha exit"
assert_kv_eq "$report" drill_status FAILED "no sha status"
assert_kv_eq "$report" failed_stage verify-backup "no sha stage"
assert_contains "$drill_out" "SHA256SUMS missing" "no sha message"

# ---------- 4. manifest 引用缺失 -> 失败 ----------
printf 'outbox/2026/12/a.jsonl.gz\t%s\noutbox/2026/12/missing.jsonl.gz\t%s\n' "$sha_a" "$sha_b" >"$fixtures/manifest.tsv"
reset_case
run_drill manifest "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "manifest missing exit"
assert_kv_eq "$report" failed_stage manifest-verify "manifest failed stage"
assert_kv_eq "$report" archive_manifest_missing 1 "manifest missing count"
assert_kv_eq "$report" archive_manifest_verification failed "manifest verification failed"
assert_cleanup_events
write_manifest_ok

# ---------- 5. manifest 哈希不一致 -> 失败 ----------
printf 'outbox/2026/12/a.jsonl.gz\t%s\nbusiness_orders/2026/12/b.jsonl.gz\t%s\n' "0000000000000000000000000000000000000000000000000000000000000000" "$sha_b" >"$fixtures/manifest.tsv"
reset_case
run_drill mismatch "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "manifest mismatch exit"
assert_kv_eq "$report" archive_manifest_mismatch 1 "manifest mismatch count"
assert_kv_eq "$report" failed_stage manifest-verify "manifest mismatch stage"
write_manifest_ok

# ---------- 6. RPO pre marker 缺失 -> 失败 ----------
reset_case
unset FAKE_RESTORED_MARKERS
run_drill nopre "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "pre marker missing exit"
assert_kv_eq "$report" failed_stage rpo-marker "pre marker stage"
assert_contains "$drill_out" "pre-backup RPO marker was not found" "pre marker message"
assert_cleanup_events

# ---------- 7. RPO post marker 出现在恢复库 -> 失败 ----------
reset_case
export FAKE_RESTORED_MARKERS=$'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\t'"$pre_epoch"$'\nbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb\t'"$base_epoch"
run_drill postpresent "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "post marker present exit"
assert_kv_eq "$report" failed_stage rpo-marker "post marker stage"
assert_contains "$drill_out" "post-backup RPO marker must NOT be present" "post marker message"
reset_case

# ---------- 8. 对账 SQL 不一致 -> 失败 ----------
sed -i 's/^salesPayable\t0\t0$/salesPayable\t5\t0/' "$fixtures/recon.tsv"
reset_case
run_drill reconbad "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "recon mismatch exit"
assert_kv_eq "$report" failed_stage recon-sql "recon stage"
assert_kv_eq "$report" recon_sql_ok 0 "recon sql not ok"
assert_kv_eq "$report" recon_sql_salesPayable "MISMATCH:actual=5:expected=0" "recon mismatch detail"
assert_cleanup_events
write_recon_ok

# ---------- 9. 应用镜像缺失 -> 失败 ----------
reset_case
export FAKE_IMAGES=""
run_drill noimage "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "app image missing exit"
assert_kv_eq "$report" failed_stage app-image "app image stage"
assert_contains "$drill_out" "app image not found" "app image message"
assert_cleanup_events
export FAKE_IMAGES="bookfriend-platform-commerce-core:latest bookfriend-platform-mock-payment:latest"

# ---------- 10. JWT sub 不匹配 -> smoke 失败 ----------
reset_case
export FAKE_CURL_EXPECT_ORDER_OWNER_ID=99
run_drill ownerbad "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "owner mismatch exit"
assert_kv_eq "$report" failed_stage app-smoke "smoke stage"
assert_kv_eq "$report" smoke_ok 0 "smoke failed"
assert_kv_eq "$report" smoke_existing_order_get FAILED "smoke failed step"
assert_cleanup_events
export FAKE_CURL_EXPECT_ORDER_OWNER_ID=4

# ---------- 11. --skip-app 且无镜像：数据层校验通过 ----------
reset_case
export FAKE_IMAGES=""
run_drill skipapp "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST" --skip-app
assert_eq 0 "$drill_rc" "skip-app exit (output: $drill_out)"
assert_kv_eq "$report" app_level skipped "app skipped"
assert_kv_eq "$report" drill_status OK "skip-app status"
assert_kv_eq "$report" recon_sql_ok 1 "skip-app recon sql"
assert_kv_eq "$report" rpo_marker_pre present "skip-app rpo"
assert_kv_uint "$report" restore_rto_seconds "skip-app rto"
assert_not_contains "$(cat "$FAKE_DOCKER_STATE/containers")" "-app" "skip-app no app containers"
assert_not_contains "$(cat "$FAKE_DOCKER_STATE/containers")" "-redis" "skip-app no redis"
assert_not_contains "$(cat "$FAKE_DOCKER_STATE/containers")" "-mockpay" "skip-app no mockpay"
assert_cleanup_events
export FAKE_IMAGES="bookfriend-platform-commerce-core:latest bookfriend-platform-mock-payment:latest"

# ---------- 12. 恢复 DB 失败：清理 + 失败报告 ----------
reset_case
export FAKE_FAIL_RESTORE=1
run_drill restorefail "$backup_dir" --rpo-pre "$PRE" --rpo-post "$POST"
assert_eq 1 "$drill_rc" "restore failure exit"
assert_kv_eq "$report" failed_stage db-restore "restore failure stage"
assert_cleanup_events
unset FAKE_FAIL_RESTORE

echo "test_restore_drill PASS"
