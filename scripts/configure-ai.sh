#!/usr/bin/env bash
# configure-ai —— /ai/ping 所需 LLM 配置的人肉配置脚本（票04，/wizard 约定）。
# 交互收集三个值写入 .env（本地）；可选 --github 写入 GitHub Actions secrets。
set -euo pipefail

ENV_FILE="$(dirname "$0")/../.env"

read -rp "OpenAI 兼容 API Key (AI_API_KEY): " API_KEY
read -rp "Base URL (AI_BASE_URL，如 https://api.deepseek.com/v1，留空用官方): " BASE_URL
read -rp "模型名 (AI_MODEL_NAME，如 deepseek-chat): " MODEL_NAME

cat > "$ENV_FILE" <<EOF
# 由 scripts/configure-ai.sh 生成（勿提交；.gitignore 已忽略 .env）
AI_API_KEY=${API_KEY}
AI_BASE_URL=${BASE_URL}
AI_MODEL_NAME=${MODEL_NAME}
EOF
chmod 600 "$ENV_FILE"
echo "written: $ENV_FILE"

if [ "${1:-}" = "--github" ]; then
  gh secret set AI_API_KEY --body "$API_KEY"
  [ -n "$BASE_URL" ] && gh secret set AI_BASE_URL --body "$BASE_URL"
  [ -n "$MODEL_NAME" ] && gh secret set AI_MODEL_NAME --body "$MODEL_NAME"
  echo "GitHub secrets updated"
fi
