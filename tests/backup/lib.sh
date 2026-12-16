#!/usr/bin/env bash
# 备份/恢复演练脚本测试公共库（不依赖 Docker；用 fake-bin 里的 docker/curl/flock stub）。
set -u
TEST_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$TEST_DIR/../.." && pwd)"
TEST_TMP="$(mktemp -d "${TMPDIR:-/tmp}/bf-test.XXXXXX")"
cleanup_test_tmp() {
  rm -rf "$TEST_TMP" 2>/dev/null || true
}
trap cleanup_test_tmp EXIT

export PATH="$TEST_DIR/fake-bin:$PATH"
export FAKE_DOCKER_STATE="$TEST_TMP/docker-state"
export FAKE_DOCKER_FIXTURES="$TEST_TMP/fixtures"
export FAKE_DOCKER_LOG="$TEST_TMP/docker.log"
export FAKE_CURL_LOG="$TEST_TMP/curl.log"
mkdir -p "$FAKE_DOCKER_STATE" "$FAKE_DOCKER_FIXTURES"
: >"$FAKE_DOCKER_LOG"
: >"$FAKE_CURL_LOG"

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

assert_eq() {
  local expected="$1" actual="$2" msg="${3:-assert_eq}"
  if [[ "$expected" != "$actual" ]]; then
    fail "$msg: expected [$expected] actual [$actual]"
  fi
}

assert_contains() {
  local haystack="$1" needle="$2" msg="${3:-assert_contains}"
  if ! grep -qF -- "$needle" <<<"$haystack"; then
    fail "$msg: missing [$needle] in output"
  fi
}

assert_not_contains() {
  local haystack="$1" needle="$2" msg="${3:-assert_not_contains}"
  if grep -qF -- "$needle" <<<"$haystack"; then
    fail "$msg: unexpected [$needle] in output"
  fi
}

assert_file() {
  [[ -f "$1" ]] || fail "expected file to exist: $1"
}

assert_no_file() {
  [[ ! -e "$1" ]] || fail "expected path NOT to exist: $1"
}

assert_ok() {
  if ! "$@"; then
    fail "command failed (expected success): $*"
  fi
}

assert_fails() {
  if "$@"; then
    fail "command succeeded (expected failure): $*"
  fi
}

# 重置 fake docker 状态（用于同一测试文件内多个场景；下次调用 docker 时按当前 env 重新初始化）。
reset_fake_docker() {
  rm -rf "$FAKE_DOCKER_STATE"
  mkdir -p "$FAKE_DOCKER_STATE"
  : >"$FAKE_DOCKER_LOG"
  : >"$FAKE_CURL_LOG"
}

# 从 key=value 报告/元数据中取字段值。
kv_get() {
  local file="$1" key="$2"
  awk -F= -v k="$key" '$1 == k { sub(/^[^=]*=/, ""); print; exit }' "$file"
}

assert_kv_eq() {
  local file="$1" key="$2" expected="$3" msg="${4:-assert_kv_eq}"
  local actual
  actual="$(kv_get "$file" "$key")"
  if [[ "$actual" != "$expected" ]]; then
    fail "$msg: $key expected [$expected] actual [$actual] (file: $file)"
  fi
}

assert_kv_uint() {
  local file="$1" key="$2" msg="${3:-assert_kv_uint}"
  local actual
  actual="$(kv_get "$file" "$key")"
  if [[ ! "$actual" =~ ^[0-9]+$ ]]; then
    fail "$msg: $key expected unsigned int actual [$actual] (file: $file)"
  fi
}

# Prometheus textfile 指标取值（格式：metric value）。
prom_get() {
  local file="$1" metric="$2"
  awk -v m="$metric" '$1 == m { print $2; exit }' "$file" 2>/dev/null || true
}

assert_prom_eq() {
  local file="$1" metric="$2" expected="$3" msg="${4:-assert_prom_eq}"
  local actual
  actual="$(prom_get "$file" "$metric")"
  if [[ "$actual" != "$expected" ]]; then
    fail "$msg: $metric expected [$expected] actual [$actual] (file: $file)"
  fi
}

assert_prom_uint() {
  local file="$1" metric="$2" msg="${3:-assert_prom_uint}"
  local actual
  actual="$(prom_get "$file" "$metric")"
  if [[ ! "$actual" =~ ^[0-9]+$ ]]; then
    fail "$msg: $metric expected unsigned int actual [$actual] (file: $file)"
  fi
}
