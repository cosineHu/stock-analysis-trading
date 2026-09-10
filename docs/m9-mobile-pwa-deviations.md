# M9 移动端 PWA 工作台 — Deviations（偏差与决策记录）

> 2026-09-11 · M9 七票收口。规格基线 `.scratch/m9-mobile-pwa/spec.md`（Q1–Q9 全按推荐）。

## A. 双前端隔离（§11.1 落地）

`frontend/mobile/` 完全自研新工程（React18.3 + Vite + TS + Tailwind4 + antd-mobile 5.42），与 vendored desktop 零耦合——desktop 响应式改造被否决的原因（§11.1：每周 subtree merge 冲突）继续成立。pnpm 管理（desktop vendor 用 npm；两工程互不共享 lockfile）。

## B. 认证与部署

同域 cookie 会话共享：dev 经 vite proxy（BACKEND_PORT 惯例，默认 8080）；生产 `/m/` 静态托管 + adapter 同源（票07）。401 统一跳 /m/login。Agent 对话**未引 AG-UI starter**（spec Q7）：直接消费 M6 自建 `/api/ai/research/sessions/{id}/events` 泵（Last-Event-ID/confirm_required/done 语义齐全）。

## C. SSE 移动语义（实测结论）

`ResearchTspControllerPump` **不发 wire `id:` 行**（M6 设计：缓冲序号仅内存游标）→ 断线重连必然全量回放。移动端对策：重连 onopen 时重置本轮累积器，回放帧从头重建内容（比桌面多一手防重复拼接）；缓冲已终态时连接 complete（POST 发起后立即连接的时序正确）。告警 SSE（`/api/intraday/stream` strategy_alert）实测无 `id:` 行 → 重连成功后**补拉 /api/alerts 按 ts 去重**（服务端无 cursor 分页，窗口 30 天/500 条上限）。

## D. 行情数据边界

`/api/data/quotes` 端点不存在（票02 实测）——看盘页唯一快照源为 `/api/watchlist/quotes`（仅缓存命中子集，null 不补零）；实时行情源未配置时卡片如实「—」。K 线 60m/15m 无后端聚合端点 → minute-range(1 分钟) 前端按 A 股时段（09:30–11:30/13:00–15:00）会话对齐重采样。

## E. Web Push（票06）

选型 `webpush-java 6.1.3`（社区续维护版，Maven Central 实测在架）+ bouncycastle bcprov-jdk18on；VAPID JWT ES256 自写（~120 行，纯 JDK，实现库 JwtFactory 接缝）。V30 push_subscriptions 表 + ChannelType.WEB_PUSH + config 键 app.notify.webpush.*（私钥 .env 注入；无配置渠道静默跳过）。真实浏览器通知栏留证待移动端 SW push 事件联调（后端 WireMock 真投递 + aes128gcm 解密回环已测）。

## F. PWA 与构建

vite-plugin-pwa autoUpdate + navigateFallback '/m/' + denylist /^\/api\//（API 不进 SW 缓存）；真实门禁为 `tsc -b --force`（solution tsconfig --noEmit 空转）；React 钉 18.3（create-vite 9 默认 19，按 spec Q1 同族栈决议回钉）。

## G. 验证面

- 移动端 tsc -b 全绿（九页 + 五域 api 模块）+ pnpm build 过（precache 8 entries）；
- e2e-mobile.mjs：登录链 + 九页 API 面逐页形状 + PWA manifest（MOBILE_BASE 提供时）；
- 浏览器移动视口 390×844 点亮截图：看盘（快照卡如实「—」）/ AI 日报（双报告 period 徽标）/ Agent 对话（真实流式回答 + 系统通道徽标 + tokens 9935 页脚）；
- 全 reactor 8 模块绿（含票06 后端 25 例新增测试）。
