#!/usr/bin/env bash
# Bookfriend 告警端到端演练：Prometheus firing -> Alertmanager -> webhook sink -> resolved。
#
# 两种模式：
#   --mode compose  在隔离 compose 项目（默认 bookfriend-alert-drill）启动 alert-drill profile：
#                   alert-sink（webhook sink + 合成指标源）、alertmanager-drill、prometheus-drill。
#                   不触碰生产 alertmanager/prometheus，不向真实接收端外发；需要 Docker Compose v2。
#   --mode local    不依赖 Docker：用本机 prometheus / alertmanager 二进制 + 本机 Python 运行同一套
#                   配置（monitoring/alertmanager.yml、monitoring/prometheus-drill.yml、alerts.yml）。
#                   需要 PROMETHEUS_BIN / ALERTMANAGER_BIN / PYTHON_BIN（或 PATH 中的 prometheus/alertmanager/python3）。
#
# 演练内容（默认 7 个告警，约 5–7 分钟；可用 --alerts 选择）：
#   PaymentCallbackInboxDead(1m)、MockPayReconMismatch(1m)、RedisCircuitOpen(1m)、
#   RefundUnknownAged(2m)、BackupFailed(2m)、QuotaExpiredUnreported(5m)、QuotaUnbilledUsers(5m)；
#   --alerts all 额外包含慢用例 BackupStale(10m) 与 QuotaUnbilledAged(10m)。
#   脚本注入指标 -> 等待真实告警规则 firing -> Alertmanager webhook -> 校验 payload -> 注入恢复 ->
#   等待 resolved webhook -> 确认 Prometheus/Alertmanager 状态恢复 -> 记录通知延迟并写证据 JSON。
#
# 证据与日志：默认写到 .alert-drill/（已 gitignore）：
#   .alert-drill/alert-drill-<时间戳>.json   结构化证据（含延迟、payload 摘要/原始 webhook、校验项）
#   .alert-drill/run-<时间戳>/                local 模式配置文件与进程日志
#
# 用法示例：
#   bash scripts/alert-drill.sh --mode compose
#   PROMETHEUS_BIN=/path/prometheus ALERTMANAGER_BIN=/path/alertmanager AMTOOL_BIN=/path/amtool \
#     PYTHON_BIN=python bash scripts/alert-drill.sh --mode local
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT"

MODE=compose
ALERTS=default
FIRE_TIMEOUT=480
RESOLVE_TIMEOUT=300
KEEP=0
EVIDENCE_DIR="${BOOKFRIEND_ALERT_DRILL_DIR:-$ROOT/.alert-drill}"
DRILL_PROJECT="${BOOKFRIEND_ALERT_DRILL_PROJECT:-bookfriend-alert-drill}"
LABEL="${BOOKFRIEND_ALERT_DRILL_LABEL:-}"

DRILL_PROM_PORT="${DRILL_PROM_PORT:-19090}"
DRILL_AM_PORT="${DRILL_AM_PORT:-19093}"
DRILL_SINK_PORT="${DRILL_SINK_PORT:-19099}"

PROMETHEUS_BIN="${PROMETHEUS_BIN:-prometheus}"
ALERTMANAGER_BIN="${ALERTMANAGER_BIN:-alertmanager}"
AMTOOL_BIN="${AMTOOL_BIN:-amtool}"
PROMTOOL_BIN="${PROMTOOL_BIN:-promtool}"
PYTHON_BIN="${PYTHON_BIN:-}"

COMMON_ARGS=()
COMPOSE=()
WORK=""
PROM_PID=""
AM_PID=""
SINK_PID=""

