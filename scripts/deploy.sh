#!/usr/bin/env bash
# 生产发布门禁：哈希校验 -> preflight -> 备份 -> 构建 -> 健康检查 -> smoke -> 对账/指标 -> 失败回滚指引。
# 需要事先把构建好的 jar 上传到各模块 target/ 目录；本脚本不编译 Java。
set -Eeuo pipefail
cd "$(dirname "$0")/.."

usage() {
  cat <<'EOF'
usage: scripts/deploy.sh [--dry-run] [--with-mockpay]

env:
  BOOKFRIEND_CORE_JAR_SHA256      required; expected sha256 of foundation-app-core jar
  BOOKFRIEND_GATEWAY_JAR_SHA256   required; expected sha256 of foundation-app-gateway jar
  BOOKFRIEND_MOCKPAY_JAR_SHA256   required with --with-mockpay
  EXPECT_UPSTREAM                 compose-smoke expected upstream status (default 404)
  BOOKFRIEND_DEPLOY_AUTO_ROLLBACK 1 = automatically restore previous images on failure
  BOOKFRIEND_COMPOSE_PROJECT      compose project name (default bookfriend-platform)
  BOOKFRIEND_BACKUP_DIR           backup root (default /var/backups/bookfriend)

example:
  BOOKFRIEND_CORE_JAR_SHA256=<sha> BOOKFRIEND_GATEWAY_JAR_SHA256=<sha> \
    EXPECT_UPSTREAM=404 bash scripts/deploy.sh
EOF
}

dry_run=0
with_mockpay=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run) dry_run=1 ;;
    --with-mockpay) with_mockpay=1 ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
  shift
done

project="${BOOKFRIEND_COMPOSE_PROJECT:-bookfriend-platform}"
backup_root="${BOOKFRIEND_BACKUP_DIR:-/var/backups/bookfriend}"
compose=(docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile apps)
core_jar="foundation-app-core/target/foundation-app-core-0.1.0-SNAPSHOT.jar"
gateway_jar="foundation-app-gateway/target/foundation-app-gateway-0.1.0-SNAPSHOT.jar"
mockpay_jar="mock-payment/target/mock-payment-0.1.0-SNAPSHOT.jar"
service_list=(commerce-core quota-gateway)
failed_step="precheck"
can_rollback=0
backup_dir=""
commit_before=""
stamp=$(date +%Y%m%d-%H%M%S)
pre_core_tag="bookfriend-platform-commerce-core:pre-deploy-$stamp"
pre_gateway_tag="bookfriend-platform-quota-gateway:pre-deploy-$stamp"
pre_mockpay_tag="bookfriend-platform-mock-payment:pre-deploy-$stamp"

print_rollback() {
  echo "---- rollback ----" >&2
  if [[ "$can_rollback" == "1" ]]; then
    echo "previous commit: ${commit_before}" >&2
    echo "  docker image tag ${pre_core_tag} bookfriend-platform-commerce-core:latest" >&2
    echo "  docker image tag ${pre_gateway_tag} bookfriend-platform-quota-gateway:latest" >&2
    if [[ "$with_mockpay" == "1" ]]; then
      echo "  docker image tag ${pre_mockpay_tag} bookfriend-platform-mock-payment:latest" >&2
    fi
    echo "  ${compose[*]} up -d --no-deps ${service_list[*]}" >&2
  else
    echo "no images were replaced; nothing to roll back." >&2
  fi
  if [[ -n "$backup_dir" ]]; then
    echo "backup: ${backup_dir} (restore only if data rollback is required)" >&2
    echo "  bash scripts/restore.sh ${backup_dir}" >&2
  fi
}

