#!/usr/bin/env bash
# Bookfriend 告警配置静态校验（本地与 CI 共用，不启动业务服务）。
#
# 覆盖：
# - 脚本语法（sh -n / bash -n）与 Python 语法；
# - Prometheus：promtool check rules / test rules（monitoring/alerts.test.yml）、
#   promtool check config（monitoring/prometheus.yml、monitoring/prometheus-drill.yml）；
# - Alertmanager：amtool check-config 校验模板原始配置与渲染后的各接收端组合
#   （本地 sink 默认 / webhook / webhook+SMTP / SMTP-only / prod 显式 UI-only 降级）；
# - 渲染脚本负向校验（prod 未配置 receiver 且未显式降级、非法 URL、SMTP 配置不完整等必须失败）；
# - 演练脚本参数校验（非法 mode/timeout/alerts 返回 2；未知告警名返回 2）；
# - Compose 结构校验（优先 docker compose config；无 Docker 时用 PyYAML 断言关键段落）。
#
# 工具选择：ALERTING_TOOL_MODE=auto|local|docker（默认 auto）。
#   local：使用 PATH 或 PROMTOOL_BIN/AMTOOL_BIN 指定的 promtool/amtool；
#   docker：使用 prom/prometheus:v2.55.1 与 prom/alertmanager:v0.27.0 官方镜像（CI 使用）。
# 全部通过退出 0，否则退出 1。
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

TOOL_MODE="${ALERTING_TOOL_MODE:-auto}"
PROM_IMAGE="${PROM_IMAGE:-prom/prometheus:v2.55.1}"
AM_IMAGE="${AM_IMAGE:-prom/alertmanager:v0.27.0}"
STAGE=$(mktemp -d "${TMPDIR:-/tmp}/bf-alerting-check.XXXXXX")
trap 'rm -rf "$STAGE"' EXIT
# 容器内 promtool/amtool 默认以非 root 用户运行；Docker bind mount 保留宿主权限，
# 而渲染配置文件按设计为 0600（含 webhook token/SMTP 密码），因此容器工具以 root 运行读取，
# 同时放开 stage 目录遍历权限，避免 CI（mktemp 默认 0700）下 permission denied。
chmod 755 "$STAGE"

PASS_COUNT=0
FAIL_COUNT=0

pass() {
  PASS_COUNT=$((PASS_COUNT + 1))
  echo "[PASS] $*"
}

fail() {
  FAIL_COUNT=$((FAIL_COUNT + 1))
  echo "[FAIL] $*" >&2
}

section() {
  echo ""
  echo "== $* =="
}

native_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -m "$1"
  else
    printf '%s' "$1"
  fi
}

PROMTOOL_BIN="${PROMTOOL_BIN:-}"
AMTOOL_BIN="${AMTOOL_BIN:-}"

if [[ -z "$PROMTOOL_BIN" ]] && command -v promtool >/dev/null 2>&1; then
  PROMTOOL_BIN=$(command -v promtool)
fi
if [[ -z "$AMTOOL_BIN" ]] && command -v amtool >/dev/null 2>&1; then
  AMTOOL_BIN=$(command -v amtool)
fi
if [[ "$TOOL_MODE" == "auto" ]]; then
  if [[ -n "$PROMTOOL_BIN" && -n "$AMTOOL_BIN" ]]; then
    TOOL_MODE=local
  elif command -v docker >/dev/null 2>&1 && docker compose version >/dev/null 2>&1; then
    TOOL_MODE=docker
  else
    echo "ERROR: neither local promtool/amtool nor docker compose found; set PROMTOOL_BIN/AMTOOL_BIN or install Docker" >&2
    exit 2
  fi
fi

if [[ "$TOOL_MODE" == "local" ]]; then
  [[ -n "$PROMTOOL_BIN" ]] || { echo "ERROR: promtool not found (set PROMTOOL_BIN)" >&2; exit 2; }
  [[ -n "$AMTOOL_BIN" ]] || { echo "ERROR: amtool not found (set AMTOOL_BIN)" >&2; exit 2; }
  STAGE_REF=$(native_path "$STAGE")
