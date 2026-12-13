#!/usr/bin/env bash
# Start the local app against configured external PostgreSQL/Redis by default.
# Set LOCAL_SERVICES=wsl to explicitly use the legacy local WSL containers.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
say() { printf '[local-up] %s\n' "$*"; }
die() { printf '[local-up] ERROR: %s\n' "$*" >&2; exit 1; }

load_env() {
  local names=(DB_URL DB_USER DB_PASSWORD REDIS_HOST REDIS_PORT REDIS_PASSWORD LOCAL_SERVICES JAVA_HOME)
  local name
  local -A inherited=() inherited_set=()
  for name in "${names[@]}"; do
    if [[ -v $name ]]; then inherited[$name]="${!name}"; inherited_set[$name]=1; fi
  done
  if [[ -f "$ROOT/.env" ]]; then
    set -a
    # shellcheck disable=SC1091
    source "$ROOT/.env"
    set +a
  fi
  # An explicitly exported shell variable wins over the ignored .env file.
  for name in "${names[@]}"; do
    if [[ -n "${inherited_set[$name]:-}" ]]; then export "$name=${inherited[$name]}"; fi
  done
}

check_remote_config() {
  [[ -n "${DB_URL:-}" ]] || die "DB_URL 未配置（请在 .env 或环境变量中设置）"
  [[ -n "${DB_USER:-}" ]] || die "DB_USER 未配置（请在 .env 或环境变量中设置）"
  [[ -n "${DB_PASSWORD:-}" ]] || die "DB_PASSWORD 未配置；请通过受保护的环境变量或忽略入库的 .env 注入"
  [[ -n "${REDIS_HOST:-}" ]] || die "REDIS_HOST 未配置（请在 .env 或环境变量中设置）"
  [[ -n "${REDIS_PORT:-}" ]] || die "REDIS_PORT 未配置（请在 .env 或环境变量中设置）"
  if [[ "${LOCAL_SERVICES:-remote}" == remote ]]; then
    [[ -n "${REDIS_PASSWORD:-}" ]] || die "REDIS_PASSWORD 未配置；请通过受保护的环境变量或忽略入库的 .env 注入"
  fi
}

start_wsl_services() {
  if ! wsl true 2>/dev/null; then
    die "WSL 不可达（如需远程服务，请取消 LOCAL_SERVICES=wsl；否则先唤醒 WSL）"
  fi
  wsl sh -c 'docker update --restart unless-stopped pgvector redis >/dev/null 2>&1 || true
  docker start pgvector redis >/dev/null 2>&1 || true' || true
  say "WSL 容器 pgvector/redis 已确保启动"
  (wsl sleep 7200 >/dev/null 2>&1 &)
  say "WSL 保活已续（2h）"
  export DB_URL="jdbc:postgresql://127.0.0.1:55432/stock?stringtype=unspecified"
  export REDIS_HOST=127.0.0.1 REDIS_PORT=57379
}

wait_port() {
  local host="$1" port="$2" name="$3" i
  for i in $(seq 1 15); do
    if (exec 3<>"/dev/tcp/$host/$port") 2>/dev/null; then
      exec 3>&- 3<&- || true
      say "$name $host:$port TCP 可达（第 ${i} 次探测）"
      return 0
    fi
    sleep 2
  done
  die "$name $host:$port 30s 未通。TCP 可达不代表认证、数据库或迁移成功"
}

start_backend() {
  load_env
  if [[ "${LOCAL_SERVICES:-remote}" == "wsl" ]]; then
    start_wsl_services
  elif [[ "${LOCAL_SERVICES:-remote}" != "remote" ]]; then
    die "未知 LOCAL_SERVICES=${LOCAL_SERVICES}（可选 remote | wsl）"
  fi
  check_remote_config
  local db_host db_port
  db_host="$(DB_URL="$DB_URL" python -c 'import os, urllib.parse; u=urllib.parse.urlparse(os.environ["DB_URL"].replace("jdbc:", "", 1)); print(u.hostname or "")')"
  db_port="$(DB_URL="$DB_URL" python -c 'import os, urllib.parse; u=urllib.parse.urlparse(os.environ["DB_URL"].replace("jdbc:", "", 1)); print(u.port or 5432)')"
  [[ -n "$db_host" ]] || die "无法从 DB_URL 解析 PostgreSQL 主机"
  wait_port "$db_host" "$db_port" PostgreSQL
  wait_port "$REDIS_HOST" "$REDIS_PORT" Redis

  cd "$ROOT/backend"
  if curl -s -o /dev/null --max-time 2 http://127.0.0.1:8080/ 2>/dev/null; then
    say "后端 8080 已在运行——跳过（如需重启先 local-down.sh）"
    return 0
  fi
  # Install upstream modules first so start never resolves stale ~/.m2 artifacts.
  ./mvnw -q -pl start -am -DskipTests install > /tmp/backend-local.log 2>&1
  # Convert the mobile dist path to Windows format for Spring's file handling.
  nohup env JAVA_HOME=C:/Applications/Java/jdk-25 \
    APP_MOBILE_DIST_DIR="$(cygpath -w "$ROOT/frontend/mobile/dist")" \
    ./mvnw -q -pl start spring-boot:run \
    > /tmp/backend-local.log 2>&1 &
  say "后端拉起中（日志 /tmp/backend-local.log）；DB_URL 与服务凭据来自配置"
}

start_vite() {
  cd "$ROOT/external/tick-stock-panel/frontend"
  if curl -s -o /dev/null --max-time 2 http://127.0.0.1:5173/ 2>/dev/null; then
    say "vite 5173 已在运行——跳过"
    return 0
  fi
  [ -d node_modules ] || { say "node_modules 缺席——npm install（首次数分钟）"; npm install --no-audit --no-fund; }
  nohup env BACKEND_PORT=8080 npx vite --port 5173 --strictPort > /tmp/vite-5173.log 2>&1 &
  say "vite 拉起中（BACKEND_PORT=8080，日志 /tmp/vite-5173.log）"
}

main() {
  case "${1:-}" in
    backend) start_backend ;;
    vite)    start_vite ;;
    all)     start_backend; start_vite ;;
    check-config)
      load_env
      check_remote_config
      say "PostgreSQL/Redis 配置项均已设置（未显示凭据；尚未尝试认证）"
      ;;
    "")     say "启动：local-up.sh backend | vite | all；检查配置：local-up.sh check-config；旧 WSL 容器需显式设置 LOCAL_SERVICES=wsl" ;;
    *)       die "未知参数：$1（可选 backend | vite | all | check-config）" ;;
  esac
}

if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then main "$@"; fi