usage() {
  cat <<'EOF'
Bookfriend 告警端到端演练：Prometheus firing -> Alertmanager -> webhook sink -> resolved。

两种模式：
  --mode compose  隔离 compose 项目（默认 bookfriend-alert-drill）启动 alert-drill profile：
                  alert-sink、alertmanager-drill、prometheus-drill；不触碰生产 alertmanager/prometheus，
                  不向真实接收端外发；需要 Docker Compose v2。
  --mode local    不依赖 Docker：用本机 prometheus/alertmanager 二进制 + 本机 Python 运行同一套配置。
                  需要 PROMETHEUS_BIN / ALERTMANAGER_BIN / PYTHON_BIN（或 PATH 中可执行文件）。

默认演练 7 个告警（约 5–7 分钟）：PaymentCallbackInboxDead、MockPayReconMismatch、RedisCircuitOpen、
RefundUnknownAged、BackupFailed、QuotaExpiredUnreported、QuotaUnbilledUsers；
--alerts all 额外包含慢用例 BackupStale(10m)/QuotaUnbilledAged(10m)，也可用逗号指定子集。
证据（延迟、payload、校验项）写到 .alert-drill/alert-drill-<时间戳>.json。

选项：
  --mode compose|local      运行模式（默认 compose）
  --alerts LIST             default | all | 逗号分隔告警名（默认 default，约 5–7 分钟）
  --fire-timeout SECONDS    等待 firing webhook 的超时（默认 480）
  --resolve-timeout SECONDS 等待 resolved webhook 的超时（默认 300）
  --evidence-dir DIR        证据/日志目录（默认 .alert-drill，或 BOOKFRIEND_ALERT_DRILL_DIR）
  --label TEXT              写入证据的标签（如 local-win / prod-dryrun）
  --keep                    结束后保留进程/容器（默认清理；compose 用 -p 隔离项目）
  -h, --help                显示本帮助

环境变量：
  PROMETHEUS_BIN / ALERTMANAGER_BIN / AMTOOL_BIN / PROMTOOL_BIN / PYTHON_BIN（local 模式）
  DRILL_PROM_PORT / DRILL_AM_PORT / DRILL_SINK_PORT（仅 local 模式，默认 19090/19093/19099）
  BOOKFRIEND_ALERT_DRILL_DIR / BOOKFRIEND_ALERT_DRILL_PROJECT / BOOKFRIEND_ALERT_DRILL_LABEL
EOF
}

die() {
  echo "[alert-drill] ERROR: $*" >&2
  exit 2
}

info() {
  echo "[alert-drill] $*"
}

need_value() {
  [[ $# -ge 2 && -n "${2:-}" ]] || die "option $1 requires a value"
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode) need_value "$@"; MODE=$2; shift 2 ;;
    --alerts) need_value "$@"; ALERTS=$2; shift 2 ;;
    --fire-timeout) need_value "$@"; FIRE_TIMEOUT=$2; shift 2 ;;
    --resolve-timeout) need_value "$@"; RESOLVE_TIMEOUT=$2; shift 2 ;;
    --evidence-dir) need_value "$@"; EVIDENCE_DIR=$2; shift 2 ;;
    --label) need_value "$@"; LABEL=$2; shift 2 ;;
    --keep) KEEP=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown option: $1 (use --help)" ;;
  esac
done

case "$MODE" in
  compose|local) ;;
  *) die "--mode must be compose or local (got: $MODE)" ;;
esac
for pair in "FIRE_TIMEOUT:$FIRE_TIMEOUT" "RESOLVE_TIMEOUT:$RESOLVE_TIMEOUT"; do
  name=${pair%%:*}
  value=${pair#*:}
  [[ "$value" =~ ^[0-9]+$ && "$value" -gt 0 ]] || die "$name must be a positive integer (got: $value)"
done
[[ "$ALERTS" =~ ^[A-Za-z0-9_,]+$ ]] || die "--alerts must be default|all|comma-separated alert names (got: $ALERTS)"
[[ -n "$EVIDENCE_DIR" ]] || die "--evidence-dir must not be empty"
[[ -n "$LABEL" ]] || LABEL=$MODE

# 本地端口必须为数字；compose 模式端口由 compose 文件固定映射（127.0.0.1:19090/19093/19099）。
for port in "$DRILL_PROM_PORT" "$DRILL_AM_PORT" "$DRILL_SINK_PORT"; do
  [[ "$port" =~ ^[0-9]+$ ]] || die "drill ports must be numeric (got: $port)"
done
if [[ "$MODE" == "compose" ]]; then
  [[ "$DRILL_PROM_PORT" == "19090" && "$DRILL_AM_PORT" == "19093" && "$DRILL_SINK_PORT" == "19099" ]] ||
    die "port overrides are only supported with --mode local (compose drill ports are fixed at 19090/19093/19099)"
fi

if [[ -z "$PYTHON_BIN" ]]; then
  if command -v python3 >/dev/null 2>&1; then
    PYTHON_BIN=python3
  elif command -v python >/dev/null 2>&1; then
    PYTHON_BIN=python
  fi
fi

native_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -m "$1"
  else
    printf '%s' "$1"
  fi
}

