#!/usr/bin/env bash
# 恢复演练应用级冒烟：针对隔离恢复的 commerce-core 实例（绝不指向生产）。
# 覆盖：readiness -> 注册/登录态 -> 目录/上传/订单/支付/退款/额度/钱包接口 ->
#       既有恢复数据（目录/订单/支付/退款，经演练实例自身 JWT secret 签发的临时 token 读取）->
#       管理端只读接口/归档 manifest/对账（可选触发 mockpay recon run）。
# 依赖：curl；不依赖 jq。输出 key=value 行；失败退出 1。
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage: restore-drill-app-smoke.sh --base-url <url> [--context-file <file>] [--run-mockpay-recon] [--timeout <seconds>]
env:
  BOOKFRIEND_DRILL_JWT_SECRET   演练实例的 JWT secret（仅用于隔离演练；不传则跳过既有数据 token 校验）
context file keys (key=value):
  admin_id/admin_username/admin_role/admin_token_version/admin_must_change
  book_id/book_owner_user_id/book_owner_username/book_owner_role/book_owner_token_version/book_owner_must_change
  order_id/order_owner_*  payment_no/payment_owner_*  refund_no/refund_owner_*
EOF
}

base_url=""
context_file=""
run_mockpay_recon=0
timeout=10
while [[ $# -gt 0 ]]; do
  case "$1" in
    --base-url) base_url="${2:-}"; shift 2 ;;
    --context-file) context_file="${2:-}"; shift 2 ;;
    --run-mockpay-recon) run_mockpay_recon=1; shift ;;
    --timeout) timeout="${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done
[[ -n "$base_url" ]] || { usage >&2; exit 2; }
base_url="${base_url%/}"

tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/bf-drill-smoke.XXXXXX")"
trap 'rm -rf "$tmp_dir"' EXIT
body_file="$tmp_dir/body"
err_file="$tmp_dir/err"
http_code="000"
jwt_secret="${BOOKFRIEND_DRILL_JWT_SECRET:-}"
declare -A ctx=()
if [[ -n "$context_file" && -f "$context_file" ]]; then
  while IFS='=' read -r key value; do
    [[ -z "${key:-}" ]] && continue
    ctx["$key"]="${value:-}"
  done <"$context_file"
fi
ctx_get() {
  printf '%s' "${ctx[$1]:-}"
}

snippet() {
  head -c 240 "$body_file" 2>/dev/null | tr '\n\r' '  '
}

fail() {
  local step="$1" detail="$2"
  echo "smoke_${step}=FAILED"
  echo "smoke_failed_step=${step}"
  echo "smoke_failed_detail=$(printf '%s' "$detail" | tr '\n\r' '  ' | head -c 400)"
  echo "smoke_ok=0"
  exit 1
}

http() {
  local method="$1" url="$2" token="$3"
  shift 3
  local -a args=(-sS --max-time "$timeout" -o "$body_file" -w '%{http_code}' -X "$method")
  if [[ -n "$token" ]]; then
    args+=(-H "Authorization: Bearer $token")
  fi
  http_code="$(curl "${args[@]}" "$@" "$url" 2>"$err_file")" || http_code="000"
  if [[ ! "$http_code" =~ ^[0-9]{3}$ ]]; then
    http_code="000"
  fi
}

expect_ok() {
  local step="$1" expected="$2" needle="${3:-}"
  if [[ "$http_code" != "$expected" ]]; then
    fail "$step" "http=$http_code expected=$expected body=$(snippet)"
  fi
  if [[ -n "$needle" ]] && ! grep -qF -- "$needle" "$body_file"; then
    fail "$step" "missing response fragment [$needle] body=$(snippet)"
  fi
  echo "smoke_${step}=ok"
}