elif [[ "$TOOL_MODE" == "docker" ]]; then
  command -v docker >/dev/null 2>&1 || { echo "ERROR: docker not found" >&2; exit 2; }
  STAGE_REF=/stage
else
  echo "ERROR: ALERTING_TOOL_MODE must be auto|local|docker (got: $TOOL_MODE)" >&2
  exit 2
fi

run_promtool() {
  if [[ "$TOOL_MODE" == "docker" ]]; then
    docker run --rm --user 0:0 -v "$STAGE:/stage:ro" --entrypoint promtool "$PROM_IMAGE" "$@"
  else
    "$PROMTOOL_BIN" "$@"
  fi
}

run_amtool_check() {
  local config=$1
  if [[ "$TOOL_MODE" == "docker" ]]; then
    docker run --rm --user 0:0 -v "$STAGE:/stage:ro" --entrypoint amtool "$AM_IMAGE" check-config "$config"
  else
    "$AMTOOL_BIN" check-config "$(native_path "$config")"
  fi
}

PYTHON_BIN="${PYTHON_BIN:-}"
if [[ -z "$PYTHON_BIN" ]]; then
  if command -v python3 >/dev/null 2>&1; then
    PYTHON_BIN=python3
  elif command -v python >/dev/null 2>&1; then
    PYTHON_BIN=python
  fi
fi

# ---- 0. 复制监控文件并改写绝对路径（使 promtool 可在任意目录运行）----
cp -R monitoring "$STAGE/monitoring"
mkdir -p "$STAGE/rendered" "$STAGE/scripts"
STAGE_MONITORING="$STAGE_REF/monitoring"
for file in alerts.test.yml prometheus.yml prometheus-drill.yml; do
  sed -i "s|/etc/prometheus|$STAGE_MONITORING|g" "$STAGE/monitoring/$file"
done

section "脚本与语法检查"
if sh -n monitoring/render-alertmanager-config.sh &&
   sh -n monitoring/alertmanager-entrypoint.sh; then
  pass "sh -n monitoring/render-alertmanager-config.sh monitoring/alertmanager-entrypoint.sh"
else
  fail "shell syntax check failed for monitoring scripts"
fi
if bash -n scripts/alert-drill.sh && bash -n scripts/check-alerting.sh; then
  pass "bash -n scripts/alert-drill.sh scripts/check-alerting.sh"
else
  fail "bash syntax check failed for scripts"
fi
if [[ -n "$PYTHON_BIN" ]]; then
  if "$PYTHON_BIN" - <<'PY'
import pathlib
for path in ("monitoring/alert-sink.py", "scripts/alert-drill-check.py"):
    source = pathlib.Path(path).read_text(encoding="utf-8")
    compile(source, path, "exec")
print("python syntax ok")
PY
  then
    pass "python syntax: monitoring/alert-sink.py, scripts/alert-drill-check.py"
  else
    fail "python syntax check failed"
  fi
else
  pass "python not found; skipped python syntax check (docker mode still validates runtime via promtool/amtool)"
fi

section "Prometheus 配置与规则（promtool）"
if run_promtool check rules "$STAGE_REF/monitoring/alerts.yml" >/dev/null 2>&1; then
  pass "promtool check rules monitoring/alerts.yml"
else
  run_promtool check rules "$STAGE_REF/monitoring/alerts.yml" || true
  fail "promtool check rules monitoring/alerts.yml"
fi
if run_promtool test rules "$STAGE_REF/monitoring/alerts.test.yml" >/dev/null 2>&1; then
  pass "promtool test rules monitoring/alerts.test.yml"
else
  run_promtool test rules "$STAGE_REF/monitoring/alerts.test.yml" || true
  fail "promtool test rules monitoring/alerts.test.yml"
fi
for config in prometheus.yml prometheus-drill.yml; do
  if run_promtool check config "$STAGE_REF/monitoring/$config" >/dev/null 2>&1; then
    pass "promtool check config monitoring/$config"
  else
    run_promtool check config "$STAGE_REF/monitoring/$config" || true
    fail "promtool check config monitoring/$config"
  fi
