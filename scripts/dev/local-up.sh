#!/usr/bin/env bash
# 本地环境一键拉起（Git Bash / Windows）。
#
# 背景（checkpoint-2026-11-12 补记·五/八）：WSL 睡眠会连坐容器停机；非标端口
# 55432/57379 才是真实映射（标准 5432/6379 是 relay 幽灵）；dockerd 随 wsl 会话
# 终止——保活到期后容器一并停（本会话实测 ×3）。本脚本把这些坑固化成幂等步骤。
#
# redis 56379 → 57379（M34，2026-11-20）：Windows Hyper-V/WinNAT **动态端口排除
# 区**（netsh interface ipv4 show excludedportrange）当时覆盖 56336–57035 连片，
# 56379 落在内 → wslrelay 无法绑定，容器 Up 但 Windows 侧永远 Connection refused。
# 排除区随系统重启漂移（M12「重建一次恢复」的真相：当时 56379 恰在区外）。
# 57379 选在 57036–59370 空窗中央；若再中招，换口前先查排除区清单。
#
# 用法：
#   scripts/dev/local-up.sh            # 仅基建（WSL/容器/端口/保活）
#   scripts/dev/local-up.sh backend    # 基建 + 后端 8080（BOM 当前版，日志 /tmp/backend-local.log）
#   scripts/dev/local-up.sh vite       # 基建 + vendor 前端 5173（日志 /tmp/vite-5173.log）
#   scripts/dev/local-up.sh all        # 基建 + 两者
# 幂等：重复执行安全（容器已起则跳过，端口已通即过，服务重复拉起无害）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
say() { printf '[local-up] %s\n' "$*"; }
die() { printf '[local-up] ERROR: %s\n' "$*" >&2; exit 1; }

# ── 1. WSL 活性（VM 睡眠时 wsl 调用会卡/失败） ──
if ! wsl true 2>/dev/null; then
  die "WSL 不可达（VM 可能睡眠）——先手动打开任意 wsl 终端唤醒，再重试"
fi
say "WSL 可达"

# ── 2. 容器：restart 策略 + start（幂等；策略保证 dockerd 存活期间自动拉起） ──
wsl sh -c 'docker update --restart unless-stopped pgvector redis >/dev/null 2>&1 || true
docker start pgvector redis >/dev/null 2>&1 || true' || true
say "容器 pgvector/redis 已确保启动（restart=unless-stopped）"

# ── 3. 端口探活（bash /dev/tcp，比 Test-NetConnection 快） ──
wait_port() {
  local port="$1" name="$2" i
  for i in $(seq 1 30); do
    if (exec 3<>"/dev/tcp/127.0.0.1/$port") 2>/dev/null; then
      exec 3>&- 3<&- || true
      say "$name :$port 通（第 ${i} 次探测）"
      return 0
    fi
    sleep 2
  done
  die "$name :$port 60s 未通——运行 wsl docker ps -a 查容器状态（可能 CrashLoop）"
}
wait_port 55432 pgvector
wait_port 57379 redis

# ── 4. 保活续命（2h；防 dockerd 随最后一个 wsl 会话终止——补记·八实证） ──
(wsl sleep 7200 >/dev/null 2>&1 &)
say "保活已续（wsl sleep 7200，2h）"

# ── 5. 可选服务 ──
start_backend() {
  cd "$ROOT/backend"
  # shellcheck disable=SC1091
  set -a; source ../.env; set +a
  export DB_URL="jdbc:postgresql://127.0.0.1:55432/stock?stringtype=unspecified"
  export REDIS_PORT=57379
  if curl -s -o /dev/null --max-time 2 http://127.0.0.1:8080/ 2>/dev/null; then
    say "后端 8080 已在运行——跳过（如需重启先 local-down.sh）"
    return 0
  fi
  # 两阶段（2026-11-16 扫场抓到）：裸 `-pl start` 不带 -am 时，infrastructure
  # 从 ~/.m2 旧 jar 解析——新迁移/新类不生效（V38 首启未跑实证）。先 install
  # 上游模块（-am + skipTests，增量秒级），再单模块 run。
  ./mvnw -q -pl start -am -DskipTests install > /tmp/backend-local.log 2>&1
  nohup env JAVA_HOME=C:/Applications/Java/jdk-25 \
    APP_MOBILE_DIST_DIR="$(cygpath -w "$ROOT/frontend/mobile/dist")" \
    ./mvnw -q -pl start spring-boot:run \
    > /tmp/backend-local.log 2>&1 &
  # app.mobile.dist-dir 走环境变量（relaxed binding APP_MOBILE_DIST_DIR），
  # app.data.dir 来自 ../.env 导出。不用 -Dspring-boot.run.arguments——它
  # 不按空格/逗号拆分，两参数会并成一个值污染 app.data.dir（2026-11-16
  # 实测两次：MiningStrategySeeder 把合并串当数据目录，还在上游 data 目录
  # 里建出带逗号的垃圾子目录）。cygpath -w：Git Bash 路径 /d/... 转 Windows
  # 盘符路径，Java file: 才认。
  say "后端拉起中（日志 /tmp/backend-local.log）——curl /actuator/health 返回 401/200 即就绪（约 10-40s）"
}
start_vite() {
  cd "$ROOT/external/tick-stock-panel/frontend"
  if curl -s -o /dev/null --max-time 2 http://127.0.0.1:5173/ 2>/dev/null; then
    say "vite 5173 已在运行——跳过"
    return 0
  fi
  [ -d node_modules ] || { say "node_modules 缺席——npm install（首次数分钟）"; npm install --no-audit --no-fund; }
  # BACKEND_PORT 必须显式给：vite.config proxy target 缺省回落 vendor 上游默认
  # 3018（FastAPI 端口）→ /api 全部 ECONNREFUSED → 页面 500 空体（2026-11-16
  # GUI 漂移排查绕弯实证：日志「http proxy error: connect ECONNREFUSED 3018」）
  nohup env BACKEND_PORT=8080 npx vite --port 5173 --strictPort > /tmp/vite-5173.log 2>&1 &
  say "vite 拉起中（BACKEND_PORT=8080，日志 /tmp/vite-5173.log）"
}

case "${1:-}" in
  backend) start_backend ;;
  vite)    start_vite ;;
  all)     start_backend; start_vite ;;
  "")      say "基建就绪。拉服务：local-up.sh backend | vite | all" ;;
  *)       die "未知参数：$1（可选 backend | vite | all）" ;;
esac
