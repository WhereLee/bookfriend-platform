#!/usr/bin/env bash
# restore-drill-app-smoke.sh：用户/既有数据/管理端冒烟、JWT 声明校验、失败路径、跳过逻辑。
# 使用 fake curl，不依赖 Docker / 真实 HTTP 服务。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

ctx="$TEST_TMP/ctx.txt"
cat >"$ctx" <<'EOF'
book_id=7
book_owner_user_id=3
book_owner_username=alice
book_owner_role=USER
book_owner_token_version=0
book_owner_must_change=0
order_id=42
order_owner_user_id=4
order_owner_username=bob
order_owner_role=USER
order_owner_token_version=2
order_owner_must_change=0
payment_no=PAY-1001
payment_owner_user_id=4
payment_owner_username=bob
payment_owner_role=USER
payment_owner_token_version=2
payment_owner_must_change=0
refund_no=REF-2001
refund_owner_user_id=4
refund_owner_username=bob
refund_owner_role=USER
refund_owner_token_version=2
refund_owner_must_change=0
admin_id=1
admin_user_id=1
admin_username=rootadmin
admin_role=ADMIN
admin_token_version=0
admin_must_change=0
EOF

export FAKE_CURL_BOOK_ID=7
export FAKE_CURL_EXPECT_ORDER_OWNER_ID=4
export FAKE_CURL_EXPECT_PAYMENT_OWNER_ID=4
export FAKE_CURL_EXPECT_REFUND_OWNER_ID=4
export FAKE_CURL_EXPECT_ADMIN_ID=1
export BOOKFRIEND_DRILL_JWT_SECRET="drill-only-jwt-secret-0123456789abcdef"

run_smoke() {
  set +e
  smoke_out="$(bash scripts/restore-drill-app-smoke.sh "$@" 2>&1)"
  smoke_rc=$?
  set -e
}

# 1) happy path（含既有数据 + 管理端 + mockpay recon run）
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx" --run-mockpay-recon
assert_eq 0 "$smoke_rc" "smoke happy exit (output: $smoke_out)"
assert_contains "$smoke_out" "smoke_ok=1" "smoke ok"
for line in readiness register user_catalog_list user_upload_book user_uploaded_book_get \
  existing_book_get existing_order_get existing_order_payments existing_payment_get \
  existing_refund_get admin_ops_summary admin_archive_manifests admin_order_get \
  admin_payment_get admin_refund_get mockpay_recon_run_http mockpay_recon_latest; do
  assert_contains "$smoke_out" "smoke_${line}=ok" "smoke line $line"
done
assert_contains "$smoke_out" "smoke_mockpay_recon_run=OK" "recon run OK"
assert_contains "$(cat "$FAKE_CURL_LOG")" "GET /api/orders/42" "called order detail"
assert_contains "$(cat "$FAKE_CURL_LOG")" "POST /api/admin/payments/mockpay-recon/run" "called recon run"
assert_contains "$(cat "$FAKE_CURL_LOG")" "GET /api/admin/archive/manifests" "called admin manifests"
# 既有订单所有者 token 的 sub 被 fake curl 校验为 4（证明 mint 的 JWT claims 正确）
assert_contains "$(cat "$FAKE_CURL_LOG")" "GET /api/payments/PAY-1001" "called payment detail"

# 2) 不传 JWT secret：既有数据/管理端跳过，用户路径仍通过
unset BOOKFRIEND_DRILL_JWT_SECRET || true
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx"
assert_eq 0 "$smoke_rc" "smoke no-secret exit (output: $smoke_out)"
assert_contains "$smoke_out" "smoke_existing_data=skipped:no-jwt-secret" "existing skipped"
assert_contains "$smoke_out" "smoke_admin=skipped:no-jwt-secret" "admin skipped"
assert_contains "$smoke_out" "smoke_ok=1" "smoke no-secret ok"
export BOOKFRIEND_DRILL_JWT_SECRET="drill-only-jwt-secret-0123456789abcdef"

