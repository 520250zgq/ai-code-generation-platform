#!/usr/bin/env bash
# =============================================================================
# 生产环境启动 / 部署 / 重启脚本（幂等、可校验版本）
#
# 用法（在服务器 /project/zgq-ai-code-mother-backend 目录执行）：
#   ./restart.sh                          # 用当前 jar 重启
#   ./restart.sh deploy /tmp/new.jar      # 安装新 jar 并重启（推荐发布方式）
#   ./restart.sh status                   # 查看服务、端口、版本
#   ./restart.sh stop                     # 停止
#
# 为什么需要 deploy 子命令：
#   Linux 上替换正在运行的 jar 不会自动改变已启动进程；只上传文件、不重启，旧进程会继续
#   使用旧代码。更隐蔽的情况是：systemd 服务已存在，但 8123 端口仍被早期 nohup 启动的旧进程
#   占用，systemctl restart 启动的新进程绑定端口失败，旧进程继续服务——看起来“更新了但没生效”。
#   本脚本会先停掉 systemd 和所有占用 8123 的本项目进程，再启动，并校验：
#     1) 服务处于 active；
#     2) 8123 的监听 PID 等于 systemd MainPID（不是残留旧进程）；
#     3) 新版本接口 /api/app/chat/gen/status 返回 40100（旧 jar 会返回 404）；
#     4) 打印 /api/health/version 的构建时间和启动时间。
# =============================================================================
set -uo pipefail

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVICE="zgq-ai-code-mother.service"
PROFILE="prod"
PORT=8123
DEFAULT_JAR_NAME="zgq-ai-code-mother-0.0.1-SNAPSHOT.jar"
CANONICAL_JAR="$APP_DIR/$DEFAULT_JAR_NAME"
PID_FILE="$APP_DIR/app.pid"
LOG_FILE="$APP_DIR/app.log"
HEALTH_URL="http://127.0.0.1:${PORT}/api/health/"
VERSION_URL="http://127.0.0.1:${PORT}/api/health/version"
SCREENSHOT_URL="http://127.0.0.1:${PORT}/api/health/screenshot"
# 这个接口只在“包含断线续传修复”的新 jar 中存在；旧 jar 返回 404。
MARKER_URL="http://127.0.0.1:${PORT}/api/app/chat/gen/status?appId=1"

log() { printf '[%s] %s\n' "$(date '+%F %T')" "$*"; }
fail() { log "ERROR: $*" >&2; exit 1; }

command -v curl >/dev/null 2>&1 || fail "curl 未安装"
command -v ss >/dev/null 2>&1 || fail "ss 未安装（需要 iproute2）"

has_service() {
  systemctl list-unit-files "$SERVICE" --no-legend 2>/dev/null | grep -q "^${SERVICE}"
}

service_main_pid() {
  systemctl show -p MainPID --value "$SERVICE" 2>/dev/null | head -n1
}

# 从 systemd 单元里解析实际运行的 jar，避免脚本和 ExecStart 指向不同文件。
service_jar_path() {
  local exec_line jar
  exec_line="$(systemctl show -p ExecStart --value "$SERVICE" 2>/dev/null || true)"
  jar="$(printf '%s' "$exec_line" | sed -n 's#.*-jar[ =]\([^ ;]*\).*#\1#p' | head -n1)"
  if [[ -n "$jar" && "$jar" != "-" ]]; then
    printf '%s\n' "$jar"
  else
    printf '%s\n' "$CANONICAL_JAR"
  fi
}

port_pids() {
  ss -lntp 2>/dev/null \
    | awk -v port=":${PORT}" '$4 ~ port"$" {print}' \
    | sed -n 's/.*pid=\([0-9][0-9]*\).*/\1/p' \
    | sort -u
}

describe_pid() {
  ps -p "$1" -o args= 2>/dev/null || true
}

