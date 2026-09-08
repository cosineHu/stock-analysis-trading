#!/usr/bin/env bash
# migrate-standard-ports —— 数据库/Redis 迁回标准端口 5432/6379（票 M3-09 后的 F 节收口）。
#
# 背景（docs/m3-lightup-deviations.md F 节）：svchost 的 iphlpsvc（IP Helper）曾以
# 幽灵监听占住 5432/6379，docker 无法绑定，容器被迫迁到 55432/56379。已将
# iphlpsvc 设为手动启动（demand）——**重启电脑后**幻影不再回来，本脚本把容器
# 重建回标准端口（命名卷 pgvector_data/redis_data，数据无损）。
#
# 用法：重启电脑后，Git Bash 执行 `bash scripts/dev/migrate-standard-ports.sh`，
# 然后按输出提示启动后端（不带 DB/Redis 端口覆盖参数）。
set -euo pipefail
export MSYS_NO_PATHCONV=1   # Git Bash 路径转换会把 /var/lib/... 毁成 C:/Program Files/Git/...

echo "== 迁移前自检：5432/6379 必须空闲 =="
for port in 5432 6379; do
  if powershell.exe -NoProfile -Command "if (Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue) { exit 1 } else { exit 0 }" >/dev/null 2>&1; then
    echo "  $port 空闲 ✓"
  else
    echo "  $port 仍被占用 ✗ —— 先重启电脑（iphlpsvc 已改手动，重启后即释放）；仍占用则检查占口进程"; exit 1
  fi
done

echo "== 重建容器到标准端口（命名卷保留数据）=="
wsl docker rm -f pgvector redis 2>/dev/null || true
wsl docker run -d --name pgvector -p 5432:5432 --restart unless-stopped \
  -e POSTGRES_PASSWORD=postgres -e POSTGRES_USER=postgres -e POSTGRES_DB=postgres \
  -e PGDATA=/var/lib/postgresql/data \
  -v pgvector_data:/var/lib/postgresql pgvector/pgvector:pg18-trixie
wsl docker run -d --name redis -p 6379:6379 --restart unless-stopped \
  -v redis_data:/data redis:7.2-alpine
sleep 4
wsl docker exec pgvector pg_isready -U postgres
wsl docker exec redis redis-cli ping

echo "== 完成：PG=127.0.0.1:5432/stock  Redis=127.0.0.1:6379 =="
echo "后端启动（默认端口，无需 DB/Redis 覆盖；AI 三变量来自 .env，记得 source）："
echo "  cd backend && source ../.env && export AI_API_KEY AI_BASE_URL AI_MODEL_NAME"
echo "  JAVA_HOME=\"C:\\Applications\\Java\\jdk-25\" ./mvnw -pl start spring-boot:run \\"
echo "    -Dspring-boot.run.arguments=\"--app.data.dir=D:/MyCode/PycharmProjects/tick-stock-panel/data\""
