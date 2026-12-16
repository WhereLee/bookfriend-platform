#!/usr/bin/env bash
# 本地/CI 测试用 fake docker：模拟 backup.sh / restore-drill.sh / rpo-marker.sh 用到的 docker 子命令。
# 通过 FAKE_DOCKER_STATE 保存状态，FAKE_DOCKER_FIXTURES 提供查询结果 fixture，FAKE_DOCKER_LOG 记录完整调用。
set -u
state_dir="${FAKE_DOCKER_STATE:?FAKE_DOCKER_STATE is required}"
fixtures="${FAKE_DOCKER_FIXTURES:?FAKE_DOCKER_FIXTURES is required}"
log_file="${FAKE_DOCKER_LOG:-$state_dir/docker.log}"
mkdir -p "$state_dir" "$fixtures" 2>/dev/null || true
printf 'docker %s\n' "$*" >>"$log_file"
events="$state_dir/events.log"

ev() {
  printf '%s\n' "$*" >>"$events"
}

running_has() {
  grep -qxF -- "$1" "$state_dir/running" 2>/dev/null
}

add_running() {
  running_has "$1" || printf '%s\n' "$1" >>"$state_dir/running"
}

remove_running() {
  if [[ -f "$state_dir/running" ]]; then
    grep -vxF -- "$1" "$state_dir/running" >"$state_dir/running.tmp" 2>/dev/null || true
    mv "$state_dir/running.tmp" "$state_dir/running"
  fi
}

init_state() {
  [[ -f "$state_dir/.initialized" ]] && return 0
  : >"$state_dir/running"
  : >"$state_dir/containers"
  : >"$state_dir/volumes"
  : >"$state_dir/rpo_markers"
  : >"$state_dir/backup_markers"
  local svc
  for svc in ${FAKE_RUNNING_APPS:-}; do
    printf '%s\n' "$svc" >>"$state_dir/running"
  done
  if [[ "${FAKE_PROD_MYSQL_RUNNING:-0}" == "1" ]]; then
    printf 'mysql\n' >>"$state_dir/running"
  fi
  for svc in ${FAKE_VOLUMES:-}; do
    printf '%s\n' "$svc" >>"$state_dir/volumes"
  done
  if [[ -n "${FAKE_RPO_MARKERS:-}" ]]; then
    printf '%s\n' "$FAKE_RPO_MARKERS" >>"$state_dir/rpo_markers"
  fi
  if [[ -n "${FAKE_RESTORED_MARKERS:-}" ]]; then
    printf '%s\n' "$FAKE_RESTORED_MARKERS" >>"$state_dir/restored_markers"
  fi
  touch "$state_dir/.initialized"
}
init_state

marker_file_for() {
  if [[ "${1:-source}" == "isolated" ]]; then
    printf '%s\n' "$state_dir/restored_markers"
  else
    printf '%s\n' "$state_dir/rpo_markers"
  fi
}