require_bin() {
  local bin=$1 name=$2 hint=$3
  command -v "$bin" >/dev/null 2>&1 || die "$name binary not found: $bin ($hint)"
}

STAMP=$(date +%Y%m%d-%H%M%S)
mkdir -p "$EVIDENCE_DIR"
EVIDENCE_DIR=$(cd "$EVIDENCE_DIR" && pwd)
EVIDENCE_FILE="$EVIDENCE_DIR/alert-drill-$STAMP.json"
WORK="$EVIDENCE_DIR/run-$STAMP"
mkdir -p "$WORK"

PROM_URL="http://127.0.0.1:$DRILL_PROM_PORT"
AM_URL="http://127.0.0.1:$DRILL_AM_PORT"
STUB_URL="http://127.0.0.1:$DRILL_SINK_PORT"

wait_http() {
  local url=$1 name=$2 timeout=$3 pid=${4:-} deadline
  deadline=$(( $(date +%s) + timeout ))
  while [[ $(date +%s) -lt $deadline ]]; do
    if [[ -n "$pid" ]] && ! kill -0 "$pid" 2>/dev/null; then
      echo "[alert-drill] $name process exited before becoming ready" >&2
      return 1
    fi
    if curl -fsS -m 2 "$url" >/dev/null 2>&1; then
      return 0
    fi
    sleep 1
  done
  echo "[alert-drill] timeout waiting for $name at $url (${timeout}s)" >&2
  return 1
}

diagnostics() {
  if [[ "$MODE" == "compose" ]]; then
    info "drill stack status:"
    "${COMPOSE[@]}" ps 2>&1 || true
    info "drill stack logs (tail 40):"
    "${COMPOSE[@]}" logs --tail=40 alert-sink alertmanager-drill prometheus-drill 2>&1 || true
  else
    for log in alert-sink.log alertmanager.log prometheus.log; do
      if [[ -f "$WORK/$log" ]]; then
        info "---- $WORK/$log (tail 40) ----"
        tail -n 40 "$WORK/$log" 2>&1 || true
      fi
    done
  fi
}

cleanup() {
  if [[ "$MODE" == "compose" ]]; then
    if [[ "$KEEP" == "1" ]]; then
      info "keeping drill containers (project=$DRILL_PROJECT)"
      info "cleanup: docker compose -p $DRILL_PROJECT -f docker-compose.yml --profile alert-drill down -v --remove-orphans"
    else
      info "cleaning up isolated drill stack (project=$DRILL_PROJECT)"
      "${COMPOSE[@]}" down -v --remove-orphans --timeout 10 >/dev/null 2>&1 || true
    fi
  else
    if [[ "$KEEP" == "1" ]]; then
      info "keeping local processes: prometheus=$PROM_PID alertmanager=$AM_PID alert-sink=$SINK_PID"
      info "workdir=$WORK"
    else
      for pid in "$PROM_PID" "$AM_PID" "$SINK_PID"; do
        if [[ -n "$pid" ]]; then
          kill "$pid" 2>/dev/null || true
        fi
      done
      wait 2>/dev/null || true
    fi
  fi
}