done
if grep -q 'alertmanager:9093' "$STAGE/monitoring/prometheus.yml"; then
  pass "monitoring/prometheus.yml alerting.alertmanagers -> alertmanager:9093"
else
  fail "monitoring/prometheus.yml missing alertmanager:9093 alerting target"
fi
if grep -q '/etc/prometheus/alerts.yml' monitoring/alerts.test.yml &&
   grep -q 'alertmanager:9093' monitoring/prometheus.yml; then
  pass "source files keep /etc/prometheus/alerts.yml rule path and alertmanager:9093 target"
else
  fail "source monitoring files path/target check failed"
fi

section "Alertmanager 配置（amtool check-config）"
if run_amtool_check "$STAGE_REF/monitoring/alertmanager.yml" >/dev/null 2>&1; then
  pass "amtool check-config monitoring/alertmanager.yml (raw template is valid local config)"
else
  run_amtool_check "$STAGE_REF/monitoring/alertmanager.yml" || true
  fail "amtool check-config monitoring/alertmanager.yml"
fi

unset_alert_env() {
  unset BOOKFRIEND_ALERT_ENV BOOKFRIEND_ALERT_WEBHOOK_URL BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER \
    BOOKFRIEND_ALERT_SMTP_HOST BOOKFRIEND_ALERT_SMTP_PORT BOOKFRIEND_ALERT_SMTP_FROM \
    BOOKFRIEND_ALERT_SMTP_TO BOOKFRIEND_ALERT_SMTP_USERNAME BOOKFRIEND_ALERT_SMTP_PASSWORD \
    BOOKFRIEND_ALERT_SMTP_REQUIRE_TLS BOOKFRIEND_ALERT_OUTPUT
}

# expect_render <name> <expected-exit> <ENV=VAL>...；渲染到 $STAGE/rendered/<name>.yml
expect_render() {
  local name=$1 expected=$2
  shift 2
  local rendered="$STAGE/rendered/$name.yml"
  local out="$STAGE/rendered/$name.out"
  local err="$STAGE/rendered/$name.err"
  local rc=0
  (
    unset_alert_env
    env "$@" sh monitoring/render-alertmanager-config.sh \
      "$STAGE/monitoring/alertmanager.yml" "$rendered" >"$out" 2>"$err"
  ) || rc=$?
  if [[ "$rc" -ne "$expected" ]]; then
    fail "render $name: expected exit $expected, got $rc; stderr: $(tr '\n' ' ' <"$err")"
    return 1
  fi
  pass "render $name: exit=$rc"
  return 0
}

check_amtool() {
  local name=$1
  if run_amtool_check "$STAGE_REF/rendered/$name.yml" >/dev/null 2>&1; then
    pass "amtool check-config rendered/$name.yml"
  else
    run_amtool_check "$STAGE_REF/rendered/$name.yml" || true
    fail "amtool check-config rendered/$name.yml"
  fi
}

assert_contains() {
  local file=$1 pattern=$2 label=$3
  if grep -q -- "$pattern" "$file"; then
    pass "$label"
  else
    fail "$label (missing pattern: $pattern in $file)"
  fi
}

assert_not_contains() {
  local file=$1 pattern=$2 label=$3
  if PATTERN="$pattern" awk 'BEGIN { p = ENVIRON["PATTERN"] } !/^[[:space:]]*#/ && index($0, p) > 0 { found = 1 } END { exit(found ? 0 : 1) }' "$file"; then
    fail "$label (unexpected pattern: $pattern in $file)"
  else
    pass "$label"
  fi
}

# 1) local/drill 默认：webhook -> 本地演练 sink
if expect_render local-default 0; then
  check_amtool local-default
  assert_contains "$STAGE/rendered/local-default.yml" "url: 'http://alert-sink:9099/alerts'" \
    "local-default uses local drill sink webhook"
  assert_not_contains "$STAGE/rendered/local-default.yml" "bookfriend-email" \
    "local-default has no email receiver"
fi

