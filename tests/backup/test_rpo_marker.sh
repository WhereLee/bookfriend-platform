#!/usr/bin/env bash
# rpo-marker.sh：写入 pre/post marker、校验存在/不存在、清理、参数校验；走 fake docker compose 路径。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

pre="$(bash scripts/rpo-marker.sh write --phase pre --label unit-test --compose-project bookfriend-platform 2>>"$TEST_TMP/stderr.log")"
pre="$(printf '%s' "$pre" | tr -d '\r\n')"
[[ "$pre" =~ ^[0-9a-f]{32}$ ]] || fail "unexpected pre token: $pre"

out="$(bash scripts/rpo-marker.sh verify --pre "$pre" --compose-project bookfriend-platform)"
assert_contains "$out" "rpo_marker_pre=present" "pre present"
assert_contains "$out" "rpo_marker_verify=ok" "verify ok"

post="$(bash scripts/rpo-marker.sh write --phase post --label unit-test --compose-project bookfriend-platform 2>>"$TEST_TMP/stderr.log")"
post="$(printf '%s' "$post" | tr -d '\r\n')"
[[ "$post" =~ ^[0-9a-f]{32}$ ]] || fail "unexpected post token: $post"
[[ "$post" != "$pre" ]] || fail "post token must differ from pre"

out="$(bash scripts/rpo-marker.sh verify --pre "$pre" --post "$post" --compose-project bookfriend-platform)"
assert_contains "$out" "rpo_marker_pre=present" "pre present 2"
assert_contains "$out" "rpo_marker_post=present" "post present"
assert_contains "$out" "rpo_marker_verify=ok" "verify both ok"

# 期望 post 不存在应失败（模拟恢复库中不存在 post 的校验语义）
set +e
out="$(bash scripts/rpo-marker.sh verify --post "$post" --expect-post absent --compose-project bookfriend-platform 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "expect-post-absent should fail when present"
assert_contains "$out" "rpo_marker_post=present" "post state present"
assert_contains "$out" "rpo_marker_verify=failed" "verify failed"

# 清理后两个都不存在
out="$(bash scripts/rpo-marker.sh cleanup --token "$pre" --token "$post" --compose-project bookfriend-platform 2>>"$TEST_TMP/stderr.log")"
assert_contains "$out" "rpo_marker_cleanup=ok" "cleanup ok"
out="$(bash scripts/rpo-marker.sh verify --pre "$pre" --post "$post" --expect-pre absent --expect-post absent --compose-project bookfriend-platform)"
assert_contains "$out" "rpo_marker_pre=absent" "pre absent"
assert_contains "$out" "rpo_marker_post=absent" "post absent"
assert_contains "$out" "rpo_marker_verify=ok" "verify absent ok"

# 未知 token 期望存在 -> 失败
set +e
out="$(bash scripts/rpo-marker.sh verify --pre "deadbeefdeadbeefdeadbeefdeadbeef" --compose-project bookfriend-platform 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "missing pre fails"
assert_contains "$out" "rpo_marker_pre=absent" "pre absent state"

# 参数校验
set +e
bash scripts/rpo-marker.sh write --phase nope --compose-project bookfriend-platform >/dev/null 2>&1
rc1=$?
bash scripts/rpo-marker.sh write --label 'bad label' --compose-project bookfriend-platform >/dev/null 2>&1
rc2=$?
bash scripts/rpo-marker.sh cleanup --token 'x' --compose-project bookfriend-platform >/dev/null 2>&1
rc3=$?
set -e
assert_eq 1 "$rc1" "invalid phase"
assert_eq 1 "$rc2" "invalid label"
assert_eq 1 "$rc3" "invalid cleanup token"

echo "test_rpo_marker PASS"
