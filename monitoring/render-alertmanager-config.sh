#!/usr/bin/env sh
# 渲染 Bookfriend Alertmanager 配置模板。
#
# 用法：
#   sh monitoring/render-alertmanager-config.sh [TEMPLATE] [OUTPUT]
# 默认 TEMPLATE=<脚本目录>/alertmanager.yml，OUTPUT=${BOOKFRIEND_ALERT_OUTPUT:-/tmp/bookfriend-alertmanager.yml}
#
# 行为（详见 docs/alerting-runbook.md）：
# - webhook：BOOKFRIEND_ALERT_WEBHOOK_URL；未配置时 local/drill 默认本地演练接收端
#   http://alert-sink:9099/alerts；prod 无 webhook 且无 SMTP 时默认启动失败（exit 2，必填校验），
#   仅当显式设置 BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1 才降级为 UI-only 并打印明确 WARN。
# - SMTP：可选；配置了任一 BOOKFRIEND_ALERT_SMTP_* 变量即要求 HOST/FROM/TO 齐全，
#   USERNAME/PASSWORD 必须成对；REQUIRE_TLS 默认 true（STARTTLS），设为 false/0 时输出 require_tls: false。
# - 接收端组合：webhook+smtp、仅 webhook、仅 SMTP（prod 允许无 webhook 时）、无接收端（prod 显式降级，UI-only）。
# - 无任何接收端时：裁剪 webhook/SMTP 路由与接收端，仅保留兜底接收端，并在输出文件头部与
#   stdout/stderr 明确告警（不静默）。
# - 只输出渲染结果与脱敏状态，不打印 webhook URL、SMTP 账号或密码。
# - 输出原子写入且 chmod 600（可能包含 webhook token / 邮箱密码等敏感配置）。
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
template=${1:-"$script_dir/alertmanager.yml"}
output=${2:-"${BOOKFRIEND_ALERT_OUTPUT:-/tmp/bookfriend-alertmanager.yml}"}
env_name=${BOOKFRIEND_ALERT_ENV:-local}
allow_no_receiver=${BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER:-0}

die() {
  echo "[alertmanager-config] ERROR: $*" >&2
  exit 2
}

warn() {
  echo "[alertmanager-config] WARN: $*" >&2
}

# 拒绝换行/回车（环境变量注入的换行会破坏 YAML/单引号标量，也容易造成日志注入）。
reject_multiline() {
  name=$1
  value=$2
  if [ "$(printf '%s' "$value" | tr -d '\r\n')" != "$value" ]; then
    die "$name must not contain newlines"
  fi
}

[ -f "$template" ] || die "template not found: $template"

validate_webhook_url() {
  case "$1" in
    http://*|https://*) ;;
    *) die "BOOKFRIEND_ALERT_WEBHOOK_URL must start with http:// or https://" ;;
  esac
  case "$1" in
    *" "*|*"	"*) die "BOOKFRIEND_ALERT_WEBHOOK_URL must not contain spaces or tabs" ;;
  esac
  [ "${#1}" -le 2048 ] || die "BOOKFRIEND_ALERT_WEBHOOK_URL is too long (>2048)"
}

validate_mail_list() {
  name=$1
  value=$2
  reject_multiline "$name" "$value"
  case "$value" in
    *" "*|*"	"*) die "$name must not contain spaces or tabs (separate addresses with commas)" ;;
  esac
  printf '%s' "$value" | grep -Eq '^[A-Za-z0-9._%+@,-]+$' ||
    die "$name contains unsupported characters"
  printf '%s' "$value" | grep -Eq '@' || die "$name must contain an email address"
}

validate_smarthost() {
  case "$1" in
    *":"*|*" "*|*"	"*) die "BOOKFRIEND_ALERT_SMTP_HOST must be a hostname/IP without port" ;;
  esac
  printf '%s' "$1" | grep -Eq '^[A-Za-z0-9._-]+$' ||
    die "BOOKFRIEND_ALERT_SMTP_HOST contains unsupported characters"
}

validate_port() {
  case "$1" in
    ''|*[!0-9]*) die "BOOKFRIEND_ALERT_SMTP_PORT must be numeric" ;;
  esac
  [ "${#1}" -le 5 ] || die "BOOKFRIEND_ALERT_SMTP_PORT is invalid"
}

# 单引号 YAML 标量转义：把 ' 写成 ''。
yq() {
  printf '%s' "$1" | sed "s/'/''/g"
}

# ---- 1. 解析 webhook / SMTP 配置 ----
raw_webhook=${BOOKFRIEND_ALERT_WEBHOOK_URL:-}
smtp_host=${BOOKFRIEND_ALERT_SMTP_HOST:-}
smtp_port=${BOOKFRIEND_ALERT_SMTP_PORT:-587}
smtp_from=${BOOKFRIEND_ALERT_SMTP_FROM:-}
smtp_to=${BOOKFRIEND_ALERT_SMTP_TO:-}
smtp_user=${BOOKFRIEND_ALERT_SMTP_USERNAME:-}
smtp_pass=${BOOKFRIEND_ALERT_SMTP_PASSWORD:-}
smtp_require_tls=${BOOKFRIEND_ALERT_SMTP_REQUIRE_TLS:-true}