auto_rollback() {
  if [[ "${BOOKFRIEND_DEPLOY_AUTO_ROLLBACK:-0}" != "1" || "$can_rollback" != "1" ]]; then
    return 0
  fi
  echo "auto rollback: restoring previous images..." >&2
  docker image tag "$pre_core_tag" bookfriend-platform-commerce-core:latest || true
  docker image tag "$pre_gateway_tag" bookfriend-platform-quota-gateway:latest || true
  if [[ "$with_mockpay" == "1" ]]; then
    docker image tag "$pre_mockpay_tag" bookfriend-platform-mock-payment:latest || true
  fi
  "${compose[@]}" up -d --no-deps "${service_list[@]}" || true
}

die() {
  echo "$*" >&2
  print_rollback
  auto_rollback
  exit 1
}

on_error() {
  local code=$?
  trap - ERR
  echo "DEPLOY FAILED step=${failed_step} exit=${code}" >&2
  print_rollback
  auto_rollback
  exit "$code"
}
trap on_error ERR

step() {
  failed_step="$1"
  shift
  echo "== ${failed_step} =="
  "$@"
}

wait_healthy() {
  local service="$1" timeout="${2:-120}" elapsed=0 status=missing container="${project}-${1}-1"
  while (( elapsed < timeout )); do
    status=$(docker inspect --format '{{.State.Health.Status}}' "$container" 2>/dev/null || echo missing)
    if [[ "$status" == "healthy" ]]; then
      echo "${service} healthy after ${elapsed}s"
      return 0
    fi
    sleep 2
    elapsed=$((elapsed + 2))
  done
  echo "${service} not healthy after ${timeout}s (last=${status})" >&2
  return 1
}

mysql_query() {
  "${compose[@]}" exec -T mysql sh -c '
    mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B foundation -e "$1"
  ' sh "$1"
}

failed_step="precheck"
for command in docker git sha256sum curl jq; do
  command -v "$command" >/dev/null || die "missing required command: $command"
done
[[ -z "$(git status --porcelain)" ]] || die "working tree is dirty; commit/stash before deploy"
commit_before=$(git rev-parse --short HEAD)
[[ -f "$core_jar" ]] || die "missing core jar: $core_jar"
[[ -f "$gateway_jar" ]] || die "missing gateway jar: $gateway_jar"
expected_core="${BOOKFRIEND_CORE_JAR_SHA256:-}"
expected_gateway="${BOOKFRIEND_GATEWAY_JAR_SHA256:-}"
[[ -n "$expected_core" ]] || die "BOOKFRIEND_CORE_JAR_SHA256 is required"
[[ -n "$expected_gateway" ]] || die "BOOKFRIEND_GATEWAY_JAR_SHA256 is required"
actual_core=$(sha256sum "$core_jar" | awk '{print $1}')
actual_gateway=$(sha256sum "$gateway_jar" | awk '{print $1}')
[[ "$actual_core" == "$expected_core" ]] || die "core jar sha256 mismatch: $actual_core"
[[ "$actual_gateway" == "$expected_gateway" ]] || die "gateway jar sha256 mismatch: $actual_gateway"
if [[ "$with_mockpay" == "1" ]]; then
  [[ -f "$mockpay_jar" ]] || die "missing mockpay jar: $mockpay_jar"
  expected_mockpay="${BOOKFRIEND_MOCKPAY_JAR_SHA256:-}"
  [[ -n "$expected_mockpay" ]] || die "BOOKFRIEND_MOCKPAY_JAR_SHA256 is required with --with-mockpay"
  [[ "$(sha256sum "$mockpay_jar" | awk '{print $1}')" == "$expected_mockpay" ]] || die "mockpay jar sha256 mismatch"
  service_list=(mock-payment "${service_list[@]}")
fi
echo "commit_before=${commit_before} core_sha=${actual_core} gateway_sha=${actual_gateway}"

step "git-pull" git pull --ff-only
echo "commit=${commit_before} -> $(git rev-parse --short HEAD)"

failed_step="tag-previous-images"
if docker image inspect bookfriend-platform-commerce-core:latest >/dev/null 2>&1; then
  docker tag bookfriend-platform-commerce-core:latest "$pre_core_tag"