# 3) 订单所有者不匹配：JWT sub 校验失败 -> smoke 失败
export FAKE_CURL_EXPECT_ORDER_OWNER_ID=99
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx"
export FAKE_CURL_EXPECT_ORDER_OWNER_ID=4
assert_eq 1 "$smoke_rc" "owner mismatch exit"
assert_contains "$smoke_out" "smoke_existing_order_get=FAILED" "owner mismatch step"
assert_contains "$smoke_out" "smoke_ok=0" "owner mismatch smoke_ok=0"

# 4) 管理员不匹配 -> admin 403 -> 失败
export FAKE_CURL_EXPECT_ADMIN_ID=99
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx"
export FAKE_CURL_EXPECT_ADMIN_ID=1
assert_eq 1 "$smoke_rc" "admin mismatch exit"
assert_contains "$smoke_out" "smoke_admin_ops_summary=FAILED" "admin mismatch step"

# 5) 注册失败 -> 失败
export FAKE_CURL_FAIL_PATH=/api/auth/register
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx"
unset FAKE_CURL_FAIL_PATH
assert_eq 1 "$smoke_rc" "register failure exit"
assert_contains "$smoke_out" "smoke_failed_step=register" "register failed step"
assert_contains "$smoke_out" "smoke_ok=0" "register smoke_ok=0"

# 6) mockpay recon latest = MISMATCH 且未触发 run -> 失败
export FAKE_MOCKPAY_RECON_STATUS=MISMATCH
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx"
unset FAKE_MOCKPAY_RECON_STATUS
assert_eq 1 "$smoke_rc" "recon latest mismatch exit"
assert_contains "$smoke_out" "smoke_failed_step=mockpay_recon_latest" "recon latest step"

# 7) recon run 返回 MISMATCH -> 失败
export FAKE_MOCKPAY_RECON_RUN_STATUS=MISMATCH
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx" --run-mockpay-recon
unset FAKE_MOCKPAY_RECON_RUN_STATUS
assert_eq 1 "$smoke_rc" "recon run mismatch exit"
assert_contains "$smoke_out" "smoke_mockpay_recon_run_http=FAILED" "recon run step"

# 8) admin must_change_password=1 -> admin 跳过，整体通过
ctx2="$TEST_TMP/ctx-admin-must.txt"
sed 's/^admin_must_change=0$/admin_must_change=1/' "$ctx" >"$ctx2"
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx2"
assert_eq 0 "$smoke_rc" "admin must-change exit (output: $smoke_out)"
assert_contains "$smoke_out" "smoke_admin=skipped:admin-must-change-password" "admin must-change skipped"
assert_contains "$smoke_out" "smoke_ok=1" "admin must-change ok"

# 9) admin 角色非 ADMIN -> 跳过
ctx3="$TEST_TMP/ctx-admin-support.txt"
sed 's/^admin_role=ADMIN$/admin_role=SUPPORT/' "$ctx" >"$ctx3"
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx3"
assert_eq 0 "$smoke_rc" "admin non-admin exit (output: $smoke_out)"
assert_contains "$smoke_out" "smoke_admin=skipped:admin-role-not-ADMIN" "admin role skipped"

# 10) 空 context：只做用户路径，既有数据跳过，通过
empty_ctx="$TEST_TMP/ctx-empty.txt"
: >"$empty_ctx"
run_smoke --base-url http://127.0.0.1:18099 --context-file "$empty_ctx"
assert_eq 0 "$smoke_rc" "empty context exit (output: $smoke_out)"
assert_contains "$smoke_out" "smoke_existing_book=skipped:no-book-in-db" "empty book skipped"
assert_contains "$smoke_out" "smoke_existing_order=skipped:no-order-in-db" "empty order skipped"
assert_contains "$smoke_out" "smoke_admin=skipped:no-active-admin-in-db" "empty admin skipped"
assert_contains "$smoke_out" "smoke_ok=1" "empty context ok"

# 11) mockpay recon latest 404（暂无报告）允许通过
export FAKE_MOCKPAY_RECON_NONE=1
run_smoke --base-url http://127.0.0.1:18099 --context-file "$ctx"
unset FAKE_MOCKPAY_RECON_NONE
assert_eq 0 "$smoke_rc" "latest 404 exit (output: $smoke_out)"
assert_contains "$smoke_out" "smoke_mockpay_recon_latest=none" "latest none"

echo "test_app_smoke PASS"