# 2) webhook + SMTP（带特殊字符 URL/口令、默认 STARTTLS）
if expect_render webhook-smtp 0 \
  BOOKFRIEND_ALERT_ENV=prod \
  "BOOKFRIEND_ALERT_WEBHOOK_URL=https://hooks.example.com/services/T000/B000/XYZ?x=1&y=2" \
  BOOKFRIEND_ALERT_SMTP_HOST=smtp.example.com \
  BOOKFRIEND_ALERT_SMTP_PORT=587 \
  BOOKFRIEND_ALERT_SMTP_FROM=alertmanager@example.com \
  "BOOKFRIEND_ALERT_SMTP_TO=oncall@example.com,ops@example.com" \
  BOOKFRIEND_ALERT_SMTP_USERNAME=mailer \
  "BOOKFRIEND_ALERT_SMTP_PASSWORD=p@ss&w0rd'"; then
  check_amtool webhook-smtp
  assert_contains "$STAGE/rendered/webhook-smtp.yml" \
    "url: 'https://hooks.example.com/services/T000/B000/XYZ?x=1&y=2'" \
    "webhook URL rendered literally (& preserved)"
  assert_contains "$STAGE/rendered/webhook-smtp.yml" \
    "to: 'oncall@example.com,ops@example.com'" "SMTP_TO rendered"
  assert_contains "$STAGE/rendered/webhook-smtp.yml" \
    "smarthost: 'smtp.example.com:587'" "SMTP smarthost rendered"
  assert_contains "$STAGE/rendered/webhook-smtp.yml" \
    "auth_password: 'p@ss&w0rd'''" "SMTP password single-quote escaped"
  assert_not_contains "$STAGE/rendered/webhook-smtp.yml" "require_tls: false" \
    "default SMTP uses STARTTLS (no require_tls: false)"
  assert_contains "$STAGE/rendered/webhook-smtp.yml" "receiver: 'bookfriend-email'" \
    "webhook+SMTP adds email routes"
fi

# 3) webhook only（prod 配置了真实 webhook）
if expect_render webhook-only 0 \
  BOOKFRIEND_ALERT_ENV=prod BOOKFRIEND_ALERT_WEBHOOK_URL=https://alerts.example.com/hook; then
  check_amtool webhook-only
  assert_contains "$STAGE/rendered/webhook-only.yml" "url: 'https://alerts.example.com/hook'" \
    "webhook-only URL rendered"
  assert_not_contains "$STAGE/rendered/webhook-only.yml" "bookfriend-email" \
    "webhook-only has no email receiver"
fi

# 4) SMTP only（prod 无 webhook、无认证、显式关闭 TLS）
if expect_render smtp-only 0 \
  BOOKFRIEND_ALERT_ENV=prod \
  BOOKFRIEND_ALERT_SMTP_HOST=127.0.0.1 \
  BOOKFRIEND_ALERT_SMTP_PORT=25 \
  BOOKFRIEND_ALERT_SMTP_FROM=alertmanager@example.com \
  BOOKFRIEND_ALERT_SMTP_TO=oncall@example.com \
  BOOKFRIEND_ALERT_SMTP_REQUIRE_TLS=false; then
  check_amtool smtp-only
  assert_contains "$STAGE/rendered/smtp-only.yml" "require_tls: false" \
    "SMTP_REQUIRE_TLS=false renders require_tls: false"
  assert_not_contains "$STAGE/rendered/smtp-only.yml" "bookfriend-webhook" \
    "smtp-only removes webhook receiver/routes"
  assert_not_contains "$STAGE/rendered/smtp-only.yml" "auth_username" \
    "smtp-only without credentials omits auth"
fi

# 5) prod 显式允许无接收端：UI-only + WARN
if expect_render prod-ui-only 0 BOOKFRIEND_ALERT_ENV=prod BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=1; then
  check_amtool prod-ui-only
  assert_contains "$STAGE/rendered/prod-ui-only.yml" "mode=ui-only" "ui-only rendered mode"
  assert_not_contains "$STAGE/rendered/prod-ui-only.yml" "bookfriend-webhook" \
    "ui-only removes webhook receiver/routes"
  assert_contains "$STAGE/rendered/prod-ui-only.err" "WARN: no external notification receiver configured" \
    "ui-only prints explicit WARN on stderr"
fi

