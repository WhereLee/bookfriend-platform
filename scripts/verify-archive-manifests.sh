#!/usr/bin/env bash
# 归档卷与 DB common_archive_manifests 全量一致性校验：
#   - manifest 引用的文件缺失 / SHA-256 不一致 / 非法路径 -> 失败（退出 1）；
#   - 归档卷中存在但不在 manifest 的文件（孤儿文件）-> 警告，不失败；
# 输出 key=value 行，供 restore-drill 写入演练报告。
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage: verify-archive-manifests.sh --archive-dir <dir> [--manifest-tsv <file> | --mysql-container <name> | --compose-project <project>]
  --archive-dir        恢复/解包后的 archive 卷目录（不存在按空目录处理）
  --manifest-tsv       TSV 文件，每行 "file_path<TAB>sha256"
  --mysql-container    从临时 MySQL 容器查询 common_archive_manifests
  --compose-project    从 compose 的 mysql 服务查询（只读）
  --orphan-limit       报告中最多列出的孤儿文件数（默认 200）
EOF
}

archive_dir=""
manifest_tsv=""
mysql_container=""
compose_project=""
orphan_limit=200

while [[ $# -gt 0 ]]; do
  case "$1" in
    --archive-dir) archive_dir="${2:-}"; shift 2 ;;
    --manifest-tsv) manifest_tsv="${2:-}"; shift 2 ;;
    --mysql-container) mysql_container="${2:-}"; shift 2 ;;
    --compose-project) compose_project="${2:-}"; shift 2 ;;
    --orphan-limit) orphan_limit="${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

[[ -n "$archive_dir" ]] || {
  usage >&2
  exit 2
}
[[ -n "$manifest_tsv" || -n "$mysql_container" || -n "$compose_project" ]] || {
  echo "one of --manifest-tsv / --mysql-container / --compose-project is required" >&2
  exit 2
}
if [[ -n "$manifest_tsv" && ! -f "$manifest_tsv" ]]; then
  echo "manifest tsv not found: $manifest_tsv" >&2
  exit 2
fi

tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/bf-archive-verify.XXXXXX")"
trap 'rm -rf "$tmp_dir"' EXIT
manifest_file="$tmp_dir/manifest.tsv"

if [[ -n "$manifest_tsv" ]]; then
  cp "$manifest_tsv" "$manifest_file"
elif [[ -n "$mysql_container" ]]; then
  bf_container_mysql_query "$mysql_container" \
    "SELECT file_path, sha256 FROM common_archive_manifests ORDER BY id;" >"$manifest_file"
else
  bf_compose_mysql_query "$compose_project" \
    "SELECT file_path, sha256 FROM common_archive_manifests ORDER BY id;" >"$manifest_file"
fi

declare -A manifest_paths=()
manifest_total=0
manifest_ok=0
manifest_missing=0
manifest_mismatch=0
manifest_invalid=0
declare -a missing_list=()
declare -a mismatch_list=()
declare -a invalid_list=()

while IFS=$'\t' read -r mpath msha; do
  [[ -z "${mpath:-}" ]] && continue
  manifest_total=$((manifest_total + 1))
  if [[ "$mpath" == /* || "$mpath" == *".."* || "$mpath" == *"\\"* || ! "$msha" =~ ^[0-9a-f]{64}$ ]]; then
    manifest_invalid=$((manifest_invalid + 1))
    invalid_list+=("$mpath")
    continue
  fi
  manifest_paths["$mpath"]=1
  local_file="$archive_dir/$mpath"
  if [[ ! -f "$local_file" ]]; then
    manifest_missing=$((manifest_missing + 1))
    missing_list+=("$mpath")
    continue
  fi
  actual="$(bf_sha256_file "$local_file")"
  if [[ "$actual" == "$msha" ]]; then
    manifest_ok=$((manifest_ok + 1))
  else
    manifest_mismatch=$((manifest_mismatch + 1))
    mismatch_list+=("$mpath")
  fi
done <"$manifest_file"

scan_files=0
orphan_count=0
declare -a orphan_list=()
orphan_truncated=0
if [[ -d "$archive_dir" ]]; then
  while IFS= read -r abs; do
    [[ -z "$abs" ]] && continue
    scan_files=$((scan_files + 1))
    rel="${abs#"$archive_dir"/}"
    if [[ -z "${manifest_paths[$rel]:-}" ]]; then
      orphan_count=$((orphan_count + 1))
      if [[ ${#orphan_list[@]} -lt $orphan_limit ]]; then
        orphan_list+=("$rel")
      else
        orphan_truncated=1
      fi
    fi
  done < <(find "$archive_dir" -type f -print | LC_ALL=C sort)
fi

echo "archive_manifest_total=$manifest_total"
echo "archive_manifest_ok=$manifest_ok"
echo "archive_manifest_missing=$manifest_missing"
echo "archive_manifest_mismatch=$manifest_mismatch"
echo "archive_manifest_invalid_path=$manifest_invalid"
echo "archive_scan_files=$scan_files"
echo "archive_orphan_files=$orphan_count"
echo "archive_orphan_limit=$orphan_limit"
if [[ "$orphan_truncated" == "1" ]]; then
  echo "archive_orphan_truncated=1"
fi
for p in "${missing_list[@]}"; do
  echo "archive_manifest_missing_file=$p"
done
for p in "${mismatch_list[@]}"; do
  echo "archive_manifest_sha_mismatch_file=$p"
done
for p in "${invalid_list[@]}"; do
  echo "archive_manifest_invalid_file=$p"
done
for p in "${orphan_list[@]}"; do
  echo "archive_orphan_file=$p"
done

if (( manifest_missing + manifest_mismatch + manifest_invalid > 0 )); then
  echo "archive_manifest_verification=failed"
  exit 1
fi
if (( orphan_count > 0 )); then
  echo "archive_manifest_verification=ok-with-orphans"
else
  echo "archive_manifest_verification=ok"
fi
