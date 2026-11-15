#!/usr/bin/env bash
# local-up.sh 的对偶：停本地服务。容器默认保留（restart=unless-stopped 会自动拉起，
# 停容器用 --containers）。
#
# 用法：
#   scripts/dev/local-down.sh                # 停后端 8080 + vite 5173（devtools 会复活，必须 taskkill）
#   scripts/dev/local-down.sh --containers   # 另加停容器（下次 local-up 再拉）
set -euo pipefail

say() { printf '[local-down] %s\n' "$*"; }

kill_port_listener() {
  local port="$1" name="$2" pid
  pid=$(netstat -ano 2>/dev/null | grep ":$port" | grep -i LISTENING | awk '{print $5}' | head -1 || true)
  if [ -z "$pid" ]; then
    say "$name :$port 无监听——无需停"
    return 0
  fi
  taskkill //PID "$pid" //F >/dev/null 2>&1 || true
  sleep 2
  if netstat -ano 2>/dev/null | grep ":$port" | grep -qi LISTENING; then
    say "$name :$port 仍有监听（可能有第二个监听者）——请手工 netstat 检查"
  else
    say "$name :$port 已停（PID $pid）"
  fi
}

kill_port_listener 8080 "后端"   # devtools 自动重启会复活监听——优雅杀无效，仅强杀可靠（补记·七实证）
kill_port_listener 5173 "vite"

case "${1:-}" in
  --containers)
    wsl sh -c 'docker stop pgvector redis >/dev/null 2>&1 || true' || true
    say "容器 pgvector/redis 已停（restart 策略不拦手动 stop）"
    ;;
  "") say "容器保留运行（--containers 连容器一起停）" ;;
  *)  printf '[local-down] ERROR: 未知参数：%s（可选 --containers）\n' "$1" >&2; exit 1 ;;
esac
