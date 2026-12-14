#!/usr/bin/env bash
set -euo pipefail
base="${1:-http://127.0.0.1:8080}"
user="smoke$(date +%s)"
body="{\"username\":\"$user\",\"password\":\"Password123\",\"displayName\":\"smoke\"}"

token=$(curl -fsS -X POST "$base/api/auth/register" \
  -H 'Content-Type: application/json' -d "$body" \
  | jq -r '.accessToken')

tmp=$(mktemp)
trap 'rm -f "$tmp"' EXIT
printf '第一章\n内容\n' > "$tmp"
book=$(curl -fsS -F "file=@$tmp;filename=smoke.txt" \
  -H "Authorization: Bearer $token" "$base/commerce/catalog/books")
echo "book=$book"

curl -fsS -H "Authorization: Bearer $token" "$base/commerce/catalog/books" \
  | jq -e 'length > 0' > /dev/null

anonymous=$(curl -s -o /dev/null -w '%{http_code}' "$base/api/harness/ping")
upstream=$(curl -s -o /dev/null -w '%{http_code}' \
  -H "Authorization: Bearer $token" "$base/api/harness/ping")
echo "anonymous=$anonymous upstream-unavailable=$upstream"
test "$anonymous" = "401"
test "$upstream" = "${EXPECT_UPSTREAM:-502}"
echo "compose smoke OK"