answer_sql() {
  local sql="$1" scope="${2:-source}"
  local marker_file token epoch line tokens t
  marker_file="$(marker_file_for "$scope")"
  case "$sql" in
    *"INSERT INTO common_audit"*)
      token="$(printf '%s' "$sql" | grep -oE '[0-9a-f]{32}' | head -1)"
      epoch="$(printf '%s' "$sql" | sed -n "s/.*'backup_dr', \([0-9][0-9]*\),.*/\1/p")"
      [[ -n "$epoch" ]] || epoch=0
      printf '%s\t%s\n' "$token" "$epoch" >>"$state_dir/rpo_markers"
      ev "rpo-insert $token"
      return 0
      ;;
    *"DELETE FROM common_audit"*)
      tokens="$(printf '%s' "$sql" | grep -oE '[0-9a-f]{32}' | sort -u)"
      for t in $tokens; do
        if [[ -f "$state_dir/rpo_markers" ]]; then
          grep -v "^$t" "$state_dir/rpo_markers" >"$state_dir/rpo_markers.tmp" 2>/dev/null || true
          mv "$state_dir/rpo_markers.tmp" "$state_dir/rpo_markers"
        fi
        if [[ -f "$state_dir/restored_markers" ]]; then
          grep -v "^$t" "$state_dir/restored_markers" >"$state_dir/restored_markers.tmp" 2>/dev/null || true
          mv "$state_dir/restored_markers.tmp" "$state_dir/restored_markers"
        fi
      done
      ev "rpo-delete $(printf '%s' "$tokens" | tr '\n' ',' )"
      return 0
      ;;
    *"FROM common_audit"*"RPO_MARKER"*)
      token="$(printf '%s' "$sql" | grep -oE '[0-9a-f]{32}' | head -1)"
      if [[ "$sql" == *"target_id"* ]]; then
        line="$(grep -m1 "^$token" "$marker_file" 2>/dev/null || true)"
        if [[ -n "$line" ]]; then
          epoch="${line#*$'\t'}"
          printf '1\t%s\n' "${epoch:-0}"
        else
          printf '0\t0\n'
        fi
      elif [[ "$sql" == *"MIN(created_at)"* || "$sql" == *"UNIX_TIMESTAMP"* ]]; then
        line="$(grep -m1 "^$token" "$marker_file" 2>/dev/null || true)"
        if [[ -n "$line" ]]; then
          epoch="${line#*$'\t'}"
          printf '1\t%s\n' "$(( ${epoch:-0} - 28800 ))"
        else
          printf '0\t0\n'
        fi
      else
        if [[ -n "$token" ]] && grep -q "^$token" "$marker_file" 2>/dev/null; then
          echo 1
        else
          echo 0
        fi
      fi
      return 0
      ;;
    *"information_schema.tables"*)
      cat "$fixtures/db_summary.txt" 2>/dev/null || true
      return 0
      ;;
    *"FROM mockpay_recon_reports ORDER BY id DESC"*)
      cat "$fixtures/mockpay_recon_latest.txt" 2>/dev/null || echo NONE
      return 0
      ;;
    *"FROM recon_reports ORDER BY id DESC"*)
      cat "$fixtures/recon_latest.txt" 2>/dev/null || echo NONE
      return 0
      ;;
    *"FROM cat_books"*)
      cat "$fixtures/ctx_book.txt" 2>/dev/null || true
      return 0
      ;;
    *"FROM ord_orders o JOIN"*)
      cat "$fixtures/ctx_order.txt" 2>/dev/null || true
      return 0
      ;;
    *"FROM pay_payments p JOIN"*)
      cat "$fixtures/ctx_payment.txt" 2>/dev/null || true
      return 0
      ;;
    *"FROM pay_refunds r JOIN"*)
      cat "$fixtures/ctx_refund.txt" 2>/dev/null || true
      return 0
      ;;
    *"u.role = 'ADMIN'"*)
      cat "$fixtures/ctx_admin.txt" 2>/dev/null || true
      return 0
      ;;
    *"FROM common_archive_manifests"*)
      cat "$fixtures/manifest.tsv" 2>/dev/null || true
      return 0
      ;;
    *) return 0 ;;
  esac
}

handle_compose() {
  shift
  local project="" sub="" svc="" script="" sql=""
  while [[ $# -gt 0 ]]; do
    case "$1" in
      -p) project="$2"; shift 2 ;;
      -f) shift 2 ;;
      --profile) shift 2 ;;
      -*) shift ;;
      *) break ;;
    esac
  done
  sub="${1:-}"
  shift || true
  case "$sub" in
    ps)
      local want_status=""
      while [[ $# -gt 0 ]]; do
        case "$1" in
          -q) shift ;;
          --status) want_status="$2"; shift 2 ;;
          -*) shift ;;
          *) break ;;
        esac
      done
      for svc in "$@"; do
        if running_has "$svc"; then
          if [[ -z "$want_status" || "$want_status" == "running" ]]; then
            echo "fake-${svc}-id"
          fi
        fi
      done
      return 0
      ;;
    exec)
      while [[ $# -gt 0 && "$1" == -* ]]; do
        shift
      done
      svc="${1:-}"
      shift || true
      if [[ "${1:-}" == "sh" && "${2:-}" == "-c" ]]; then
        script="$3"
        shift 3
        if [[ "${1:-}" == "sh" ]]; then
          shift
        fi
        sql="${1:-}"
      else
        script="$*"
      fi
      ev "compose-exec $svc"
      if [[ "$script" == *mysqldump* ]]; then
        ev "mysqldump"
        if [[ -f "$state_dir/rpo_markers" ]]; then
          cp "$state_dir/rpo_markers" "$state_dir/backup_markers"
        else
          : >"$state_dir/backup_markers"
        fi
        if [[ "${FAKE_FAIL_DUMP:-0}" == "1" ]]; then
          printf -- '-- partial dump before injected failure\n'
          return 1
        fi
        if [[ -f "$fixtures/dump.sql" ]]; then
          cat "$fixtures/dump.sql"
        else
          printf -- '-- MySQL dump\nCREATE TABLE t (id INT);\n'
        fi
        return 0
      fi
      if [[ "$script" == *mysql* && -n "$sql" ]]; then
        answer_sql "$sql" source
        return 0
      fi
      return 0
      ;;
    start|stop)
      local action="$sub"
      for svc in "$@"; do
        if [[ "$action" == "stop" ]]; then
          ev "stop $svc"
          if [[ "${FAKE_FAIL_STOP_SVC:-}" == "$svc" ]]; then
            return 1
          fi
          remove_running "$svc"
        else
          ev "start $svc"
          if [[ "${FAKE_FAIL_START:-0}" == "1" ]]; then
            return 1
          fi
          add_running "$svc"
        fi
      done
      return 0
      ;;
    *) return 0 ;;
  esac
}