mint_from_ctx() {
  local prefix="$1"
  local uid uname role ver must_change
  uid="$(ctx_get "${prefix}_user_id")"
  uname="$(ctx_get "${prefix}_username")"
  role="$(ctx_get "${prefix}_role")"
  ver="$(ctx_get "${prefix}_token_version")"
  must_change="$(ctx_get "${prefix}_must_change")"
  [[ -n "$uid" && -n "$uname" && -n "$role" && -n "$ver" && -n "$must_change" ]] || return 1
  bf_mint_jwt "$jwt_secret" "$uid" "$uname" "$role" "$must_change" "$ver"
}

# --- 1. readiness ---
http GET "$base_url/actuator/health/readiness" ""
expect_ok readiness 200 '"status":"UP"'

# --- 2. 新注册演练用户 + 用户侧核心接口 ---
drill_user="drill_$(date +%s)_$$"
drill_pass="DrillPass123"
http POST "$base_url/api/auth/register" "" \
  -H 'Content-Type: application/json' \
  -d "{\"username\":\"$drill_user\",\"password\":\"$drill_pass\",\"displayName\":\"restore-drill\"}"
expect_ok register 201 '"accessToken"'
user_token="$(sed -n 's/.*"accessToken"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$body_file" | head -1)"
[[ -n "$user_token" ]] || fail register "unable to extract accessToken"

http GET "$base_url/api/catalog/books" "$user_token"
expect_ok user_catalog_list 200 '['
http GET "$base_url/api/catalog/products" "$user_token"
expect_ok user_catalog_products 200 '['
http GET "$base_url/api/wallet" "$user_token"
expect_ok user_wallet 200 '"availableCredits"'
http GET "$base_url/api/usage?size=1" "$user_token"
expect_ok user_usage 200 '"items"'
http GET "$base_url/api/quota/unbilled" "$user_token"
expect_ok user_quota_unbilled 200 ''
http GET "$base_url/api/orders?size=1" "$user_token"
expect_ok user_orders 200 '"items"'
http GET "$base_url/api/payments?size=1" "$user_token"
expect_ok user_payments 200 '"items"'
http GET "$base_url/api/refunds" "$user_token"
expect_ok user_refunds 200 '['

# 上传一本演练书：验证 uploads 卷可写 + 目录写路径可用
printf 'restore drill upload %s\n' "$drill_user" >"$tmp_dir/drill-smoke.txt"
http POST "$base_url/api/catalog/books" "$user_token" \
  -F "file=@$tmp_dir/drill-smoke.txt;filename=drill-smoke.txt"
expect_ok user_upload_book 201 '"id"'
new_book_id="$(sed -n 's/.*"id":[[:space:]]*\([0-9][0-9]*\).*/\1/p' "$body_file" | head -1)"
[[ -n "$new_book_id" ]] || fail user_upload_book "unable to extract uploaded book id"
http GET "$base_url/api/catalog/books/$new_book_id" "$user_token"
expect_ok user_uploaded_book_get 200 "\"id\":$new_book_id"

# --- 3. 既有恢复数据（经演练实例 JWT secret 临时签发 token；仅隔离库）---
if [[ -z "$jwt_secret" ]]; then
  echo "smoke_existing_data=skipped:no-jwt-secret"
