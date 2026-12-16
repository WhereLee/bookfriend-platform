#!/usr/bin/env sh
# Alertmanager 容器入口：渲染配置 -> amtool 自检 -> 启动 Alertmanager。
# 镜像：prom/alertmanager:v0.27.0（busybox 基础，含 /bin/sh、/bin/amtool、/bin/alertmanager）。
# compose 中的 command 会作为参数追加在 --config.file 之后（如 --storage.path/--web.listen-address）。
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
out=${BOOKFRIEND_ALERT_OUTPUT:-/tmp/bookfriend-alertmanager.yml}

sh "$script_dir/render-alertmanager-config.sh" "$script_dir/alertmanager.yml" "$out"

amtool_bin=${BOOKFRIEND_AMTOOL_BIN:-/bin/amtool}
if [ ! -x "$amtool_bin" ]; then
  amtool_bin=$(command -v amtool 2>/dev/null || true)
fi
if [ -n "$amtool_bin" ] && [ -x "$amtool_bin" ]; then
  "$amtool_bin" check-config "$out" || {
    echo "[alertmanager-entrypoint] ERROR: rendered Alertmanager config failed amtool check-config" >&2
    exit 1
  }
else
  echo "[alertmanager-entrypoint] WARN: amtool not found in image; skipping check-config self-check" >&2
fi

alertmanager_bin=${BOOKFRIEND_ALERTMANAGER_BIN:-/bin/alertmanager}
if [ ! -x "$alertmanager_bin" ]; then
  alertmanager_bin=$(command -v alertmanager 2>/dev/null || true)
fi
if [ -z "$alertmanager_bin" ]; then
  echo "[alertmanager-entrypoint] ERROR: alertmanager binary not found" >&2
  exit 1
fi

exec "$alertmanager_bin" --config.file="$out" "$@"