fi
if docker image inspect bookfriend-platform-quota-gateway:latest >/dev/null 2>&1; then
  docker tag bookfriend-platform-quota-gateway:latest "$pre_gateway_tag"
fi
if [[ "$with_mockpay" == "1" ]] && docker image inspect bookfriend-platform-mock-payment:latest >/dev/null 2>&1; then
  docker tag bookfriend-platform-mock-payment:latest "$pre_mockpay_tag"
fi
can_rollback=1
echo "rollback tags: ${pre_core_tag} ${pre_gateway_tag}"

step "preflight" bash scripts/preflight-migration.sh

if [[ "$dry_run" == "1" ]]; then
  echo "dry-run ok: preflight and jar hashes verified; would backup, build ${service_list[*]}, restart with health/smoke/recon/metrics checks."
  exit 0
fi

failed_step="backup"
bash scripts/backup.sh
backup_dir=$(ls -dt "${backup_root}"/[0-9]* 2>/dev/null | head -1 || true)
[[ -n "$backup_dir" ]] || die "backup directory not found under ${backup_root}"
(cd "$backup_dir" && sha256sum -c SHA256SUMS >/dev/null)
echo "backup=${backup_dir} checksum=ok"

failed_step="build-images"
"${compose[@]}" build "${service_list[@]}" 2>&1 | tail -n 12

if [[ "$with_mockpay" == "1" ]]; then
  failed_step="up-mock-payment"
  "${compose[@]}" up -d --no-deps mock-payment 2>&1 | tail -n 4
  wait_healthy mock-payment 120
fi

failed_step="up-commerce-core"
"${compose[@]}" up -d --no-deps commerce-core 2>&1 | tail -n 4
wait_healthy commerce-core 120

failed_step="up-quota-gateway"
"${compose[@]}" up -d --no-deps quota-gateway 2>&1 | tail -n 4
wait_healthy quota-gateway 120

step "post-preflight" bash scripts/preflight-migration.sh

failed_step="smoke"
EXPECT_UPSTREAM="${EXPECT_UPSTREAM:-404}" bash scripts/compose-smoke.sh 2>&1 | tail -n 8

failed_step="recon-check"
if [[ "$(mysql_query "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'mockpay_recon_reports';")" == "1" ]]; then
  mockpay_latest=$(mysql_query "SELECT COALESCE((SELECT status FROM mockpay_recon_reports ORDER BY id DESC LIMIT 1), 'NONE');")
  echo "mockpay_recon_latest=${mockpay_latest}"
  [[ "$mockpay_latest" != "MISMATCH" ]] || die "latest mockpay reconciliation is MISMATCH"
fi
if [[ "$(mysql_query "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name = 'recon_reports';")" == "1" ]]; then
  recon_latest=$(mysql_query "SELECT COALESCE((SELECT status FROM recon_reports ORDER BY id DESC LIMIT 1), 'NONE');")
  echo "recon_latest=${recon_latest}"
  [[ "$recon_latest" != "MISMATCH" ]] || die "latest reconciliation report is MISMATCH"
fi

failed_step="prometheus-check"
if curl -fsS --max-time 3 http://127.0.0.1:9090/-/ready >/dev/null 2>&1; then
  targets_down=$(curl -fsS --get http://127.0.0.1:9090/api/v1/query --data-urlencode 'query=up' | jq -r '[.data.result[] | select(.value[1] != "1")] | length')
  firing=$(curl -fsS --get http://127.0.0.1:9090/api/v1/query --data-urlencode 'query=ALERTS{alertstate="firing"}' | jq -r '.data.result | length')
  echo "prometheus_targets_down=${targets_down} firing_alerts=${firing}"
  [[ "$targets_down" == "0" ]] || die "Prometheus has down targets"
else
  echo "Prometheus not reachable at 127.0.0.1:9090; skipped metrics gate"
fi

echo "DEPLOY OK commit=$(git rev-parse --short HEAD) backup=${backup_dir} rollback_tags=${pre_core_tag},${pre_gateway_tag}"