# 6) 负向：prod 未配置 receiver 且未显式降级 -> 必须失败
if expect_render prod-missing-receiver 2 BOOKFRIEND_ALERT_ENV=prod; then
  assert_contains "$STAGE/rendered/prod-missing-receiver.err" "BOOKFRIEND_ALERT_WEBHOOK_URL is required in prod" \
    "prod missing receiver error explains required env"
fi
# 7) 负向：非法 webhook URL
if expect_render bad-url 2 BOOKFRIEND_ALERT_WEBHOOK_URL=ftp://bad; then
  assert_contains "$STAGE/rendered/bad-url.err" "must start with http:// or https://" "invalid URL rejected"
fi
# 8) 负向：SMTP 配置不完整（只有 host）
if expect_render smtp-partial 2 BOOKFRIEND_ALERT_SMTP_HOST=smtp.example.com; then
  assert_contains "$STAGE/rendered/smtp-partial.err" "BOOKFRIEND_ALERT_SMTP_FROM is empty" \
    "partial SMTP rejected with missing var"
fi
# 9) 负向：SMTP username 无 password
if expect_render smtp-user-only 2 \
  BOOKFRIEND_ALERT_SMTP_HOST=smtp.example.com \
  BOOKFRIEND_ALERT_SMTP_FROM=alertmanager@example.com \
  BOOKFRIEND_ALERT_SMTP_TO=oncall@example.com \
  BOOKFRIEND_ALERT_SMTP_USERNAME=mailer; then
  assert_contains "$STAGE/rendered/smtp-user-only.err" "BOOKFRIEND_ALERT_SMTP_PASSWORD is empty" \
    "SMTP username without password rejected"
fi

section "演练脚本参数校验"
check_exit() {
  local expected=$1 label=$2
  shift 2
  local rc=0
  if "$@" >/dev/null 2>&1; then rc=0; else rc=$?; fi
  if [[ "$rc" -eq "$expected" ]]; then
    pass "$label (exit=$rc)"
  else
    fail "$label (expected exit $expected, got $rc)"
  fi
}

DRILL_NOOP_DIR="$STAGE/drill-noop"
check_exit 0 "alert-drill.sh --help" bash scripts/alert-drill.sh --help
check_exit 2 "alert-drill.sh rejects unknown --mode" bash scripts/alert-drill.sh --mode bogus
check_exit 2 "alert-drill.sh rejects non-positive --fire-timeout" bash scripts/alert-drill.sh --fire-timeout 0
check_exit 2 "alert-drill.sh rejects malformed --alerts" bash scripts/alert-drill.sh --alerts 'bad name!'
check_exit 2 "alert-drill.sh --mode local fails clearly when binaries missing" \
  env PROMETHEUS_BIN=/nonexistent/prometheus ALERTMANAGER_BIN=/nonexistent/alertmanager \
  bash scripts/alert-drill.sh --mode local --evidence-dir "$DRILL_NOOP_DIR"
if [[ -n "$PYTHON_BIN" ]]; then
  check_exit 2 "alert-drill-check.py rejects unknown alert name" \
    "$PYTHON_BIN" scripts/alert-drill-check.py --prom-url http://127.0.0.1:1 \
    --am-url http://127.0.0.1:1 --stub-url http://127.0.0.1:1 --alerts NotARealAlert \
    --evidence "$STAGE/drill-noop/bad.json"
  check_exit 2 "alert-drill-check.py rejects non-positive timeout" \
    "$PYTHON_BIN" scripts/alert-drill-check.py --prom-url http://127.0.0.1:1 \
    --am-url http://127.0.0.1:1 --stub-url http://127.0.0.1:1 --fire-timeout -1 \
    --evidence "$STAGE/drill-noop/bad2.json"
fi

