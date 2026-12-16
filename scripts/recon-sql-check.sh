#!/usr/bin/env bash
# 只读执行 scripts/recon-checks.sql（与 ReconService 的 23 项检查对应），全部 actual==expected 才通过。
# 用法：
#   recon-sql-check.sh --container <mysql-container>
#   recon-sql-check.sh --compose-project <project>
#   recon-sql-check.sh --input <tsv-fixture>        # 本地/CI 无 Docker 时测试解析与判定
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage: recon-sql-check.sh (--container <name> | --compose-project <project> | --input <tsv>)
  --expected-checks N   期望检查项数量（默认 23，防止 SQL 漏项被误判通过）
EOF
}

mode=""
target=""
input_file=""
expected_checks=23
while [[ $# -gt 0 ]]; do
  case "$1" in
    --container) mode="container"; target="${2:-}"; shift 2 ;;
    --compose-project) mode="compose"; target="${2:-}"; shift 2 ;;
    --input) mode="input"; input_file="${2:-}"; shift 2 ;;
    --expected-checks) expected_checks="${2:-}"; shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done
if [[ -z "$mode" ]] || { [[ "$mode" == "input" ]] && [[ -z "$input_file" ]]; } || { [[ "$mode" != "input" ]] && [[ -z "$target" ]]; }; then
  usage >&2
  exit 2
fi
if ! bf_is_uint "$expected_checks" || (( expected_checks < 1 )); then
  echo "--expected-checks must be a positive integer" >&2
  exit 2
fi

tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/bf-recon-check.XXXXXX")"
trap 'rm -rf "$tmp_dir"' EXIT
out="$tmp_dir/recon.tsv"

case "$mode" in
  container)
    docker exec -i "$target" sh -c '
      mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation
    ' <scripts/recon-checks.sql >"$out"
    ;;
  compose)
    docker compose -p "$target" exec -T mysql sh -c '
      mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation
    ' <scripts/recon-checks.sql >"$out"
    ;;
  input)
    cp "$input_file" "$out"
    ;;
esac

total=0
passed=0
failed=0
declare -a lines=()
while IFS=$'\t' read -r name actual expected _rest; do
  name="$(printf '%s' "${name:-}" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
  actual="$(printf '%s' "${actual:-}" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
  expected="$(printf '%s' "${expected:-}" | tr -d '\r' | sed 's/^[[:space:]]*//;s/[[:space:]]*$//')"
  [[ -z "$name" ]] && continue
  total=$((total + 1))
  if [[ "$actual" =~ ^-?[0-9]+$ && "$expected" =~ ^-?[0-9]+$ && "$actual" == "$expected" ]]; then
    passed=$((passed + 1))
    lines+=("recon_sql_${name}=ok")
  else
    failed=$((failed + 1))
    lines+=("recon_sql_${name}=MISMATCH:actual=${actual:-empty}:expected=${expected:-empty}")
  fi
done <"$out"

echo "recon_sql_expected_checks=$expected_checks"
echo "recon_sql_checks=$total"
echo "recon_sql_passed=$passed"
echo "recon_sql_failed=$failed"
for line in "${lines[@]}"; do
  echo "$line"
done
if (( total != expected_checks )); then
  echo "recon_sql_ok=0"
  echo "recon_sql_error=expected_checks_mismatch expected=$expected_checks actual=$total" >&2
  exit 1
fi
if (( failed > 0 )); then
  echo "recon_sql_ok=0"
  exit 1
fi
echo "recon_sql_ok=1"