handle_run() {
  shift
  local rm_flag=0 detach=0 name="" image="" port="" env_file="" role=""
  local -a binds=()
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --rm) rm_flag=1; shift ;;
      -d|--detach) detach=1; shift ;;
      --name) name="$2"; shift 2 ;;
      --network) shift 2 ;;
      --network-alias) shift 2 ;;
      -p|--publish) port="$2"; shift 2 ;;
      -v|--volume) binds+=("$2"); shift 2 ;;
      --env-file) env_file="$2"; shift 2 ;;
      -e|--env) shift 2 ;;
      -*) shift ;;
      *) image="$1"; shift; break ;;
    esac
  done
  local -a cmd=("$@")
  if (( detach == 1 )); then
    role="${name##*-}"
    mkdir -p "$state_dir/logs"
    : >"$state_dir/logs/$name.log"
    printf '%s\n' "$name" >>"$state_dir/containers"
    add_running "$name"
    ev "run-detached $name ${image##*/} port=${port:-none}"
    if [[ "${FAKE_FAIL_RUN_ROLE:-}" == "$role" ]]; then
      echo "fake docker: injected run failure for $name" >&2
      return 1
    fi
    printf 'fake-id-%s\n' "$name"
    return 0
  fi
  if (( rm_flag == 1 )) && [[ "$image" == alpine* ]] && [[ "${cmd[0]:-}" == "tar" ]]; then
    local dest_container="${cmd[2]:-/backup/archive.tar.gz}"
    local filename="${dest_container#/backup/}"
    local host_backup="" host_data="" bind vol_name="" short="" src_dir=""
    for bind in "${binds[@]}"; do
      case "$bind" in
        *:/backup) host_backup="${bind%:/backup}" ;;
        *:/data:ro) host_data="${bind%:/data:ro}"; vol_name="${bind%:/data:ro}" ;;
        *:/data) host_data="${bind%:/data}"; vol_name="${bind%:/data}" ;;
      esac
    done
    short="${vol_name##*_}"
    src_dir="$fixtures/${short}_src"
    ev "tar $short $filename"
    if [[ "${FAKE_FAIL_TAR_NAME:-}" == "$short" ]]; then
      return 1
    fi
    mkdir -p "${host_backup:-$fixtures}"
    if [[ -d "$src_dir" ]]; then
      tar czf "${host_backup:-$fixtures}/$filename" -C "$src_dir" .
    else
      local dummy
      dummy="$(mktemp -d "${TMPDIR:-/tmp}/bf-dummy.XXXXXX")"
      printf 'dummy content for %s\n' "$short" >"$dummy/dummy.txt"
      tar czf "${host_backup:-$fixtures}/$filename" -C "$dummy" .
      rm -rf "$dummy"
    fi
    return 0
  fi
  ev "run-other ${image##*/}"
  return 0
}

