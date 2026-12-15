#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

usage() {
  cat <<'EOF'
用法：
  scripts/env-secret.sh set <KEY> [--file .env]
      从标准输入或隐藏提示读取密钥值并写入 .env（不输出密钥）。

  scripts/env-secret.sh generate <KEY>... [--bytes 32] [--file .env]
      生成随机十六进制密钥并写入 .env 多个 KEY 可一次生成。

  scripts/env-secret.sh init-prod [--cors-origin https://example.com] [--file .env]
      为缺失的生产必需密钥生成随机值，已有值保持不变。

  scripts/env-secret.sh check-prod [--file .env]
      校验生产必需密钥是否存在且不是开发占位值（不输出密钥）。

示例：
  scripts/env-secret.sh set BOOKFRIEND_JWT_SECRET
  printf '%s' "$SECRET" | scripts/env-secret.sh set BOOKFRIEND_PAYMENT_CALLBACK_SECRET
  scripts/env-secret.sh generate BOOKFRIEND_PAYMENT_CHANNEL_SECRET
  scripts/env-secret.sh generate MYSQL_PASSWORD MYSQL_ROOT_PASSWORD GRAFANA_ADMIN_PASSWORD
EOF
}

env_file=".env"
bytes=32
cors_origin=""
positional=()

while (($#)); do
  case "$1" in
    --file)
      env_file="${2:?--file 需要路径}"
      shift 2
      ;;
    --bytes)
      bytes="${2:?--bytes 需要数值}"
      shift 2
      ;;
    --cors-origin)
      cors_origin="${2:?--cors-origin 需要 origin}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    --*)
      echo "未知选项: $1" >&2
      usage >&2
      exit 2
      ;;
    *)
      positional+=("$1")
      shift
      ;;
  esac
done

command="${positional[0]:-}"
if [[ -z "$command" ]]; then
  usage >&2
  exit 2
fi
args=("${positional[@]:1}")

validate_key() {
  local key="$1"
  if [[ ! "$key" =~ ^[A-Z_][A-Z0-9_]*$ ]]; then
    echo "非法键名: $key" >&2
    exit 2
  fi
}

validate_value() {
  local value="$1"
  if [[ -z "$value" ]]; then
    echo "密钥值不能为空" >&2
    exit 2
  fi
  if [[ "$value" == *$'\n'* || "$value" == *$'\r'* ]]; then
    echo "密钥值不能包含换行" >&2
    exit 2
  fi
  local pattern='^[A-Za-z0-9_./:@+=,;!*()?&~%^-]+$'
  if [[ ! "$value" =~ $pattern ]]; then
    echo "密钥值包含不支持的空格、引号、反斜杠或 \$；请使用 generate 或先编码" >&2
    exit 2
  fi
}

ensure_file() {
  local dir
  dir="$(dirname "$env_file")"
  if [[ ! -d "$dir" ]]; then
    echo "目录不存在: $dir" >&2
    exit 2
  fi
  if [[ ! -e "$env_file" ]]; then
    umask 077
    : > "$env_file"
  fi
  chmod 600 "$env_file" 2>/dev/null || true
}

key_exists() {
  local key="$1"
  [[ -f "$env_file" ]] && grep -q "^\(export \)\?${key}=" "$env_file"
}

read_secret_value() {
  local key="$1"
  local value
  if [[ -t 0 ]]; then
    read -r -s -p "输入 ${key} 的值（不回显）: " value
    echo >&2
  else
    value="$(cat)"
  fi
  value="${value%$'\r'}"
  validate_value "$value"
  printf '%s' "$value"
}

write_value() {
  local key="$1"
  local value="$2"
  ensure_file
  local tmp
  tmp="$(mktemp "${env_file}.tmp.XXXXXX")"
  chmod 600 "$tmp" 2>/dev/null || true
  local line
  while IFS= read -r line || [[ -n "$line" ]]; do
    if [[ "$line" == "${key}="* || "$line" == "export ${key}="* ]]; then
      continue
    fi
    printf '%s\n' "$line"
  done < "$env_file" > "$tmp"
  printf '%s=%s\n' "$key" "$value" >> "$tmp"
  mv "$tmp" "$env_file"
  chmod 600 "$env_file" 2>/dev/null || true
}

random_hex() {
  local size="$1"
  if [[ ! "$size" =~ ^[0-9]+$ ]] || ((size < 16 || size > 64)); then
    echo "--bytes 需为 16-64 之间的整数" >&2
    exit 2
  fi
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -hex "$size"
  elif command -v python3 >/dev/null 2>&1; then
    python3 -c "import secrets; print(secrets.token_hex(${size}))"
  else
    echo "需要 openssl 或 python3 生成随机密钥" >&2
    exit 1
  fi
}

