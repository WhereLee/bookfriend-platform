#!/usr/bin/env bash
# 备份/灾备脚本测试入口（不依赖 Docker；本机与 GitHub Actions ubuntu-latest 均可运行）。
# 用法：bash tests/backup/run.sh [test-file-pattern]
set -uo pipefail
TEST_DIR="$(cd "$(dirname "$0")" && pwd)"
REPO_ROOT="$(cd "$TEST_DIR/../.." && pwd)"
cd "$REPO_ROOT"
pattern="${1:-}"
pass=0
fail=0
failed_files=()
for test_file in "$TEST_DIR"/test_*.sh; do
  [[ -f "$test_file" ]] || continue
  name="$(basename "$test_file")"
  if [[ -n "$pattern" && "$name" != *"$pattern"* ]]; then
    continue
  fi
  echo "=== $name ==="
  if bash "$test_file"; then
    echo "--- PASS: $name"
    pass=$((pass + 1))
  else
    echo "--- FAIL: $name"
    fail=$((fail + 1))
    failed_files+=("$name")
  fi
done
echo
echo "backup/dr tests: passed=$pass failed=$fail"
if (( fail > 0 )); then
  printf 'failed: %s\n' "${failed_files[*]}"
  exit 1
fi
if (( pass == 0 )); then
  echo "no test files matched" >&2
  exit 1
fi
exit 0
