#!/usr/bin/env bash
# testcontainers Docker 桥接（M142 固化）：Windows 侧无 Docker Desktop、Docker 只在
# WSL 内时，FlowTest 的 testcontainers 2.x 需要 DOCKER_HOST 指向 WSL 的 TCP 端点。
#
# 背景（M142 实测）：
#   - testcontainers 2.0.5 已移除 1.x 的 `docker.host` / `ryuk.disabled` 配置键
#     （2.x 只认 docker.client.strategy 与 DOCKER_HOST 环境变量）——旧
#     ~/.testcontainers.properties 里的 docker.host 会被静默忽略，然后退回
#     Windows 套接字探测并失败（报 "Container startup failed for image ..."，
#     错误链里 Flyway/DataSource 全是表象）。
#   - WSL NAT 下 eth0 IP 每次 wsl --shutdown 可能漂移，且 WSL 空闲会被回收——
#     本脚本启动一个 5 秒循环的保活进程并现取 IP。
#
# 用法：
#   source scripts/dev/wsl-docker-env.sh      # 导出 DOCKER_HOST / RYUK 并保活
#   ./scripts/dev/wsl-docker-env.sh --print   # 只打印，不改当前 shell
#
# 验证：curl -s -m 4 -o /dev/null -w '%{http_code}' "$DOCKER_HOST/_ping" → 200
set -uo pipefail

probe_ip() {
    wsl -d "${WSL_DISTRO:-Ubuntu-26.04}" -- sh -c \
        "ip -4 addr show eth0 2>/dev/null | grep -oP '(?<=inet )[0-9.]+'" 2>/dev/null \
        | tr -d '\r\0' | head -1
}

# 唤醒 WSL（首次调用会拉起发行版与 dockerd）+ 保活，防空闲回收断 TCP
wsl -d "${WSL_DISTRO:-Ubuntu-26.04}" -- sh -c \
    "nohup sh -c 'while true; do sleep 5; done' >/dev/null 2>&1 &" >/dev/null 2>&1 || true

ip=""
for _ in 1 2 3 4 5 6 7 8; do
    ip="$(probe_ip)"
    if [ -n "$ip" ] && curl -s -m 4 -o /dev/null "http://$ip:2375/_ping"; then
        break
    fi
    ip=""
    sleep 2
done

if [ -z "$ip" ]; then
    echo "wsl-docker-env: 无法连通 WSL dockerd（2375）。请检查：" >&2
    echo "  1) wsl -d ${WSL_DISTRO:-Ubuntu-26.04} -- docker version   # dockerd 是否在跑" >&2
    echo "  2) wsl -d ${WSL_DISTRO:-Ubuntu-26.04} -- ss -tln | grep 2375" >&2
    echo "  3) /etc/docker/daemon.json 是否配置 hosts: [\"tcp://0.0.0.0:2375\"]" >&2
    exit 1
fi

export DOCKER_HOST="tcp://$ip:2375"
export TESTCONTAINERS_RYUK_DISABLED=true

if [ "${1:-}" = "--print" ]; then
    echo "export DOCKER_HOST=$DOCKER_HOST"
    echo "export TESTCONTAINERS_RYUK_DISABLED=$TESTCONTAINERS_RYUK_DISABLED"
else
    echo "wsl-docker-env: DOCKER_HOST=$DOCKER_HOST（已导出到当前 shell）"
fi
