#!/usr/bin/env bash
# backup-dr-drill.sh：pre marker -> backup(quiesce) -> post marker -> restore-drill -> marker 清理 -> RPO/RTO 报告。
# 使用 fake docker / fake curl；验证 marker 端到端语义（pre 在恢复库、post 不在、源库清理）。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

fixtures="$FAKE_DOCKER_FIXTURES"
export BOOKFRIEND_COMPOSE_PROJECT="bookfriend-platform"
export BOOKFRIEND_BACKUP_DIR="$TEST_TMP/backups"
export BOOKFRIEND_BACKUP_KEEP=2
export BOOKFRIEND_BACKUP_RESTART_SLEEP=0
export BOOKFRIEND_DRILL_APP_PORT=18099
export FAKE_CURL_BOOK_ID=2
export FAKE_CURL_EXPECT_ORDER_OWNER_ID=4
export FAKE_CURL_EXPECT_PAYMENT_OWNER_ID=4
export FAKE_CURL_EXPECT_REFUND_OWNER_ID=4
export FAKE_CURL_EXPECT_ADMIN_ID=1
mkdir -p "$BOOKFRIEND_BACKUP_DIR" "$TEST_TMP/reports"

# ---------- fixtures ----------
mkdir -p "$fixtures/archive_src/outbox/2026/12" "$fixtures/uploads_src"
printf 'alpha\n' >"$fixtures/archive_src/outbox/2026/12/a.jsonl.gz"
printf 'upload-1\n' >"$fixtures/uploads_src/u1.txt"
printf -- '-- MySQL dump\nCREATE TABLE t (id INT);\n' >"$fixtures/dump.sql"
sha_a="$(sha256sum "$fixtures/archive_src/outbox/2026/12/a.jsonl.gz" | awk '{print $1}')"
printf 'outbox/2026/12/a.jsonl.gz\t%s\n' "$sha_a" >"$fixtures/manifest.tsv"
cat >"$fixtures/db_summary.txt" <<'EOF'
tables=42 flyway=29 users=3 books=2 orders=3 payments=2 refunds=1 recon=2 manifests=1
EOF
printf 'OK\n' >"$fixtures/recon_latest.txt"
printf 'OK\n' >"$fixtures/mockpay_recon_latest.txt"
printf '2|3|alice|USER|0|0\n' >"$fixtures/ctx_book.txt"
printf '42|4|bob|USER|2|0\n' >"$fixtures/ctx_order.txt"
printf 'PAY-1001|4|bob|USER|2|0\n' >"$fixtures/ctx_payment.txt"
printf 'REF-2001|4|bob|USER|2|0\n' >"$fixtures/ctx_refund.txt"
printf '1|rootadmin|ADMIN|0|0\n' >"$fixtures/ctx_admin.txt"
checks=(tokenEntriesBalanced payEntriesBalanced userCreditLiability userFrozenLiability
  creditLotConsistency salesPayable settledReservationUsage tokenTxnsBalanced payTxnsBalanced
  unscopedLedgerTransactions usageUserScoped refundClawConsistency userCreditLedgerConsistency
  userFrozenLedgerConsistency userCreditLotConsistency creditLotStatusConsistency
  orderPaymentLedgerConsistency usageDetailConsistency usagePriceConsistency
  unbilledWriteOffConsistency reservationUsagePricingConsistency duplicateReservationUsage
  expiredUnreportedReservations)
: >"$fixtures/recon.tsv"
for name in "${checks[@]}"; do
  printf '%s\t0\t0\n' "$name" >>"$fixtures/recon.tsv"
done

