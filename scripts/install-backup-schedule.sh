#!/usr/bin/env bash
# 安装/卸载服务器定时备份与恢复演练（systemd timer 默认；--mode cron 使用 /etc/cron.d）。
# 不写密钥：/etc/bookfriend/backup.env 仅放非密钥配置；生产密钥仍在仓库根 .env。
set -Eeuo pipefail
cd "$(dirname "$0")/.."
umask 022
REPO_ROOT="$(pwd)"
source scripts/lib/backup-lib.sh

usage() {
  cat <<'EOF'
usage: install-backup-schedule.sh [options]

options:
  --mode systemd|cron     定时方式（默认 systemd）
  --repo-dir <dir>        生产仓库目录（默认当前仓库根目录）
  --env-file <path>       非密钥环境文件（默认 /etc/bookfriend/backup.env）
  --root <prefix>         安装根前缀（默认 /；仅测试/打包用，设置后不调用 systemctl）
  --no-start              仅 enable timer，不立即 start
  --dry-run               只打印将执行的操作
  --uninstall             卸载单元/cron 文件（保留 env 与备份数据）
  -h, --help

安装内容：
  systemd: /etc/systemd/system/bookfriend-{backup,restore-drill}.{service,timer}
  cron:    /etc/cron.d/bookfriend-backup
  公共:    <env-file>（不存在时从 deploy/backup.env.example 复制，600）
           /var/backups/bookfriend/{metrics,logs}（metrics 755 供 node-exporter textfile 读取）
EOF
}

mode="systemd"
repo_dir="$REPO_ROOT"
env_file="/etc/bookfriend/backup.env"
root_prefix=""
no_start=0
dry_run=0
uninstall=0
while [[ $# -gt 0 ]]; do
  case "$1" in
    --mode) mode="${2:-}"; shift 2 ;;
    --repo-dir) repo_dir="${2:-}"; shift 2 ;;
    --env-file) env_file="${2:-}"; shift 2 ;;
    --root) root_prefix="${2:-}"; shift 2 ;;
    --no-start) no_start=1; shift ;;
    --dry-run) dry_run=1; shift ;;
    --uninstall) uninstall=1; shift ;;
    -h|--help) usage; exit 0 ;;
    *) echo "unknown argument: $1" >&2; usage >&2; exit 2 ;;
  esac
done
case "$mode" in
  systemd|cron) ;;
  *) echo "--mode must be systemd or cron" >&2; exit 2 ;;
esac
while [[ "$root_prefix" == */ && "$root_prefix" != "/" ]]; do
  root_prefix="${root_prefix%/}"
done
if [[ "$root_prefix" == "/" ]]; then
  root_prefix=""
fi
if [[ "$root_prefix" == "" ]]; then
  real_root=1
else
  real_root=0