section "Compose 结构校验"
compose_checked=0
if command -v docker >/dev/null 2>&1 && docker compose version >/dev/null 2>&1; then
  if docker compose -f docker-compose.yml --profile monitoring --profile alert-drill config -q; then
    pass "docker compose config -q (base + monitoring + alert-drill profiles)"
  else
    fail "docker compose config -q (base + profiles)"
  fi
  if env MYSQL_PASSWORD=dummy MYSQL_ROOT_PASSWORD=dummy GRAFANA_ADMIN_PASSWORD=dummy \
      BOOKFRIEND_JWT_SECRET=dummy BOOKFRIEND_INTERNAL_AUTH_SECRET=dummy \
      BOOKFRIEND_PAYMENT_CALLBACK_SECRET=dummy BOOKFRIEND_PAYMENT_CHANNEL_SECRET=dummy \
      BOOKFRIEND_GATEWAY_CORS_ALLOWED_ORIGINS=https://example.invalid \
      docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile monitoring config -q; then
    pass "docker compose config -q (base + prod overlay, dummy required env)"
  else
    fail "docker compose config -q (base + prod overlay)"
  fi
  compose_checked=1
fi
if [[ -n "$PYTHON_BIN" ]] && "$PYTHON_BIN" -c 'import yaml' >/dev/null 2>&1; then
  if "$PYTHON_BIN" - <<'PY'
import sys
import yaml

base = yaml.safe_load(open("docker-compose.yml", encoding="utf-8"))
prod = yaml.safe_load(open("docker-compose.prod.yml", encoding="utf-8"))
services = base["services"]

def require(condition, message):
    if not condition:
        print(f"FAIL: {message}", file=sys.stderr)
        sys.exit(1)

am = services.get("alertmanager")
require(am is not None, "alertmanager service missing")
require(am.get("profiles") == ["monitoring"], "alertmanager must be under monitoring profile")
require("127.0.0.1:9093:9093" in am.get("ports", []), "alertmanager must bind 127.0.0.1:9093")
require(am.get("image", "").startswith("prom/alertmanager:"), "alertmanager image should be prom/alertmanager")
require("./monitoring:/etc/alertmanager:ro" in am.get("volumes", []), "alertmanager must mount ./monitoring")
env = am.get("environment", {})
require("BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER" in env, "alertmanager env ALLOW_NO_RECEIVER missing")
require("BOOKFRIEND_ALERT_WEBHOOK_URL" in env, "alertmanager env WEBHOOK_URL missing")
sink = services.get("alert-sink")
require(sink is not None and sink.get("profiles") == ["alert-drill"], "alert-sink must be under alert-drill profile")
require("127.0.0.1:19099:9099" in sink.get("ports", []), "alert-sink must bind 127.0.0.1:19099")
require(services.get("alertmanager-drill", {}).get("profiles") == ["alert-drill"], "alertmanager-drill profile")
require(services.get("prometheus-drill", {}).get("profiles") == ["alert-drill"], "prometheus-drill profile")
prod_am = (prod.get("services", {}).get("alertmanager") or {}).get("environment", {})
require(prod_am.get("BOOKFRIEND_ALERT_ENV") == "prod", "prod overlay must set BOOKFRIEND_ALERT_ENV=prod")
require("BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER" in prod_am, "prod overlay must pass ALLOW_NO_RECEIVER")
prom = yaml.safe_load(open("monitoring/prometheus.yml", encoding="utf-8"))
targets = [t for ams in prom.get("alerting", {}).get("alertmanagers", []) for sc in ams.get("static_configs", []) for t in sc.get("targets", [])]
require("alertmanager:9093" in targets, "prometheus.yml alerting.alertmanagers must include alertmanager:9093")
require("/etc/prometheus/alerts.yml" in prom.get("rule_files", []), "prometheus.yml rule_files must keep alerts.yml")
print("compose structure ok")
PY
  then
    pass "PyYAML compose/monitoring structure assertions (alertmanager binding, profiles, env, prometheus alerting)"
  else
    fail "PyYAML compose/monitoring structure assertions"
  fi
  compose_checked=1
fi
if [[ "$compose_checked" == "0" ]]; then
  echo "[SKIP] compose structure checks (no docker compose / PyYAML available)"
fi

section "汇总"
echo "passed=$PASS_COUNT failed=$FAIL_COUNT"
if [[ "$FAIL_COUNT" -gt 0 ]]; then
  echo "ALERTING CHECKS FAILED" >&2
  exit 1
fi
echo "ALERTING CHECKS OK"