reset_all() {
  reset_fake_docker
  rm -rf "$TEST_TMP/reports"
  mkdir -p "$TEST_TMP/reports"
  export FAKE_IMAGES="bookfriend-platform-commerce-core:latest bookfriend-platform-mock-payment:latest"
  export FAKE_RUNNING_APPS="quota-gateway mock-payment commerce-core"
  export FAKE_VOLUMES="bookfriend-platform_uploads bookfriend-platform_archive"
  export FAKE_CURL_EXPECT_ORDER_OWNER_ID=4
  export FAKE_CURL_EXPECT_PAYMENT_OWNER_ID=4
  export FAKE_CURL_EXPECT_REFUND_OWNER_ID=4
  export FAKE_CURL_EXPECT_ADMIN_ID=1
  unset FAKE_RPO_MARKERS FAKE_RESTORED_MARKERS FAKE_FAIL_DUMP FAKE_FAIL_START FAKE_FAIL_TAR_NAME \
    FAKE_CURL_FAIL_PATH FAKE_MOCKPAY_RECON_STATUS FAKE_MOCKPAY_RECON_RUN_STATUS FAKE_MOCKPAY_RECON_NONE || true
}

output=""
rc=0
run_orchestrator() {
  set +e
  output="$(bash scripts/backup-dr-drill.sh "$@" 2>&1)"
  rc=$?
  set -e
}

markdown_report() {
  ls -1t "$TEST_TMP/reports"/backup-dr-drill-*.md 2>/dev/null | head -1
}
drill_report_file() {
  ls -1t "$TEST_TMP/reports"/restore-drill-*.report 2>/dev/null | head -1
}

# ---------- 1. 成功路径（quiesce=1 + mockpay recon run） ----------
reset_all
run_orchestrator --dataset-label test-small --quiesce --report-dir "$TEST_TMP/reports"
assert_eq 0 "$rc" "orchestrator exit (output: $output)"
assert_contains "$output" "backup+restore drill OK" "orchestrator success output"
md="$(markdown_report)"
assert_file "$md"
assert_contains "$(cat "$md")" "结果：PASS" "markdown PASS"
assert_contains "$(cat "$md")" "test-small" "markdown dataset"
assert_contains "$(cat "$md")" "RPO 上界" "markdown RPO"
assert_contains "$(cat "$md")" "RTO" "markdown RTO"
dr="$(drill_report_file)"
assert_file "$dr"
assert_kv_eq "$dr" drill_status OK "restore drill report OK"
assert_kv_eq "$dr" rpo_marker_pre present "pre marker in restored DB"
assert_kv_eq "$dr" rpo_marker_post_in_restore absent "post marker absent in restored DB"
assert_kv_eq "$dr" archive_manifest_verification ok "manifest verification"
assert_kv_eq "$dr" smoke_ok 1 "app smoke ok"
assert_kv_eq "$dr" recon_sql_ok 1 "recon sql ok"
backup_dir="$(find "$BOOKFRIEND_BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d -regextype posix-extended -regex '.*/[0-9]{8}-[0-9]{6}' | sort | tail -1)"
assert_file "$backup_dir/metadata.txt"
assert_kv_eq "$backup_dir/metadata.txt" consistency quiesced "backup quiesced"
assert_kv_eq "$backup_dir/metadata.txt" quiesce_restore_status restored "quiesce restored"
# 源库 marker 已清理
assert_eq "" "$(cat "$FAKE_DOCKER_STATE/rpo_markers" 2>/dev/null)" "source markers cleaned"
assert_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "rpo-insert " "pre/post markers inserted"
assert_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "rpo-delete " "markers deleted"
# 实测 TSV：表头 + 1 行
tsv="$TEST_TMP/reports/rpo-rto-measurements.tsv"
assert_file "$tsv"
assert_eq 2 "$(wc -l <"$tsv" | tr -d ' ')" "tsv header + one row"
row="$(tail -1 "$tsv")"
assert_eq "test-small" "$(printf '%s' "$row" | cut -f2)" "tsv dataset"
assert_eq "PASS" "$(printf '%s' "$row" | cut -f20)" "tsv result"
[[ "$(printf '%s' "$row" | cut -f15)" =~ ^[0-9]+$ ]] || fail "tsv rpo upper bound not uint"
[[ "$(printf '%s' "$row" | cut -f19)" =~ ^[0-9]+$ ]] || fail "tsv rto not uint"
assert_contains "$output" "measurements=" "measurements output"
# rto/rpo 数值合理性
rpo_row="$(printf '%s' "$row" | cut -f15)"
assert_kv_eq "$dr" rpo_upper_bound_seconds "$rpo_row" "tsv rpo matches drill report"
# 清理：隔离容器全部移除
assert_eq "" "$(cat "$FAKE_DOCKER_STATE/containers" 2>/dev/null)" "containers cleaned"
# 日志含备份与演练
assert_file "$BOOKFRIEND_BACKUP_DIR/logs/backup-dr-drill.log"