fi
if [[ "$env_file" != /* ]]; then
  echo "--env-file must be an absolute path" >&2
  exit 2
fi
if [[ ! -d "$repo_dir" || ! -f "$repo_dir/scripts/backup.sh" ]]; then
  echo "--repo-dir does not look like a bookfriend-platform checkout: $repo_dir" >&2
  exit 2
fi
repo_dir="$(cd "$repo_dir" && pwd)"

R="$root_prefix"
systemd_dir="$R/etc/systemd/system"
cron_dir="$R/etc/cron.d"
env_target="$R$env_file"
env_dir="$(dirname "$env_target")"
backup_root_target="$R/var/backups/bookfriend"
metrics_dir="$backup_root_target/metrics"
logs_dir="$backup_root_target/logs"

sed_escape() {
  printf '%s' "$1" | sed -e 's/[&|\\]/\\&/g'
}

render_file() {
  local src="$1" dest="$2"
  local repo_esc env_esc
  repo_esc="$(sed_escape "$repo_dir")"
  env_esc="$(sed_escape "$env_file")"
  if (( dry_run == 1 )); then
    echo "[dry-run] render $src -> $dest (repo=$repo_dir env=$env_file)"
    return 0
  fi
  mkdir -p "$(dirname "$dest")"
  sed -e "s|/root/workspace/bookfriend-platform|$repo_esc|g" \
      -e "s|/etc/bookfriend/backup.env|$env_esc|g" \
      "$src" >"$dest"
  chmod 644 "$dest"
}

do_uninstall() {
  if [[ "$mode" == "systemd" ]]; then
    if (( real_root == 1 )) && command -v systemctl >/dev/null 2>&1; then
      if (( dry_run == 1 )); then
        echo "[dry-run] systemctl disable --now bookfriend-backup.timer bookfriend-restore-drill.timer"
      else
        systemctl disable --now bookfriend-backup.timer bookfriend-restore-drill.timer 2>/dev/null || true
      fi
    fi
    for unit in bookfriend-backup.service bookfriend-backup.timer bookfriend-restore-drill.service bookfriend-restore-drill.timer; do
      if (( dry_run == 1 )); then
        echo "[dry-run] rm -f $systemd_dir/$unit"
      else
        rm -f "$systemd_dir/$unit"
      fi
    done
    if (( real_root == 1 )) && command -v systemctl >/dev/null 2>&1 && (( dry_run == 0 )); then
      systemctl daemon-reload || true
    fi
  else
    if (( dry_run == 1 )); then
      echo "[dry-run] rm -f $cron_dir/bookfriend-backup"
    else
      rm -f "$cron_dir/bookfriend-backup"
    fi
  fi
  echo "uninstalled bookfriend $mode schedule units."
  echo "kept: $env_target (non-secret config), $backup_root_target (backups/metrics/logs)"
  echo "如果切换到另一种模式，请重新运行安装脚本（--mode systemd|cron）。"
}

if (( uninstall == 1 )); then
  do_uninstall
  exit 0
fi

if (( dry_run == 0 )); then
  mkdir -p "$env_dir"
  chmod 700 "$env_dir"
fi

# env 文件（不覆盖已有配置）
if [[ -f "$env_target" ]]; then
  echo "keep existing env file: $env_target"
else
  if (( dry_run == 1 )); then
    echo "[dry-run] install -m 600 deploy/backup.env.example $env_target"
  else
    cp deploy/backup.env.example "$env_target"
    chmod 600 "$env_target"
    echo "installed env file: $env_target (请按需编辑 BOOKFRIEND_BACKUP_REMOTE 等；不要写密钥)"
  fi
fi

# 指标/日志目录：metrics 必须 755，node-exporter 以 nobody 读取 textfile
if (( dry_run == 1 )); then
  echo "[dry-run] mkdir -p $metrics_dir (755) $logs_dir (700)"
else
  mkdir -p "$metrics_dir" "$logs_dir"
  chmod 755 "$backup_root_target" "$metrics_dir" 2>/dev/null || true
  chmod 700 "$logs_dir" 2>/dev/null || true
  echo "prepared metrics dir: $metrics_dir (755)"
fi

if [[ "$mode" == "systemd" ]]; then
  for unit in bookfriend-backup.service bookfriend-backup.timer bookfriend-restore-drill.service bookfriend-restore-drill.timer; do
    render_file "deploy/systemd/$unit" "$systemd_dir/$unit"
  done
  if (( real_root == 1 )); then
    if command -v systemctl >/dev/null 2>&1; then
      if (( dry_run == 1 )); then
        echo "[dry-run] systemctl daemon-reload"
        echo "[dry-run] systemctl enable$([[ "$no_start" == "1" ]] && echo "" || echo " --now") bookfriend-backup.timer bookfriend-restore-drill.timer"
      else
        systemctl daemon-reload
        if [[ "$no_start" == "1" ]]; then
          systemctl enable bookfriend-backup.timer bookfriend-restore-drill.timer
        else
          systemctl enable --now bookfriend-backup.timer bookfriend-restore-drill.timer
        fi
        systemctl list-timers 'bookfriend-*' --all --no-pager || true
      fi
    else
      echo "warning: systemctl not found; unit files installed but not enabled" >&2
    fi
  else
    echo "[root-prefix] skip systemctl; unit files rendered under $systemd_dir"
  fi
  echo
  echo "next steps:"
  echo "  1) edit $env_file (keep COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml; BOOKFRIEND_BACKUP_QUIESCE=1)"
  echo "  2) validate calendar: systemd-analyze calendar '*-*-* 03:00:00 Asia/Shanghai'"
  echo "  3) manual test: systemctl start bookfriend-backup.service && journalctl -u bookfriend-backup -n 80 --no-pager"
  echo "  4) verify: sha256sum -c <backup-dir>/SHA256SUMS; cat /var/backups/bookfriend/metrics/bookfriend_backup.prom; systemctl list-timers 'bookfriend-*'"
else
  render_file "deploy/cron/bookfriend-backup" "$cron_dir/bookfriend-backup"
  echo "[cron] installed $cron_dir/bookfriend-backup"
  echo "cron 模式用 shell source 读取 $env_file：含空格的值请加引号；不要写密钥。"
  echo "验证：cat /etc/cron.d/bookfriend-backup；tail -f /var/backups/bookfriend/logs/cron-backup.log"
fi
