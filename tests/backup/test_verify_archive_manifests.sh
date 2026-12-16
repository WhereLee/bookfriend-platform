#!/usr/bin/env bash
# verify-archive-manifests.sh：缺失/哈希不一致/非法路径必须失败；孤儿文件仅警告。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

work="$TEST_TMP/archive-case"
archive="$work/archive"
mkdir -p "$archive/outbox/2026/12" "$archive/business_orders/2026/12"
printf 'alpha\n' >"$archive/outbox/2026/12/a.jsonl.gz"
printf 'beta\n' >"$archive/business_orders/2026/12/b.jsonl.gz"
sha_a="$(sha256sum "$archive/outbox/2026/12/a.jsonl.gz" | awk '{print $1}')"
sha_b="$(sha256sum "$archive/business_orders/2026/12/b.jsonl.gz" | awk '{print $1}')"
manifest="$work/manifest.tsv"
printf 'outbox/2026/12/a.jsonl.gz\t%s\nbusiness_orders/2026/12/b.jsonl.gz\t%s\n' "$sha_a" "$sha_b" >"$manifest"

# 1) 全部匹配，无孤儿
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$archive" --manifest-tsv "$manifest")"
assert_contains "$out" "archive_manifest_total=2" "total"
assert_contains "$out" "archive_manifest_ok=2" "ok"
assert_contains "$out" "archive_manifest_missing=0" "missing"
assert_contains "$out" "archive_manifest_mismatch=0" "mismatch"
assert_contains "$out" "archive_orphan_files=0" "orphan"
assert_contains "$out" "archive_manifest_verification=ok" "verification ok"

# 2) 孤儿文件：警告不失败
mkdir -p "$archive/orphan"
printf 'orphan\n' >"$archive/orphan/orphan.jsonl.gz"
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$archive" --manifest-tsv "$manifest")"
assert_contains "$out" "archive_scan_files=3" "scan files"
assert_contains "$out" "archive_orphan_files=1" "orphan count"
assert_contains "$out" "archive_manifest_verification=ok-with-orphans" "ok-with-orphans"
assert_contains "$out" "archive_orphan_file=" "orphan listing"

# 3) 哈希不一致：失败
printf 'tampered\n' >"$archive/outbox/2026/12/a.jsonl.gz"
set +e
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$archive" --manifest-tsv "$manifest" 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "tampered exit"
assert_contains "$out" "archive_manifest_mismatch=1" "mismatch count"
assert_contains "$out" "archive_manifest_verification=failed" "verification failed"
assert_contains "$out" "archive_manifest_sha_mismatch_file=outbox/2026/12/a.jsonl.gz" "mismatch file"

# 4) 缺失文件：失败
printf 'alpha\n' >"$archive/outbox/2026/12/a.jsonl.gz"
rm -f "$archive/business_orders/2026/12/b.jsonl.gz"
set +e
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$archive" --manifest-tsv "$manifest" 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "missing exit"
assert_contains "$out" "archive_manifest_missing=1" "missing count"
assert_contains "$out" "archive_manifest_missing_file=business_orders/2026/12/b.jsonl.gz" "missing file"

# 5) 非法路径（路径穿越）：失败
bad_manifest="$work/bad-manifest.tsv"
printf '../etc/passwd\t%s\n' "$sha_a" >"$bad_manifest"
set +e
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$archive" --manifest-tsv "$bad_manifest" 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "invalid path exit"
assert_contains "$out" "archive_manifest_invalid_path=1" "invalid path count"

# 6) mysql 模式（fake docker 返回 fixture manifest）
printf 'outbox/2026/12/a.jsonl.gz\t%s\nbusiness_orders/2026/12/b.jsonl.gz\t%s\n' "$sha_a" "$sha_b" >"$FAKE_DOCKER_FIXTURES/manifest.tsv"
mkdir -p "$archive/business_orders/2026/12"
printf 'beta\n' >"$archive/business_orders/2026/12/b.jsonl.gz"
rm -rf "$archive/orphan"
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$archive" --mysql-container fake-mysql-container)"
assert_contains "$out" "archive_manifest_ok=2" "mysql mode ok"
assert_contains "$out" "archive_manifest_verification=ok" "mysql mode verification"

# 7) 空 manifest + 缺失 archive 目录：ok；有 manifest 但无 archive 目录：失败
empty_manifest="$work/empty.tsv"
: >"$empty_manifest"
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$work/does-not-exist" --manifest-tsv "$empty_manifest")"
assert_contains "$out" "archive_manifest_verification=ok" "empty archive ok"
set +e
out="$(bash scripts/verify-archive-manifests.sh --archive-dir "$work/does-not-exist" --manifest-tsv "$manifest" 2>&1)"
rc=$?
set -e
assert_eq 1 "$rc" "manifest without archive dir fails"
assert_contains "$out" "archive_manifest_missing=2" "all missing"

echo "test_verify_archive_manifests PASS"