# ---------- 2. --keep-markers：源库 marker 保留 ----------
reset_all
run_orchestrator --dataset-label test-keep-markers --quiesce --keep-markers --report-dir "$TEST_TMP/reports"
assert_eq 0 "$rc" "keep-markers exit (output: $output)"
assert_eq 2 "$(wc -l <"$FAKE_DOCKER_STATE/rpo_markers" | tr -d ' ')" "markers kept (pre+post)"
assert_contains "$(cat "$(markdown_report)")" "结果：PASS" "keep-markers markdown PASS"
assert_eq 2 "$(wc -l <"$TEST_TMP/reports/rpo-rto-measurements.tsv" | tr -d ' ')" "tsv reset per report dir + row"

# ---------- 3. 备份失败：不进入 restore，marker 清理，失败报告 ----------
reset_all
export FAKE_FAIL_DUMP=1
before_backup_count="$(find "$BOOKFRIEND_BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d -regextype posix-extended -regex '.*/[0-9]{8}-[0-9]{6}' | wc -l | tr -d ' ')"
run_orchestrator --dataset-label test-bad-dump --quiesce --report-dir "$TEST_TMP/reports"
assert_eq 1 "$rc" "bad dump orchestrator exit"
assert_contains "$output" "backup failed stage=mysql-dump" "backup failure output"
md="$(markdown_report)"
assert_file "$md"
assert_contains "$(cat "$md")" "FAILED" "failure markdown"
assert_contains "$(cat "$md")" "失败阶段：backup" "failure markdown stage"
assert_eq "" "$(cat "$FAKE_DOCKER_STATE/rpo_markers" 2>/dev/null)" "markers cleaned after backup failure"
assert_eq "$before_backup_count" "$(find "$BOOKFRIEND_BACKUP_DIR" -mindepth 1 -maxdepth 1 -type d -regextype posix-extended -regex '.*/[0-9]{8}-[0-9]{6}' | wc -l | tr -d ' ')" "no backup from failed run"
unset FAKE_FAIL_DUMP

# ---------- 4. 恢复演练失败（manifest 缺失）：marker 清理 + 失败报告 ----------
reset_all
printf 'outbox/2026/12/a.jsonl.gz\t%s\noutbox/2026/12/missing.jsonl.gz\t%s\n' "$sha_a" "$sha_a" >"$fixtures/manifest.tsv"
run_orchestrator --dataset-label test-bad-manifest --quiesce --report-dir "$TEST_TMP/reports"
assert_eq 1 "$rc" "bad manifest orchestrator exit"
assert_contains "$output" "restore-drill.sh failed" "restore failure output"
md="$(markdown_report)"
assert_file "$md"
assert_contains "$(cat "$md")" "FAILED" "failure markdown 2"
assert_contains "$(cat "$md")" "失败阶段：restore-drill" "failure markdown 2 stage"
assert_eq "" "$(cat "$FAKE_DOCKER_STATE/rpo_markers" 2>/dev/null)" "markers cleaned after restore failure"
assert_eq "" "$(cat "$FAKE_DOCKER_STATE/containers" 2>/dev/null)" "containers cleaned after restore failure"
# 恢复 manifest fixture
printf 'outbox/2026/12/a.jsonl.gz\t%s\n' "$sha_a" >"$fixtures/manifest.tsv"

echo "test_backup_dr_drill PASS"