webhook_mode=0
webhook_url=""
webhook_source=none
smtp_mode=0

smtp_requested=0
if [ -n "$smtp_host$smtp_from$smtp_to$smtp_user$smtp_pass" ]; then
  smtp_requested=1
fi
if [ "$smtp_requested" = "1" ]; then
  [ -n "$smtp_host" ] || die "SMTP configured but BOOKFRIEND_ALERT_SMTP_HOST is empty"
  [ -n "$smtp_from" ] || die "SMTP configured but BOOKFRIEND_ALERT_SMTP_FROM is empty"
  [ -n "$smtp_to" ] || die "SMTP configured but BOOKFRIEND_ALERT_SMTP_TO is empty"
  if [ -n "$smtp_user" ] && [ -z "$smtp_pass" ]; then
    die "BOOKFRIEND_ALERT_SMTP_USERNAME set but BOOKFRIEND_ALERT_SMTP_PASSWORD is empty"
  fi
  if [ -z "$smtp_user" ] && [ -n "$smtp_pass" ]; then
    die "BOOKFRIEND_ALERT_SMTP_PASSWORD set but BOOKFRIEND_ALERT_SMTP_USERNAME is empty"
  fi
  validate_smarthost "$smtp_host"
  validate_port "$smtp_port"
  validate_mail_list BOOKFRIEND_ALERT_SMTP_FROM "$smtp_from"
  validate_mail_list BOOKFRIEND_ALERT_SMTP_TO "$smtp_to"
  reject_multiline BOOKFRIEND_ALERT_SMTP_USERNAME "$smtp_user"
  reject_multiline BOOKFRIEND_ALERT_SMTP_PASSWORD "$smtp_pass"
  case "$smtp_require_tls" in
    true|TRUE|1|yes|YES) smtp_require_tls=true ;;
    false|FALSE|0|no|NO) smtp_require_tls=false ;;
    *) die "BOOKFRIEND_ALERT_SMTP_REQUIRE_TLS must be true/false" ;;
  esac
  smtp_mode=1
fi

if [ -n "$raw_webhook" ]; then
  reject_multiline BOOKFRIEND_ALERT_WEBHOOK_URL "$raw_webhook"
  validate_webhook_url "$raw_webhook"
  webhook_url=$raw_webhook
  webhook_mode=1
  webhook_source=env
else
  case "$env_name" in
    prod)
      if [ "$smtp_mode" = "1" ]; then
        webhook_source=none
      elif [ "$allow_no_receiver" = "1" ]; then
        webhook_source=none
      else
        die "BOOKFRIEND_ALERT_WEBHOOK_URL is required in prod (or configure BOOKFRIEND_ALERT_SMTP_*); set BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1 to explicitly run UI-only without external notifications"
      fi
      ;;
    *)
      webhook_url="http://alert-sink:9099/alerts"
      webhook_mode=1
      webhook_source=local-sink
      ;;
  esac
fi

if [ "$webhook_mode" = "1" ] && [ "$smtp_mode" = "1" ]; then
  mode=webhook+smtp
elif [ "$webhook_mode" = "1" ]; then
  mode=webhook
elif [ "$smtp_mode" = "1" ]; then
  mode=smtp-only
else
  mode=ui-only
fi

# ---- 2. 渲染（awk 按字面量替换，URL/口令中的 & \ | 不会被解释）----
webhook_url_q=$(yq "$webhook_url")
smtp_to_q=$(yq "$smtp_to")
smtp_from_q=$(yq "$smtp_from")
smtp_hostport_q=$(yq "$smtp_host:$smtp_port")
smtp_user_q=$(yq "$smtp_user")
smtp_pass_q=$(yq "$smtp_pass")

work="${output}.tmp.$$"
mkdir -p "$(dirname -- "$output")"
umask 077
trap 'rm -f "$work"' EXIT INT TERM