handle_exec() {
  shift
  while [[ $# -gt 0 && "$1" == -* ]]; do
    shift
  done
  local container="${1:-}"
  shift || true
  local -a args=("$@")
  local joined="${args[*]}"
  local is_isolated_mysql=0
  if [[ "$container" == bf-restore-drill-* && "$container" == *-mysql ]]; then
    is_isolated_mysql=1
  fi
  if [[ "$joined" == *"mysqladmin"*"ping"* ]]; then
    return 0
  fi
  if [[ "$joined" == *"redis-cli"*"ping"* ]]; then
    echo PONG
    return 0
  fi
  if [[ "$joined" == *"curl"* && "$joined" == *"8091"* ]]; then
    if [[ "${FAKE_FAIL_MOCKPAY_READY:-0}" == "1" ]]; then
      return 7
    fi
    echo '{"status":"UP"}'
    return 0
  fi
  if [[ "${args[0]:-}" == "sh" && "${args[1]:-}" == "-c" ]]; then
    local script="${args[2]:-}"
    local sql="${args[4]:-}"
    if [[ "$script" == *"mysqladmin"* ]]; then
      return 0
    fi
    if [[ "$script" == *"mysql"* ]]; then
      if [[ -n "$sql" ]]; then
        if (( is_isolated_mysql == 1 )); then
          answer_sql "$sql" isolated
        else
          answer_sql "$sql" source
        fi
        return 0
      fi
      local stdin_data=""
      stdin_data="$(cat)"
      if [[ "$stdin_data" == *tokenEntriesBalanced* ]]; then
        ev "recon-sql"
        cat "$fixtures/recon.tsv" 2>/dev/null || true
      else
        ev "restore-dump"
        if [[ "${FAKE_FAIL_RESTORE:-0}" == "1" ]]; then
          return 1
        fi
        if [[ ! -f "$state_dir/restored_markers" ]]; then
          if [[ -f "$state_dir/backup_markers" ]]; then
            cp "$state_dir/backup_markers" "$state_dir/restored_markers"
          else
            : >"$state_dir/restored_markers"
          fi
        fi
      fi
      return 0
    fi
    return 0
  fi
  return 0
}

handle_volume() {
  shift
  local sub="${1:-}"
  shift || true
  case "$sub" in
    inspect)
      if grep -qxF -- "${1:-}" "$state_dir/volumes" 2>/dev/null; then
        echo "${1:-}"
        return 0
      fi
      return 1
      ;;
    create)
      printf '%s\n' "${1:-}" >>"$state_dir/volumes"
      ev "volume-create ${1:-}"
      return 0
      ;;
    rm)
      local v
      for v in "$@"; do
        grep -vxF -- "$v" "$state_dir/volumes" >"$state_dir/volumes.tmp" 2>/dev/null || true
        mv "$state_dir/volumes.tmp" "$state_dir/volumes"
        ev "volume-rm $v"
      done
      return 0
      ;;
  esac
  return 0
}

handle_network() {
  shift
  local sub="${1:-}"
  shift || true
  case "$sub" in
    create) ev "network-create ${1:-}"; return 0 ;;
    rm) ev "network-rm ${1:-}"; return 0 ;;
  esac
  return 0
}

case "${1:-}" in
  compose)
    handle_compose "$@"
    ;;
  run)
    handle_run "$@"
    ;;
  exec)
    handle_exec "$@"
    ;;
  volume)
    handle_volume "$@"
    ;;
  network)
    handle_network "$@"
    ;;
  image)
    shift
    if [[ "${1:-}" == "inspect" ]]; then
      img="${2:-}"
      for candidate in ${FAKE_IMAGES:-}; do
        if [[ "$candidate" == "$img" ]]; then
          echo "[{\"Id\":\"fake-image-$img\"}]"
          exit 0
        fi
      done
      exit 1
    fi
    exit 0
    ;;
  inspect)
    shift
    container=""
    while [[ $# -gt 0 ]]; do
      case "$1" in
        -f|--format) shift 2 ;;
        -*) shift ;;
        *) container="$1"; shift ;;
      esac
    done
    if running_has "$container"; then
      echo true
    else
      echo false
    fi
    exit 0
    ;;
  logs)
    shift
    container=""
    while [[ $# -gt 0 ]]; do
      case "$1" in
        --tail) shift 2 ;;
        -*) shift ;;
        *) container="$1"; shift ;;
      esac
    done
    if [[ -f "$state_dir/logs/$container.log" ]]; then
      cat "$state_dir/logs/$container.log"
    fi
    exit 0
    ;;
  rm)
    shift
    for container in "$@"; do
      case "$container" in
        -*) continue ;;
      esac
      remove_running "$container"
      if [[ -f "$state_dir/containers" ]]; then
        grep -vxF -- "$container" "$state_dir/containers" >"$state_dir/containers.tmp" 2>/dev/null || true
        mv "$state_dir/containers.tmp" "$state_dir/containers"
      fi
      ev "rm $container"
    done
    exit 0
    ;;
  *)
    ev "docker-other ${1:-}"
    exit 0
    ;;
esac
