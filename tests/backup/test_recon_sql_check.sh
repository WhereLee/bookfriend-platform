#!/usr/bin/env bash
# recon-sql-check.sh：全部一致通过、任一不一致失败、检查项数量不符失败、容器模式读取 TSV。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

checks=(tokenEntriesBalanced payEntriesBalanced userCreditLiability userFrozenLiability
  creditLotConsistency salesPayable settledReservationUsage tokenTxnsBalanced payTxnsBalanced
  unscopedLedgerTransactions usageUserScoped refundClawConsistency userCreditLedgerConsistency
  userFrozenLedgerConsistency userCreditLotConsistency creditLotStatusConsistency
  orderPaymentLedgerConsistency usageDetailConsistency usagePriceConsistency
  unbilledWriteOffConsistency reservationUsagePricingConsistency duplicateReservationUsage
  expiredUnreportedReservations)
assert_eq 23 "${#checks[@]}" "recon check count"

ok_tsv="$TEST_TMP/recon-ok.tsv"
: >"$ok_tsv"
for name in "${checks[@]}"; do
  printf '%s\t0\t0\n' "$name" >>"$ok_tsv"
done

out="$(bash scripts/recon-sql-check.sh --input "$ok_tsv")"
assert_contains "$out" "recon_sql_expected_checks=23" "expected checks"
assert_contains "$out" "recon_sql_checks=23" "checks"
assert_contains "$out" "recon_sql_passed=23" "passed"
assert_contains "$out" "recon_sql_failed=0" "failed"
assert_contains "$out" "recon_sql_ok=1" "ok=1"
assert_contains "$out" "recon_sql_userCreditLiability=ok" "per check line"

# 任一不一致
bad_tsv="$TEST_TMP/recon-bad.tsv"
sed 's/^salesPayable\t0\t0$/salesPayable\t5\t0/' "$ok_tsv" >"$bad_tsv"
set +e
out="$(bash scripts/recon-sql-check.sh --input "$bad_tsv" 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "mismatch exit"
assert_contains "$out" "recon_sql_failed=1" "failed count"
assert_contains "$out" "recon_sql_salesPayable=MISMATCH:actual=5:expected=0" "mismatch detail"
assert_contains "$out" "recon_sql_ok=0" "ok=0"

# 漏项（少一行）必须失败
short_tsv="$TEST_TMP/recon-short.tsv"
head -n 22 "$ok_tsv" >"$short_tsv"
set +e
out="$(bash scripts/recon-sql-check.sh --input "$short_tsv" 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "short exit"
assert_contains "$out" "recon_sql_checks=22" "short count"
assert_contains "$out" "recon_sql_ok=0" "short ok=0"
assert_contains "$out" "expected_checks_mismatch" "short error"

# 非数字 actual 必须失败
nonnum="$TEST_TMP/recon-nonnum.tsv"
sed 's/^salesPayable\t0\t0$/salesPayable\tNULL\t0/' "$ok_tsv" >"$nonnum"
set +e
out="$(bash scripts/recon-sql-check.sh --input "$nonnum" 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "non-numeric exit"
assert_contains "$out" "recon_sql_salesPayable=MISMATCH" "non-numeric mismatch"

# 容器模式：fake docker 读取 stdin 的 recon SQL 并返回 fixture
cp "$ok_tsv" "$FAKE_DOCKER_FIXTURES/recon.tsv"
out="$(bash scripts/recon-sql-check.sh --container fake-mysql)"
assert_contains "$out" "recon_sql_ok=1" "container mode ok"
assert_contains "$(cat "$FAKE_DOCKER_STATE/events.log")" "recon-sql" "fake docker saw recon sql"

# 容器模式返回不一致 fixture 必须失败
cp "$bad_tsv" "$FAKE_DOCKER_FIXTURES/recon.tsv"
set +e
out="$(bash scripts/recon-sql-check.sh --container fake-mysql 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "container mismatch exit"
assert_contains "$out" "recon_sql_salesPayable=MISMATCH:actual=5:expected=0" "container mismatch detail"

echo "test_recon_sql_check PASS"