WEBHOOK_MODE=$webhook_mode SMTP_MODE=$smtp_mode SMTP_REQUIRE_TLS=$smtp_require_tls \
WEBHOOK_URL=$webhook_url_q SMTP_TO=$smtp_to_q SMTP_FROM=$smtp_from_q \
SMTP_HOSTPORT=$smtp_hostport_q SMTP_USER=$smtp_user_q SMTP_PASS=$smtp_pass_q \
MODE=$mode WEBHOOK_SOURCE=$webhook_source \
awk '
function replace_all(s, old, neu,    pos, out) {
  out = ""
  while ((pos = index(s, old)) > 0) {
    out = out substr(s, 1, pos - 1) neu
    s = substr(s, pos + length(old))
  }
  return out s
}
BEGIN {
  webhook = ENVIRON["WEBHOOK_MODE"] + 0
  smtp = ENVIRON["SMTP_MODE"] + 0
  smtp_auth = 0
  smtp_no_tls = 0
  if (smtp == 1) {
    if (ENVIRON["SMTP_USER"] != "" || ENVIRON["SMTP_PASS"] != "") smtp_auth = 1
    if (ENVIRON["SMTP_REQUIRE_TLS"] == "false") smtp_no_tls = 1
  }
  print "# Rendered from monitoring/alertmanager.yml by render-alertmanager-config.sh"
  print "# mode=" ENVIRON["MODE"] " webhook_source=" ENVIRON["WEBHOOK_SOURCE"] " -- do not edit; regenerate instead"
  if (ENVIRON["MODE"] == "ui-only") {
    print "# WARNING: no external notification receiver configured; alerts are visible in Alertmanager UI/API only."
  }
  skip = ""
}
{
  line = $0
  trimmed = line
  sub(/^[ \t]+/, "", trimmed)
  sub(/[ \t]+$/, "", trimmed)
  if (skip == "webhook") {
    if (trimmed == "# <<< END IF WEBHOOK") skip = ""
    next
  }
  if (skip == "smtp") {
    if (trimmed == "# <<< END IF SMTP") skip = ""
    next
  }
  if (skip == "smtp_auth") {
    if (trimmed == "# <<< END IF SMTP_AUTH") skip = ""
    next
  }
  if (skip == "smtp_no_tls") {
    if (trimmed == "# <<< END IF SMTP_NO_TLS") skip = ""
    next
  }
  if (trimmed == "# >>> IF WEBHOOK") {
    if (webhook != 1) skip = "webhook"
    next
  }
  if (trimmed == "# >>> IF SMTP") {
    if (smtp != 1) skip = "smtp"
    next
  }
  if (trimmed == "# >>> IF SMTP_AUTH") {
    if (smtp_auth != 1) skip = "smtp_auth"
    next
  }
  if (trimmed == "# >>> IF SMTP_NO_TLS") {
    if (smtp_no_tls != 1) skip = "smtp_no_tls"
    next
  }
  if (trimmed == "# <<< END IF WEBHOOK" || trimmed == "# <<< END IF SMTP" ||
      trimmed == "# <<< END IF SMTP_AUTH" || trimmed == "# <<< END IF SMTP_NO_TLS") next
  if (webhook == 1) {
    line = replace_all(line, "http://alert-sink:9099/alerts", ENVIRON["WEBHOOK_URL"])
  }
  if (smtp == 1) {
    line = replace_all(line, "alerts@example.invalid", ENVIRON["SMTP_TO"])
    line = replace_all(line, "alertmanager@example.invalid", ENVIRON["SMTP_FROM"])
    line = replace_all(line, "localhost:25", ENVIRON["SMTP_HOSTPORT"])
    if (smtp_auth == 1) {
      line = replace_all(line, "smtp-user-placeholder", ENVIRON["SMTP_USER"])
      line = replace_all(line, "smtp-password-placeholder", ENVIRON["SMTP_PASS"])
    }
  }
  print line
}
' "$template" > "$work"

# ---- 3. 渲染自检：不允许残留标记或占位符 ----
if grep -Eq '^[[:space:]]*# (>>> IF|<<< END IF)[[:space:]]' "$work"; then
  die "rendered config still contains template markers"
fi
if [ "$webhook_mode" = "1" ] && ! grep -qF "url: '$webhook_url_q'" "$work"; then
  die "rendered config does not contain the configured webhook URL"
fi
if [ "$smtp_mode" = "1" ] && grep -q -e 'alerts@example.invalid' -e 'alertmanager@example.invalid' \
   -e 'smtp-user-placeholder' -e 'smtp-password-placeholder' "$work"; then
  die "rendered config still contains SMTP placeholders"
fi
[ -s "$work" ] || die "rendered config is empty"

chmod 600 "$work" 2>/dev/null || true
mv -f "$work" "$output"
trap - EXIT INT TERM

echo "[alertmanager-config] rendered mode=$mode webhook_source=$webhook_source smtp=$( [ "$smtp_mode" = "1" ] && echo configured || echo off ) output=$output"
if [ "$mode" = "ui-only" ]; then
  warn "no external notification receiver configured (webhook and SMTP both unset)"
  warn "alerts will only be visible in Alertmanager UI/API; no webhook/email delivery will happen"
  warn "set BOOKFRIEND_ALERT_WEBHOOK_URL (recommended) or BOOKFRIEND_ALERT_SMTP_* to enable external notifications"
  warn "BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1 is active; startup succeeded in degraded UI-only mode"
elif [ "$webhook_source" = "local-sink" ]; then
  echo "[alertmanager-config] note: using local drill sink http://alert-sink:9099/alerts (not external delivery)"
fi