# 停止所有占用 8123 的本项目进程：systemd 已停但 nohup 旧进程仍占用端口时，这一步是关键。
stop_stray_instances() {
  local pids pid cmd i
  pids="$(port_pids)"
  for pid in $pids; do
    cmd="$(describe_pid "$pid")"
    [[ -z "$cmd" ]] && continue
    if [[ "$cmd" == *"zgq-ai-code-mother"* || "$cmd" == *"yu-ai-code-mother"* ]]; then
      log "停止占用 ${PORT} 的旧实例 PID=$pid：$cmd"
      kill "$pid" 2>/dev/null || true
      for i in $(seq 1 30); do
        kill -0 "$pid" 2>/dev/null || break
        sleep 1
      done
      if kill -0 "$pid" 2>/dev/null; then
        log "强制结束 PID=$pid"
        kill -9 "$pid" 2>/dev/null || true
      fi
    else
      fail "${PORT} 被非本项目进程占用（PID=$pid）：$cmd"
    fi
  done

  # 清理启动失败但没有监听端口的残留 java 进程，避免和新进程争抢内存/文件锁。
  pids="$(pgrep -f 'java .*(zgq|yu)-ai-code-mother.*\.jar' 2>/dev/null || true)"
  for pid in $pids; do
    [[ "$pid" == "$$" ]] && continue
    log "停止残留的本项目 java 进程 PID=$pid"
    kill "$pid" 2>/dev/null || true
  done
}

install_jar() {
  local source="$1" target="$2" backup
  [[ -n "$source" ]] || fail "deploy 需要提供新 jar 路径，例如：$0 deploy /tmp/new.jar"
  [[ -f "$source" ]] || fail "jar 不存在：$source"
  if command -v unzip >/dev/null 2>&1; then
    unzip -tq "$source" >/dev/null 2>&1 || fail "jar 文件损坏：$source"
  fi
  mkdir -p "$(dirname "$target")"
  if [[ -f "$target" ]]; then
    backup="${target}.bak.$(date '+%Y%m%d-%H%M%S')"
    cp -f "$target" "$backup" && log "已备份旧 jar：$backup"
  fi
  cp -f "$source" "${target}.new" || fail "复制新 jar 失败"
  mv -f "${target}.new" "$target" || fail "替换 jar 失败"
  log "已安装新 jar：$target"
  log "jar SHA-256：$(sha256sum "$target" | awk '{print $1}')"
}

verify_service() {
  local i active pid main_pid body code version_json
  for i in $(seq 1 90); do
    active="$(systemctl is-active "$SERVICE" 2>/dev/null || true)"
    if [[ "$active" == "active" ]] && curl -fsS -m 2 "$HEALTH_URL" 2>/dev/null | grep -q '"code":0'; then
      break
    fi
    sleep 1
  done
  active="$(systemctl is-active "$SERVICE" 2>/dev/null || true)"
  if [[ "$active" != "active" ]]; then
    journalctl -u "$SERVICE" -n 120 --no-pager >&2 || true
    fail "服务未处于 active 状态：$active"
  fi

  main_pid="$(service_main_pid)"
  pid="$(port_pids | head -n1)"
  [[ -n "$pid" ]] || fail "${PORT} 没有监听进程"
  [[ "$pid" == "$main_pid" ]] || fail "${PORT} 的监听进程 PID=$pid 不是 systemd 主进程 PID=$main_pid，当前很可能仍是旧进程"

  body="$(curl -s -m 5 -w $'\n%{http_code}' "$MARKER_URL" 2>/dev/null || true)"
  code="$(printf '%s' "$body" | tail -n1)"
  if [[ "$code" != "200" ]]; then
    fail "新版本接口 $MARKER_URL 返回 HTTP $code，服务器仍在运行旧 jar（请确认 deploy 安装的是包含断线续传修复的新 jar）"
  fi
  printf '%s' "$body" | sed '$d' | grep -q '"code":40100' \
    || fail "新版本接口返回内容异常：$(printf '%s' "$body" | sed '$d')"

  log "校验通过：服务 active，${PORT} 由主进程 PID=$pid 监听，新版本接口正常"
  if version_json="$(curl -fsS -m 5 "$VERSION_URL" 2>/dev/null)"; then
    log "版本信息：$version_json"
  fi
  if curl -fsS -m 15 "$SCREENSHOT_URL" >/tmp/zgq-screenshot-status.json 2>/dev/null; then
    log "截图能力：$(cat /tmp/zgq-screenshot-status.json)"
  else
    log "截图能力：接口不可用或初始化超时（可稍后单独执行 curl $SCREENSHOT_URL 查看）"
  fi
}

start_service() {
  log "启动 systemd 服务 $SERVICE"
  systemctl start "$SERVICE" || {
    journalctl -u "$SERVICE" -n 120 --no-pager >&2 || true
    fail "systemctl start $SERVICE 失败"
  }
  verify_service
}