on_exit() {
  local rc=$?
  if [[ $rc -ne 0 ]]; then
    info "drill failed (exit=$rc); collecting diagnostics" >&2
    diagnostics || true
  fi
  cleanup
  exit "$rc"
}
trap on_exit EXIT
trap 'exit 130' INT TERM

record_failure_evidence() {
  local reason=$1
  printf '{"tool":"scripts/alert-drill.sh","mode":"%s","label":"%s","passed":false,"error":"%s","started_evidence":"%s"}\n' \
    "$MODE" "$LABEL" "$reason" "$EVIDENCE_FILE" >"$EVIDENCE_FILE"
}

# ---------------- compose 模式 ----------------
setup_compose() {
  command -v docker >/dev/null 2>&1 || die "docker not found; install Docker or use --mode local"
  docker compose version >/dev/null 2>&1 || die "docker compose v2 is required for --mode compose"
  # -p 与 COMPOSE_PROJECT_NAME 双保险，覆盖 compose 文件顶层的 name: bookfriend-platform，
  # 确保演练栈/卷与生产项目完全隔离（尤其是 cleanup 的 down -v 只作用于演练项目）。
  COMPOSE=(env COMPOSE_PROJECT_NAME="$DRILL_PROJECT" docker compose -p "$DRILL_PROJECT" -f docker-compose.yml --profile alert-drill)
  info "starting isolated drill stack: project=$DRILL_PROJECT services=alert-sink,alertmanager-drill,prometheus-drill"
  if ! "${COMPOSE[@]}" up -d alert-sink alertmanager-drill prometheus-drill; then
    record_failure_evidence "compose up failed"
    die "failed to start drill stack; check 'docker compose -p $DRILL_PROJECT -f docker-compose.yml --profile alert-drill ps' and images"
  fi
  wait_http "$STUB_URL/healthz" "alert-sink" 90 || { record_failure_evidence "alert-sink not ready"; exit 1; }
  wait_http "$AM_URL/-/ready" "alertmanager-drill" 90 || { record_failure_evidence "alertmanager-drill not ready"; exit 1; }
  wait_http "$PROM_URL/-/ready" "prometheus-drill" 90 || { record_failure_evidence "prometheus-drill not ready"; exit 1; }
}

