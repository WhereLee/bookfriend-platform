#!/usr/bin/env bash
# 测试用 fake curl：模拟恢复演练 smoke 会访问的 commerce-core 接口，并验证演练实例签发的 JWT claims。
set -u
log_file="${FAKE_CURL_LOG:-}"
method="GET"
url=""
out_file=""
write_out=""
token=""
fail_mode=0
body_data=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    -sS|-s|-S|-f|-fsS|-sSf|-sSfL)
      case "$1" in *f*) fail_mode=1 ;; esac
      shift
      ;;
    --max-time|--connect-timeout|-m)
      shift 2
      ;;
    -o|--output)
      out_file="${2:-}"
      shift 2
      ;;
    -w|--write-out)
      write_out="${2:-}"
      shift 2
      ;;
    -X|--request)
      method="${2:-GET}"
      shift 2
      ;;
    -H|--header)
      header="${2:-}"
      case "$header" in
        "Authorization: Bearer "*) token="${header#Authorization: Bearer }" ;;
      esac
      shift 2
      ;;
    -d|--data|--data-raw|-F|--form)
      body_data="${2:-}"
      shift 2
      ;;
    -L|-k|--location)
      shift
      ;;
    --)
      shift
      while [[ $# -gt 0 ]]; do
        url="$1"
        shift
      done
      ;;
    -*)
      shift
      ;;
    *)
      url="$1"
      shift
      ;;
  esac
done

rest="${url#*://}"
path="/${rest#*/}"
path="${path%%\?*}"
if [[ -n "$log_file" ]]; then
  printf '%s %s\n' "$method" "$path" >>"$log_file"
fi