restart_service() {
  local jar
  jar="$(service_jar_path)"
  [[ -f "$jar" ]] || fail "服务配置的 jar 不存在：$jar"
  log "重启 $SERVICE，jar=$jar"
  systemctl stop "$SERVICE" 2>/dev/null || true
  stop_stray_instances
  start_service
}

# ---------- 无 systemd 时的兜底：nohup ----------
JAVA_OPTS="${JAVA_OPTS:--Xms256m -Xmx640m -XX:MaxMetaspaceSize=192m -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8}"

find_pids() {
  pgrep -f "java .*${DEFAULT_JAR_NAME}.*spring.profiles.active=${PROFILE}" 2>/dev/null || true
}

stop_nohup() {
  local pids pid i
  pids="$(find_pids)"
  for pid in $pids; do
    log "停止 PID=$pid"
    kill "$pid" 2>/dev/null || true
  done
  for i in $(seq 1 30); do
    [[ -z "$(find_pids)" ]] && break
    sleep 1
  done
  for pid in $(find_pids); do
    log "强制结束 PID=$pid"
    kill -9 "$pid" 2>/dev/null || true
  done
  stop_stray_instances
  rm -f "$PID_FILE"
}

start_nohup() {
  local jar="$1" new_pid i
  [[ -f "$jar" ]] || fail "jar 不存在：$jar"
  if ss -lntp 2>/dev/null | grep -q ":${PORT} "; then
    fail "${PORT} 仍被占用，请先处理"
  fi
  log "启动 java -jar $jar --spring.profiles.active=$PROFILE"
  : > "$LOG_FILE"
  nohup java $JAVA_OPTS -jar "$jar" --spring.profiles.active="$PROFILE" >> "$LOG_FILE" 2>&1 &
  new_pid=$!
  echo "$new_pid" > "$PID_FILE"
  for i in $(seq 1 90); do
    if curl -fsS -m 2 "$HEALTH_URL" 2>/dev/null | grep -q '"code":0'; then
      break
    fi
    if ! kill -0 "$new_pid" 2>/dev/null; then
      tail -n 80 "$LOG_FILE" >&2 || true
      fail "后端进程已退出，PID=$new_pid"
    fi
    sleep 1
  done
  curl -fsS -m 2 "$HEALTH_URL" 2>/dev/null | grep -q '"code":0' || {
    tail -n 80 "$LOG_FILE" >&2 || true
    fail "等待后端启动超时"
  }
  local body code
  body="$(curl -s -m 5 -w $'\n%{http_code}' "$MARKER_URL" 2>/dev/null || true)"
  code="$(printf '%s' "$body" | tail -n1)"
  [[ "$code" == "200" ]] || fail "新版本接口返回 HTTP $code，当前 jar 可能不是最新代码"
  log "启动成功：PID=$new_pid，新版本接口正常"
}

restart_nohup() {
  local jar
  jar="$(exec_jar_path)"
  stop_nohup
  start_nohup "$jar"
}

show_status() {
  if has_service; then
    systemctl status "$SERVICE" --no-pager || true
    log "服务配置 jar：$(service_jar_path)"
  fi
  log "端口 ${PORT} 监听进程："
  ss -lntp 2>/dev/null | grep ":${PORT} " || log "（无）"
  log "健康检查：$(curl -s -m 3 "$HEALTH_URL" 2>/dev/null || echo 不可用)"
  log "版本信息：$(curl -s -m 3 "$VERSION_URL" 2>/dev/null || echo 不可用)"
  log "新版本接口：$(curl -s -m 3 "$MARKER_URL" 2>/dev/null || echo 不可用)"
  log "截图能力：$(curl -s -m 15 "$SCREENSHOT_URL" 2>/dev/null || echo 不可用)"
}

case "${1:-restart}" in
  deploy)
    target="$(if has_service; then service_jar_path; else printf '%s' "$CANONICAL_JAR"; fi)"
    install_jar "${2:-}" "$target"
    if has_service; then
      restart_service
    else
      restart_nohup
    fi
    ;;
  restart)
    if has_service; then
      restart_service
    else
      restart_nohup
    fi
    ;;
  stop)
    if has_service; then
      systemctl stop "$SERVICE" 2>/dev/null || true
    fi
    stop_nohup
    log "已停止"
    ;;
  status)
    show_status
    ;;
  *)
    echo "用法: $0 [restart|deploy <jar>|status|stop]" >&2
    exit 2
    ;;
esac