else
  book_id="$(ctx_get book_id)"
  if [[ -n "$book_id" ]]; then
    token="$(mint_from_ctx book_owner)" || fail existing_book "missing book_owner context"
    http GET "$base_url/api/catalog/books" "$token"
    expect_ok existing_book_list 200 "\"id\":$book_id"
    http GET "$base_url/api/catalog/books/$book_id" "$token"
    expect_ok existing_book_get 200 "\"id\":$book_id"
  else
    echo "smoke_existing_book=skipped:no-book-in-db"
  fi

  order_id="$(ctx_get order_id)"
  if [[ -n "$order_id" ]]; then
    token="$(mint_from_ctx order_owner)" || fail existing_order "missing order_owner context"
    http GET "$base_url/api/orders/$order_id" "$token"
    expect_ok existing_order_get 200 "\"id\":$order_id"
    http GET "$base_url/api/orders/$order_id/payments" "$token"
    expect_ok existing_order_payments 200 ''
  else
    echo "smoke_existing_order=skipped:no-order-in-db"
  fi

  payment_no="$(ctx_get payment_no)"
  if [[ -n "$payment_no" ]]; then
    token="$(mint_from_ctx payment_owner)" || fail existing_payment "missing payment_owner context"
    http GET "$base_url/api/payments/$payment_no" "$token"
    expect_ok existing_payment_get 200 "\"paymentNo\":\"$payment_no\""
  else
    echo "smoke_existing_payment=skipped:no-payment-in-db"
  fi

  refund_no="$(ctx_get refund_no)"
  if [[ -n "$refund_no" ]]; then
    token="$(mint_from_ctx refund_owner)" || fail existing_refund "missing refund_owner context"
    http GET "$base_url/api/refunds/$refund_no" "$token"
    expect_ok existing_refund_get 200 "\"refundNo\":\"$refund_no\""
  else
    echo "smoke_existing_refund=skipped:no-refund-in-db"
  fi
fi

# --- 4. 管理端只读校验（+ 可选 mockpay recon run）---
admin_id="$(ctx_get admin_id)"
if [[ -z "$jwt_secret" ]]; then
  echo "smoke_admin=skipped:no-jwt-secret"
elif [[ -z "$admin_id" ]]; then
  echo "smoke_admin=skipped:no-active-admin-in-db"
elif [[ "$(ctx_get admin_must_change)" == "1" ]]; then
  echo "smoke_admin=skipped:admin-must-change-password"
elif [[ "$(ctx_get admin_role)" != "ADMIN" ]]; then
  echo "smoke_admin=skipped:admin-role-not-ADMIN"
else
  admin_token="$(mint_from_ctx admin)" || fail admin "invalid admin context"
  http GET "$base_url/api/admin/ops/summary" "$admin_token"
  expect_ok admin_ops_summary 200 '"latestReconStatus"'
  http GET "$base_url/api/admin/archive/manifests?limit=5" "$admin_token"
  expect_ok admin_archive_manifests 200 ''
  order_id="$(ctx_get order_id)"
  if [[ -n "$order_id" ]]; then
    http GET "$base_url/api/admin/orders/$order_id" "$admin_token"
    expect_ok admin_order_get 200 "\"id\":$order_id"
  fi
  payment_no="$(ctx_get payment_no)"
  if [[ -n "$payment_no" ]]; then
    http GET "$base_url/api/admin/payments/$payment_no" "$admin_token"
    expect_ok admin_payment_get 200 "\"paymentNo\":\"$payment_no\""
  fi
  refund_no="$(ctx_get refund_no)"
  if [[ -n "$refund_no" ]]; then
    http GET "$base_url/api/admin/refunds/$refund_no" "$admin_token"
    expect_ok admin_refund_get 200 "\"refundNo\":\"$refund_no\""
  fi
  if [[ "$run_mockpay_recon" == "1" ]]; then
    http POST "$base_url/api/admin/payments/mockpay-recon/run" "$admin_token" \
      -H 'Content-Type: application/json' -d '{}'
    expect_ok mockpay_recon_run_http 200 '"status":"OK"'
    echo "smoke_mockpay_recon_run=OK"
  else
    echo "smoke_mockpay_recon_run=skipped"
  fi
  http GET "$base_url/api/admin/payments/mockpay-recon/latest" "$admin_token"
  if [[ "$http_code" == "404" ]]; then
    echo "smoke_mockpay_recon_latest=none"
  elif [[ "$http_code" == "200" ]]; then
    if grep -qF '"status":"MISMATCH"' "$body_file"; then
      fail mockpay_recon_latest "latest mockpay recon status is MISMATCH body=$(snippet)"
    fi
    echo "smoke_mockpay_recon_latest=ok"
  else
    fail mockpay_recon_latest "http=$http_code body=$(snippet)"
  fi
fi

echo "smoke_drill_user=$drill_user"
echo "smoke_ok=1"