is_placeholder() {
  local value="$1"
  case "${value,,}" in
    ""|"change-me"|"change-me-256bit-secret"|"dev-secret"|"bookfriend_dev"|"root_dev"|"admin"|dev-only*|*change-me*)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

cmd_set() {
  if ((${#args[@]} != 1)); then
    echo "set 需要且仅需要一个 KEY" >&2
    exit 2
  fi
  local key="${args[0]}"
  validate_key "$key"
  local value
  value="$(read_secret_value "$key")"
  write_value "$key" "$value"
  echo "已更新 ${key} -> ${env_file}"
}

cmd_generate() {
  if ((${#args[@]} < 1)); then
    echo "generate 至少需要一个 KEY" >&2
    exit 2
  fi
  ensure_file
  local key value
  for key in "${args[@]}"; do
    validate_key "$key"
    value="$(random_hex "$bytes")"
    validate_value "$value"
    write_value "$key" "$value"
    echo "已生成/更新 ${key} -> ${env_file}"
  done
}

cmd_init_prod() {
  ensure_file
  local required=(
    MYSQL_PASSWORD
    MYSQL_ROOT_PASSWORD
    BOOKFRIEND_JWT_SECRET
    BOOKFRIEND_INTERNAL_AUTH_SECRET
    BOOKFRIEND_PAYMENT_CALLBACK_SECRET
    BOOKFRIEND_PAYMENT_CHANNEL_SECRET
    GRAFANA_ADMIN_PASSWORD
  )
  local key value
  for key in "${required[@]}"; do
    if key_exists "$key"; then
      value="$(sed -n "s/^${key}=//p" "$env_file" | tail -n 1)"
      if is_placeholder "$value"; then
        echo "警告: ${key} 仍为占位值，请尽快通过 generate/set 轮换并同步服务端凭据" >&2
      else
        echo "保留已有 ${key}"
      fi
    else
      value="$(random_hex "$bytes")"
      write_value "$key" "$value"
      echo "已生成 ${key} -> ${env_file}"
    fi
  done

  if [[ -n "$cors_origin" ]]; then
    validate_value "$cors_origin"
    write_value BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS "$cors_origin"
    echo "已设置 BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS"
  elif ! key_exists BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS; then
    echo "提示: 请设置生产 CORS 来源，例如 --cors-origin https://your.domain" >&2
  fi
  if ! key_exists BOOKFRIEND_TRACING_SAMPLING; then
    write_value BOOKFRIEND_TRACING_SAMPLING 0.1
  fi
  if ! key_exists BOOKFRIEND_ADMIN_USERNAME; then
    write_value BOOKFRIEND_ADMIN_USERNAME admin
  fi
  if ! key_exists BOOKFRIEND_ADMIN_PASSWORD; then
    echo "提示: 首次启动前用 scripts/env-secret.sh set BOOKFRIEND_ADMIN_PASSWORD 设置管理员初始密码；首次改密后请从 ${env_file} 删除该行" >&2
  fi
}

cmd_check_prod() {
  if [[ ! -f "$env_file" ]]; then
    echo "未找到 ${env_file}" >&2
    exit 1
  fi
  local required=(
    MYSQL_PASSWORD
    MYSQL_ROOT_PASSWORD
    BOOKFRIEND_JWT_SECRET
    BOOKFRIEND_INTERNAL_AUTH_SECRET
    BOOKFRIEND_PAYMENT_CALLBACK_SECRET
    BOOKFRIEND_PAYMENT_CHANNEL_SECRET
    BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS
    GRAFANA_ADMIN_PASSWORD
  )
  local failed=0 key line value
  for key in "${required[@]}"; do
    line="$(grep -E "^${key}=" "$env_file" | tail -n 1 || true)"
    if [[ -z "$line" ]]; then
      echo "缺失: ${key}" >&2
      failed=1
      continue
    fi
    value="${line#*=}"
    if is_placeholder "$value"; then
      echo "占位或过弱: ${key}" >&2
      failed=1
      continue
    fi
    if [[ "$key" == "BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS" && "$value" == *"*"* ]]; then
      echo "CORS 不允许通配: ${key}" >&2
      failed=1
      continue
    fi
    echo "OK: ${key}"
  done
  if ((failed != 0)); then
    exit 1
  fi
  echo "生产环境变量检查通过"
}

case "$command" in
  set) cmd_set ;;
  generate) cmd_generate ;;
  init-prod) cmd_init_prod ;;
  check-prod) cmd_check_prod ;;
  *) echo "未知命令: $command" >&2; usage >&2; exit 2 ;;
esac
