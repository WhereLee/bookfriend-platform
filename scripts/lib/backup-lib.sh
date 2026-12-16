#!/usr/bin/env bash
# 备份/恢复演练脚本共用函数。仅依赖 bash、coreutils、openssl、docker、curl。
# 调用方负责 `set -euo pipefail` 与 `cd` 到仓库根目录。

BF_LOG_FILE="${BF_LOG_FILE:-}"

bf_now_iso() {
  date -Iseconds
}

bf_now_epoch() {
  date +%s
}

bf_now_ms() {
  if date +%s%3N >/dev/null 2>&1; then
    date +%s%3N
  else
    echo "$(( $(date +%s) * 1000 ))"
  fi
}

bf_log() {
  local level="$1"
  shift
  local line
  line="$(date -Iseconds) [$level] $*"
  printf '%s\n' "$line" >&2
  if [[ -n "$BF_LOG_FILE" ]]; then
    printf '%s\n' "$line" >>"$BF_LOG_FILE" 2>/dev/null || true
  fi
}

bf_die() {
  bf_log ERROR "$*"
  exit 1
}

bf_require_cmd() {
  local command_name
  for command_name in "$@"; do
    command -v "$command_name" >/dev/null 2>&1 || bf_die "missing required command: $command_name"
  done
}

bf_sha256_file() {
  sha256sum "$1" | awk '{print $1}'
}

bf_mask_url() {
  printf '%s' "$1" | sed -E 's#//[^/@]+@#//***@#'
}

bf_read_prom_value() {
  local file="$1" metric="$2"
  [[ -f "$file" ]] || {
    echo ""
    return 0
  }
  awk -v m="$metric" '$1 == m { print $2; exit }' "$file"
}

# 原子写 prometheus textfile：目录 755、文件 644（node-exporter textfile collector 以 nobody 读取）。
bf_write_prom() {
  local dir="$1" filename="$2" content="$3"
  local tmp
  mkdir -p "$dir" || return 1
  chmod 755 "$dir" 2>/dev/null || true
  tmp="$(mktemp "$dir/.${filename}.tmp.XXXXXX")" || return 1
  printf '%s\n' "$content" >"$tmp" || {
    rm -f "$tmp"
    return 1
  }
  chmod 644 "$tmp"
  mv -f "$tmp" "$dir/$filename"
}

bf_is_uint() {
  [[ "${1:-}" =~ ^[0-9]+$ ]]
}

# base64url（无换行、无 padding）
bf_b64url() {
  openssl base64 -A | tr '+/' '-_' | tr -d '='
}

# 用演练实例自己的 JWT secret 签发 HS256 token，用于恢复演练读取既有业务数据。
# 仅允许在隔离恢复库上使用；绝不能传入生产 secret。
bf_mint_jwt() {
  local secret="$1" user_id="$2" username="$3" role="$4" must_change="$5" version="$6"
  local iat exp header payload signing_input signature
  if [[ ! "$user_id" =~ ^[0-9]+$ ]] || [[ ! "$version" =~ ^[0-9]+$ ]]; then
    return 1
  fi
  case "$role" in
    USER|ADMIN|SUPPORT) ;;
    *) return 1 ;;
  esac
  case "$must_change" in
    0|1) ;;
    *) return 1 ;;
  esac
  # 用户名来自恢复库；只允许常见安全字符，避免手工拼 JSON 被注入。
  if [[ ! "$username" =~ ^[A-Za-z0-9_.@-]+$ ]]; then
    return 1
  fi
  if [[ "$must_change" == "1" ]]; then
    must_change="true"
  else
    must_change="false"
  fi
  iat="$(date +%s)"
  exp="$((iat + 900))"
  header='{"alg":"HS256","typ":"JWT"}'
  payload="{\"iss\":\"bookfriend\",\"sub\":\"${user_id}\",\"iat\":${iat},\"exp\":${exp},\"username\":\"${username}\",\"roles\":[\"${role}\"],\"must_change_password\":${must_change},\"ver\":${version}}"
  signing_input="$(printf '%s' "$header" | bf_b64url).$(printf '%s' "$payload" | bf_b64url)"
  signature="$(printf '%s' "$signing_input" | openssl dgst -sha256 -hmac "$secret" -binary | bf_b64url)"
  printf '%s.%s' "$signing_input" "$signature"
}

# 从 compose 的 mysql 服务执行只读查询（无交互、TSV、无表头）。
bf_compose_mysql_query() {
  local project="$1" sql="$2"
  local compose_files_text="${BOOKFRIEND_COMPOSE_FILES:-${COMPOSE_FILE:-}}"
  local -a compose_args=(docker compose -p "$project")
  local compose_file
  if [[ -n "$compose_files_text" ]]; then
    local -a compose_files=()
    IFS=':' read -r -a compose_files <<<"$compose_files_text"
    for compose_file in "${compose_files[@]}"; do
      compose_args+=(-f "$compose_file")
    done
  fi
  "${compose_args[@]}" exec -T mysql sh -c '
    mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation -e "$1"
  ' sh "$sql"
}

# 从临时 mysql 容器执行只读查询。
bf_container_mysql_query() {
  local container="$1" sql="$2"
  docker exec "$container" sh -c '
    mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation -e "$1"
  ' sh "$sql"
}

# 把容器内 mysql 的只读查询结果按 TSV 输出（用于多列）。
bf_container_mysql_query_tsv() {
  bf_container_mysql_query "$@"
}

BF_MEASUREMENT_HEADER="timestamp	dataset	backup_stamp	consistency	backup_size	users	books	orders	payments	refunds	manifests	backup_duration_seconds	quiesce_duration_seconds	snapshot_duration_seconds	rpo_upper_bound_seconds	db_restore_ms	volumes_restore_ms	app_start_seconds	rto_seconds	drill_result	report_file"

# 追加一行 RPO/RTO 实测记录（TSV）；文件不存在时写表头。
bf_append_measurement() {
  local file="$1" row="$2"
  mkdir -p "$(dirname "$file")" 2>/dev/null || true
  if [[ ! -f "$file" ]]; then
    printf '%s\n' "$BF_MEASUREMENT_HEADER" >"$file"
  fi
  printf '%s\n' "$row" >>"$file"
}
