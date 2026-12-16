#!/usr/bin/env bash
# install-backup-schedule.sh：systemd/cron 安装、渲染路径、env 模板、metrics 目录、卸载；--root 前缀避免触碰宿主。
set -euo pipefail
source "$(dirname "$0")/lib.sh"
cd "$REPO_ROOT"

installer="scripts/install-backup-schedule.sh"
root="$TEST_TMP/root"

# 1) dry-run 不写文件
out="$(bash "$installer" --root "$root" --dry-run 2>&1)"
assert_contains "$out" "[dry-run] render deploy/systemd/bookfriend-backup.service" "dry-run render"
assert_contains "$out" "[dry-run] install -m 600 deploy/backup.env.example" "dry-run env"
assert_no_file "$root/etc/systemd/system/bookfriend-backup.service"
assert_no_file "$root/etc/bookfriend/backup.env"

# 2) systemd 安装（--root：不调用 systemctl）
out="$(bash "$installer" --root "$root" 2>&1)"
assert_contains "$out" "skip systemctl" "root-prefix skip systemctl"
assert_file "$root/etc/systemd/system/bookfriend-backup.service"
assert_file "$root/etc/systemd/system/bookfriend-backup.timer"
assert_file "$root/etc/systemd/system/bookfriend-restore-drill.service"
assert_file "$root/etc/systemd/system/bookfriend-restore-drill.timer"
assert_contains "$(cat "$root/etc/systemd/system/bookfriend-backup.service")" "WorkingDirectory=$REPO_ROOT" "service repo dir rendered"
assert_contains "$(cat "$root/etc/systemd/system/bookfriend-backup.service")" "EnvironmentFile=/etc/bookfriend/backup.env" "service env file"
assert_contains "$(cat "$root/etc/systemd/system/bookfriend-backup.service")" "ExecStart=/usr/bin/env bash scripts/backup.sh" "service exec"
assert_contains "$(cat "$root/etc/systemd/system/bookfriend-backup.timer")" "OnCalendar=*-*-* 03:00:00 Asia/Shanghai" "backup calendar"
assert_contains "$(cat "$root/etc/systemd/system/bookfriend-backup.timer")" "Persistent=true" "persistent"
assert_contains "$(cat "$root/etc/systemd/system/bookfriend-restore-drill.timer")" "OnCalendar=Sun *-*-* 04:30:00 Asia/Shanghai" "drill calendar"
assert_contains "$(cat "$root/etc/systemd/system/bookfriend-restore-drill.service")" "ExecStart=/usr/bin/env bash scripts/restore-drill.sh" "drill exec"
assert_file "$root/etc/bookfriend/backup.env"
assert_contains "$(cat "$root/etc/bookfriend/backup.env")" "COMPOSE_FILE=docker-compose.yml:docker-compose.prod.yml" "env compose file"
assert_contains "$(cat "$root/etc/bookfriend/backup.env")" "BOOKFRIEND_BACKUP_QUIESCE=1" "env quiesce default"
assert_contains "$(cat "$root/etc/bookfriend/backup.env")" "BOOKFRIEND_BACKUP_METRICS_DIR=/var/backups/bookfriend/metrics" "env metrics dir"
assert_contains "$(cat "$root/etc/bookfriend/backup.env")" "BOOKFRIEND_BACKUP_REMOTE=rclone:oss:bookfriend-backups" "env remote example (commented)"
[[ -d "$root/var/backups/bookfriend/metrics" ]] || fail "metrics dir not created"
[[ -d "$root/var/backups/bookfriend/logs" ]] || fail "logs dir not created"
# 不写密钥：示例 env 不含密码/token 赋值
assert_not_contains "$(cat "$root/etc/bookfriend/backup.env")" "PASSWORD=" "env has no password"
assert_not_contains "$(cat "$root/etc/bookfriend/backup.env")" "SECRET=" "env has no secret"

# 3) compose node-exporter textfile 契约
compose_yml="$(cat docker-compose.yml)"
assert_contains "$compose_yml" "--collector.textfile.directory=/var/lib/node_exporter/textfile_collector" "compose textfile collector"
assert_contains "$compose_yml" "/var/backups/bookfriend/metrics:/var/lib/node_exporter/textfile_collector:ro" "compose metrics mount"

# 4) 已有 env 不覆盖
printf '# custom\nBOOKFRIEND_BACKUP_QUIESCE=0\n' >"$root/etc/bookfriend/backup.env"
out="$(bash "$installer" --root "$root" 2>&1)"
assert_contains "$out" "keep existing env file" "keep existing env"
assert_contains "$(cat "$root/etc/bookfriend/backup.env")" "BOOKFRIEND_BACKUP_QUIESCE=0" "existing env untouched"

# 5) 自定义 env 路径
root2="$TEST_TMP/root2"
out="$(bash "$installer" --root "$root2" --env-file /opt/bookfriend/backup.env 2>&1)"
assert_file "$root2/opt/bookfriend/backup.env"
assert_contains "$(cat "$root2/etc/systemd/system/bookfriend-backup.service")" "EnvironmentFile=/opt/bookfriend/backup.env" "custom env path rendered"

# 6) cron 模式安装与卸载
root3="$TEST_TMP/root3"
out="$(bash "$installer" --root "$root3" --mode cron 2>&1)"
assert_file "$root3/etc/cron.d/bookfriend-backup"
cron_content="$(cat "$root3/etc/cron.d/bookfriend-backup")"
assert_contains "$cron_content" "0 3 * * * root cd $REPO_ROOT" "cron backup line"
assert_contains "$cron_content" "30 4 * * 0 root cd $REPO_ROOT" "cron drill line"
assert_contains "$cron_content" ". /etc/bookfriend/backup.env" "cron sources env"
assert_no_file "$root3/etc/systemd/system/bookfriend-backup.service"
out="$(bash "$installer" --root "$root3" --mode cron --uninstall 2>&1)"
assert_contains "$out" "uninstalled bookfriend cron schedule" "cron uninstall output"
assert_no_file "$root3/etc/cron.d/bookfriend-backup"
assert_file "$root3/etc/bookfriend/backup.env"

# 7) systemd 卸载：单元删除，env/数据保留
out="$(bash "$installer" --root "$root" --uninstall 2>&1)"
assert_contains "$out" "kept:" "uninstall kept note"
assert_no_file "$root/etc/systemd/system/bookfriend-backup.service"
assert_no_file "$root/etc/systemd/system/bookfriend-backup.timer"
assert_no_file "$root/etc/systemd/system/bookfriend-restore-drill.service"
assert_no_file "$root/etc/systemd/system/bookfriend-restore-drill.timer"
assert_file "$root/etc/bookfriend/backup.env"
[[ -d "$root/var/backups/bookfriend/metrics" ]] || fail "metrics dir removed by uninstall"

# 8) 非法 repo 目录
set +e
bash "$installer" --root "$TEST_TMP/root4" --repo-dir "$TEST_TMP/not-a-repo" >/dev/null 2>&1
rc=$?
set -e
assert_eq 2 "$rc" "invalid repo dir"

echo "test_install_schedule PASS"
