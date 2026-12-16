#!/usr/bin/env bash
# RPO marker：在源库 common_audit 写入带随机 token 的标记行（action=RPO_MARKER），
# 备份前写 pre、备份后写 post；恢复后验证 pre 存在、post 不存在，用于证明恢复点边界并计算 RPO 上界。
# 仅写/删演练 marker，不改业务表；不新增迁移。
# 用法：
#   rpo-marker.sh write [--phase pre|post] [--label <label>] [--compose-project <p> | --mysql-container <c>]
#   rpo-marker.sh verify [--pre <token>] [--post <token>] [--compose-project <p> | --mysql-container <c>]
#   rpo-marker.sh cleanup --token <token> [--token <token> ...] [--compose-project <p> | --mysql-container <c>]
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 077
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage:
  rpo-marker.sh write [--phase pre|post] [--label <label>]
  rpo-marker.sh verify [--pre <token>] [--post <token>] [--expect-pre present|absent] [--expect-post present|absent]
  rpo-marker.sh cleanup --token <token> [--token <token> ...]
common options:
  --compose-project <project>   从 compose 的 mysql 服务执行（默认 bookfriend-platform）
  --mysql-container <name>      从临时 mysql 容器执行（隔离演练/测试）
EOF
}

action="${1:-}"
if [[ -z "$action" || "$action" == "-h" || "$action" == "--help" ]]; then
  usage
  exit 0
fi
shift

phase="pre"
label="backup-dr-drill"
compose_project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
mysql_container=""
pre_token=""
post_token=""
expect_pre="present"
expect_post="present"
declare -a cleanup_tokens=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --phase) phase="${2:-}"; shift 2 ;;
    --label) label="${2:-}"; shift 2 ;;
    --compose-project) compose_project="${2:-}"; shift 2 ;;
    --mysql-container) mysql_container="${2:-}"; shift 2 ;;
    --pre) pre_token="${2:-}"; shift 2 ;;
    --post) post_token="${2:-}"; shift 2 ;;
    --expect-pre) expect_pre="${2:-}"; shift 2 ;;
    --expect-post) expect_post="${2:-}"; shift 2 ;;
    --token) cleanup_tokens+=("${2:-}"); shift 2 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done

run_sql() {
  local sql="$1"
  if [[ -n "$mysql_container" ]]; then
    bf_container_mysql_query "$mysql_container" "$sql"
  else
    bf_compose_mysql_query "$compose_project" "$sql"
  fi
}

validate_token() {
  local token="$1" name="$2"
  [[ "$token" =~ ^[A-Za-z0-9_-]{8,64}$ ]] || bf_die "invalid $name token (allowed: [A-Za-z0-9_-]{8,64})"
}

query_count() {
  local token="$1" sql
  sql="SELECT COUNT(*) FROM common_audit WHERE action = 'RPO_MARKER' AND INSTR(detail_json, '\"marker\":\"${token}\"') > 0;"
  run_sql "$sql" | head -1 | tr -d '\r\n'
}

case "$action" in
  write)
    case "$phase" in
      pre|post) ;;
      *) bf_die "--phase must be pre or post (got: $phase)" ;;
    esac
    if [[ ! "$label" =~ ^[A-Za-z0-9_.-]{1,32}$ ]]; then
      bf_die "invalid --label (allowed: [A-Za-z0-9_.-]{1,32})"
    fi
    if command -v openssl >/dev/null 2>&1; then
      token="$(openssl rand -hex 16)"
    else
      token="$(head -c 16 /dev/urandom | sha256sum | cut -c1-32)"
    fi
    now="$(date +%s)"
    written_at="$(date -Iseconds)"
    detail="{\"marker\":\"${token}\",\"phase\":\"${phase}\",\"label\":\"${label}\",\"written_at\":\"${written_at}\",\"written_at_epoch\":${now}}"
    sql="INSERT INTO common_audit (actor_type, actor_id, action, target_type, target_id, request_id, detail_json, created_at) VALUES ('SYSTEM', 0, 'RPO_MARKER', 'backup_dr', ${now}, '${token}', '${detail}', NOW(3));"
    run_sql "$sql" >/dev/null
    bf_log INFO "rpo marker written phase=$phase token=$token epoch=$now"
    printf '%s\n' "$token"
    ;;
  verify)
    failed=0
    if [[ -n "$pre_token" ]]; then
      validate_token "$pre_token" "pre"
      count="$(query_count "$pre_token")"
      if ! bf_is_uint "${count:-}"; then
        bf_log ERROR "unable to count pre marker"
        failed=1
      elif [[ "$count" -ge 1 ]]; then
        state="present"
      else
        state="absent"
      fi
      echo "rpo_marker_pre=$state"
      if [[ "$state" != "$expect_pre" ]]; then
        bf_log ERROR "pre marker expectation failed: expected=$expect_pre actual=$state"
        failed=1
      fi
    fi
    if [[ -n "$post_token" ]]; then
      validate_token "$post_token" "post"
      count="$(query_count "$post_token")"
      if ! bf_is_uint "${count:-}"; then
        bf_log ERROR "unable to count post marker"
        failed=1
      elif [[ "$count" -ge 1 ]]; then
        state="present"
      else
        state="absent"
      fi
      echo "rpo_marker_post=$state"
      if [[ "$state" != "$expect_post" ]]; then
        bf_log ERROR "post marker expectation failed: expected=$expect_post actual=$state"
        failed=1
      fi
    fi
    if (( failed != 0 )); then
      echo "rpo_marker_verify=failed"
      exit 1
    fi
    echo "rpo_marker_verify=ok"
    ;;
  cleanup)
    if (( ${#cleanup_tokens[@]} == 0 )); then
      bf_die "cleanup requires at least one --token"
    fi
    clauses=""
    for token in "${cleanup_tokens[@]}"; do
      validate_token "$token" "cleanup"
      if [[ -n "$clauses" ]]; then
        clauses+=" OR "
      fi
      clauses+="INSTR(detail_json, '\"marker\":\"${token}\"') > 0"
    done
    sql="DELETE FROM common_audit WHERE action = 'RPO_MARKER' AND (${clauses});"
    run_sql "$sql" >/dev/null
    bf_log INFO "rpo markers cleaned tokens=${cleanup_tokens[*]}"
    echo "rpo_marker_cleanup=ok"
    ;;
  *)
    echo "unknown action: $action" >&2
    usage >&2
    exit 2
    ;;
esac