b64url_decode() {
  local s="$1"
  s="${s//-/+}"
  s="${s//_//}"
  while (( ${#s} % 4 != 0 )); do
    s="${s}="
  done
  printf '%s' "$s" | base64 -d 2>/dev/null || true
}

jwt_payload() {
  local t="$1" p
  p="${t#*.}"
  p="${p%%.*}"
  b64url_decode "$p"
}

jwt_sub() {
  jwt_payload "$1" | sed -n 's/.*"sub":"\([^"]*\)".*/\1/p' | head -1
}

jwt_has_role() {
  local payload roles
  payload="$(jwt_payload "$1")"
  roles="$(printf '%s' "$payload" | sed -n 's/.*"roles":\[\([^]]*\)\].*/\1/p')"
  [[ ",$roles," == *"\"$2\","* ]]
}

resp_code=404
resp_body='{}'

if [[ -n "${FAKE_CURL_FAIL_PATH:-}" && "$path" == "$FAKE_CURL_FAIL_PATH" ]]; then
  if (( fail_mode == 1 )); then
    exit 22
  fi
  resp_code=500
  resp_body='{"error":"injected"}'
elif [[ "$path" == "/actuator/health/readiness" ]]; then
  resp_code=200
  resp_body='{"status":"UP"}'
elif [[ "$path" == "/api/auth/register" && "$method" == "POST" ]]; then
  resp_code=201
  resp_body='{"accessToken":"eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJkcmlsbCIsInJvbGVzIjpbIlVTRVIiXX0.fake","refreshToken":"refresh-token","tokenType":"Bearer","expiresInSeconds":900,"user":{"id":1,"username":"drill","displayName":"restore-drill","role":"USER","mustChangePassword":false}}'
elif [[ "$path" == "/api/catalog/books" && "$method" == "POST" ]]; then
  if [[ -z "$token" ]]; then
    resp_code=401
    resp_body='{"code":"UNAUTHORIZED"}'
  else
    resp_code=201
    resp_body='{"id":999,"title":"drill-smoke","status":"READY","createdAt":"2026-01-01T00:00:00"}'
  fi
elif [[ "$path" =~ ^/api/catalog/books/([0-9]+)$ ]]; then
  book_id="${BASH_REMATCH[1]}"
  resp_code=200
  resp_body="{\"id\":${book_id},\"title\":\"book\",\"status\":\"READY\",\"createdAt\":\"2026-01-01T00:00:00\"}"
elif [[ "$path" == "/api/catalog/books" ]]; then
  resp_code=200
  resp_body="[{\"id\":${FAKE_CURL_BOOK_ID:-7},\"title\":\"book\",\"status\":\"READY\",\"createdAt\":\"2026-01-01T00:00:00\"}]"
elif [[ "$path" == "/api/catalog/products" || "$path" =~ ^/api/catalog/products/[0-9]+$ ]]; then
  resp_code=200
  resp_body='[]'
elif [[ "$path" == "/api/wallet" ]]; then
  resp_code=200
  resp_body='{"availableCredits":0,"frozenCredits":0,"lots":[]}'
elif [[ "$path" == "/api/usage" ]]; then
  resp_code=200
  resp_body='{"items":[],"page":0,"size":1,"total":0,"totalPages":0,"hasNext":false,"summary":{"totalReservedCredits":0,"totalActualCredits":0,"totalUnbilledCredits":0}}'
elif [[ "$path" == "/api/quota/unbilled" ]]; then
  resp_code=200
  resp_body='{"totalUnbilledCredits":0}'
elif [[ "$path" == "/api/orders" && "$method" == "GET" ]]; then
  resp_code=200
  resp_body='{"items":[],"page":0,"size":1,"total":0,"totalPages":0,"hasNext":false}'
elif [[ "$path" == "/api/payments" && "$method" == "GET" ]]; then
  resp_code=200
  resp_body='{"items":[],"page":0,"size":1,"total":0,"totalPages":0,"hasNext":false}'
elif [[ "$path" == "/api/refunds" && "$method" == "GET" ]]; then
  resp_code=200
  resp_body='[]'
elif [[ "$path" =~ ^/api/orders/([0-9]+)$ ]]; then
  order_id="${BASH_REMATCH[1]}"
  got_sub="$(jwt_sub "$token")"
  if [[ -z "$token" || ( -n "${FAKE_CURL_EXPECT_ORDER_OWNER_ID:-}" && "$got_sub" != "$FAKE_CURL_EXPECT_ORDER_OWNER_ID" ) ]]; then
    resp_code=403
    resp_body="{\"code\":\"FORBIDDEN\",\"sub\":\"${got_sub}\"}"
  else
    resp_code=200
    resp_body="{\"id\":${order_id},\"orderNo\":\"ORD-DRILL\",\"status\":\"FULFILLED\"}"
  fi
elif [[ "$path" =~ ^/api/orders/([0-9]+)/payments$ ]]; then
  got_sub="$(jwt_sub "$token")"
  if [[ -z "$token" || ( -n "${FAKE_CURL_EXPECT_ORDER_OWNER_ID:-}" && "$got_sub" != "$FAKE_CURL_EXPECT_ORDER_OWNER_ID" ) ]]; then
    resp_code=403
    resp_body='{"code":"FORBIDDEN"}'
  else
    resp_code=200
    resp_body='[]'
  fi
elif [[ "$path" =~ ^/api/payments/([^/]+)$ ]]; then
  payment_no="${BASH_REMATCH[1]}"
  got_sub="$(jwt_sub "$token")"
  if [[ -z "$token" || ( -n "${FAKE_CURL_EXPECT_PAYMENT_OWNER_ID:-}" && "$got_sub" != "$FAKE_CURL_EXPECT_PAYMENT_OWNER_ID" ) ]]; then
    resp_code=403
    resp_body='{"code":"FORBIDDEN"}'
  else
    resp_code=200
    resp_body="{\"paymentNo\":\"${payment_no}\",\"status\":\"SUCCEEDED\"}"
  fi
elif [[ "$path" =~ ^/api/refunds/([^/]+)$ ]]; then
  refund_no="${BASH_REMATCH[1]}"
  got_sub="$(jwt_sub "$token")"
  if [[ -z "$token" || ( -n "${FAKE_CURL_EXPECT_REFUND_OWNER_ID:-}" && "$got_sub" != "$FAKE_CURL_EXPECT_REFUND_OWNER_ID" ) ]]; then
    resp_code=403
    resp_body='{"code":"FORBIDDEN"}'
  else
    resp_code=200
    resp_body="{\"refundNo\":\"${refund_no}\",\"status\":\"SUCCEEDED\"}"
  fi
elif [[ "$path" == /api/admin/* ]]; then
  got_sub="$(jwt_sub "$token")"
  if [[ -z "$token" ]] || ! jwt_has_role "$token" ADMIN || { [[ -n "${FAKE_CURL_EXPECT_ADMIN_ID:-}" ]] && [[ "$got_sub" != "$FAKE_CURL_EXPECT_ADMIN_ID" ]]; }; then
    resp_code=403
    resp_body="{\"code\":\"FORBIDDEN\",\"sub\":\"${got_sub}\"}"
  elif [[ "$path" == "/api/admin/ops/summary" ]]; then
    resp_code=200
    resp_body='{"outboxNew":0,"outboxDead":0,"consumedEvents":0,"latestReconStatus":"OK"}'
  elif [[ "$path" == "/api/admin/archive/manifests" ]]; then
    resp_code=200
    resp_body='[]'
  elif [[ "$path" == "/api/admin/payments/mockpay-recon/latest" ]]; then
    if [[ "${FAKE_MOCKPAY_RECON_NONE:-0}" == "1" ]]; then
      resp_code=404
      resp_body='{"code":"NOT_FOUND"}'
    else
      resp_code=200
      resp_body="{\"id\":1,\"status\":\"${FAKE_MOCKPAY_RECON_STATUS:-OK}\"}"
    fi
  elif [[ "$path" == "/api/admin/payments/mockpay-recon/run" && "$method" == "POST" ]]; then
    resp_code=200
    resp_body="{\"id\":2,\"status\":\"${FAKE_MOCKPAY_RECON_RUN_STATUS:-OK}\"}"
  elif [[ "$path" =~ ^/api/admin/orders/([0-9]+)$ ]]; then
    resp_code=200
    resp_body="{\"id\":${BASH_REMATCH[1]},\"orderNo\":\"ORD-DRILL\"}"
  elif [[ "$path" =~ ^/api/admin/payments/([^/]+)$ ]]; then
    resp_code=200
    resp_body="{\"paymentNo\":\"${BASH_REMATCH[1]}\"}"
  elif [[ "$path" =~ ^/api/admin/refunds/([^/]+)$ ]]; then
    resp_code=200
    resp_body="{\"refundNo\":\"${BASH_REMATCH[1]}\"}"
  fi
fi

if [[ -n "$out_file" ]]; then
  printf '%s' "$resp_body" >"$out_file"
fi
if [[ "$write_out" == "%{http_code}" ]]; then
  printf '%s' "$resp_code"
elif [[ -z "$out_file" && -z "$write_out" ]]; then
  printf '%s' "$resp_body"
fi
exit 0