# ---------------- local 模式 ----------------
setup_local() {
  require_bin "$PROMETHEUS_BIN" "prometheus" "set PROMETHEUS_BIN"
  require_bin "$ALERTMANAGER_BIN" "alertmanager" "set ALERTMANAGER_BIN"
  [[ -n "$PYTHON_BIN" ]] || die "python3/python not found (required for --mode local; set PYTHON_BIN)"
  command -v "$PYTHON_BIN" >/dev/null 2>&1 || die "PYTHON_BIN not executable: $PYTHON_BIN"

  mkdir -p "$WORK/am-data" "$WORK/prom-data"
  info "rendering alertmanager config (drill webhook -> $STUB_URL/alerts)"
  BOOKFRIEND_ALERT_ENV=drill BOOKFRIEND_ALERT_WEBHOOK_URL="$STUB_URL/alerts" \
    BOOKFRIEND_ALERT_ALLOW_NO_RECEIVER=0 \
    sh monitoring/render-alertmanager-config.sh monitoring/alertmanager.yml "$WORK/alertmanager.yml" \
    >"$WORK/render.log" 2>&1 || { cat "$WORK/render.log" >&2; record_failure_evidence "render alertmanager config failed"; exit 1; }
  cat "$WORK/render.log"
  if command -v "$AMTOOL_BIN" >/dev/null 2>&1; then
    "$AMTOOL_BIN" check-config "$(native_path "$WORK/alertmanager.yml")" || { record_failure_evidence "amtool check-config failed"; exit 1; }
  else
    info "amtool not found ($AMTOOL_BIN); skipping rendered config check"
  fi

  local rule_path
  rule_path=$(native_path "$ROOT/monitoring/alerts.yml")
  sed -e "s|/etc/prometheus/alerts.yml|$rule_path|g" \
      -e "s|alertmanager-drill:9093|127.0.0.1:$DRILL_AM_PORT|g" \
      -e "s|alert-sink:9099|127.0.0.1:$DRILL_SINK_PORT|g" \
      monitoring/prometheus-drill.yml >"$WORK/prometheus.yml"
  if command -v "$PROMTOOL_BIN" >/dev/null 2>&1; then
    "$PROMTOOL_BIN" check config "$(native_path "$WORK/prometheus.yml")" >"$WORK/promtool-check.log" 2>&1 ||
      { cat "$WORK/promtool-check.log" >&2; record_failure_evidence "promtool check config failed"; exit 1; }
  fi

  info "starting local alert-sink on 127.0.0.1:$DRILL_SINK_PORT"
  "$PYTHON_BIN" monitoring/alert-sink.py --bind 127.0.0.1 --port "$DRILL_SINK_PORT" >"$WORK/alert-sink.log" 2>&1 &
  SINK_PID=$!
  info "starting local alertmanager on 127.0.0.1:$DRILL_AM_PORT"
  BOOKFRIEND_ALERT_ENV=drill BOOKFRIEND_ALERT_WEBHOOK_URL="$STUB_URL/alerts" \
    "$ALERTMANAGER_BIN" \
      --config.file="$(native_path "$WORK/alertmanager.yml")" \
      --storage.path="$(native_path "$WORK/am-data")" \
      --web.listen-address="127.0.0.1:$DRILL_AM_PORT" \
      --cluster.listen-address= >"$WORK/alertmanager.log" 2>&1 &
  AM_PID=$!
  info "starting local prometheus on 127.0.0.1:$DRILL_PROM_PORT"
  "$PROMETHEUS_BIN" \
    --config.file="$(native_path "$WORK/prometheus.yml")" \
    --storage.tsdb.path="$(native_path "$WORK/prom-data")" \
    --storage.tsdb.retention.time=1d \
    --web.listen-address="127.0.0.1:$DRILL_PROM_PORT" >"$WORK/prometheus.log" 2>&1 &
  PROM_PID=$!

  wait_http "$STUB_URL/healthz" "alert-sink" 60 "$SINK_PID" || { record_failure_evidence "alert-sink not ready"; exit 1; }
  wait_http "$AM_URL/-/ready" "alertmanager" 60 "$AM_PID" || { record_failure_evidence "alertmanager not ready"; exit 1; }
  wait_http "$PROM_URL/-/ready" "prometheus" 90 "$PROM_PID" || { record_failure_evidence "prometheus not ready"; exit 1; }
}

COMMON_ARGS=(
  --mode "$MODE"
  --label "$LABEL"
  --prom-url "$PROM_URL"
  --am-url "$AM_URL"
  --stub-url "$STUB_URL"
  --alerts "$ALERTS"
  --fire-timeout "$FIRE_TIMEOUT"
  --resolve-timeout "$RESOLVE_TIMEOUT"
)

info "mode=$MODE alerts=$ALERTS fire_timeout=${FIRE_TIMEOUT}s resolve_timeout=${RESOLVE_TIMEOUT}s"
info "evidence=$EVIDENCE_FILE work=$WORK"

if [[ "$MODE" == "compose" ]]; then
  setup_compose
else
  setup_local
fi

if [[ -n "$PYTHON_BIN" ]]; then
  "$PYTHON_BIN" scripts/alert-drill-check.py "${COMMON_ARGS[@]}" --evidence "$EVIDENCE_FILE"
else
  [[ "$MODE" == "compose" ]] || die "python3/python not found; set PYTHON_BIN for --mode local"
  info "host python not found; running verifier in python:3.13-alpine (--network host)"
  docker run --rm --network host \
    -v "$ROOT/scripts:/scripts:ro" \
    -v "$EVIDENCE_DIR:/evidence" \
    python:3.13-alpine python /scripts/alert-drill-check.py \
      "${COMMON_ARGS[@]}" --evidence "/evidence/$(basename "$EVIDENCE_FILE")"
fi

info "drill completed; evidence=$EVIDENCE_FILE"
