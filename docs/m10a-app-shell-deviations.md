# M10a App 端前置 + Capacitor 壳骨架 — Deviations

> 2026-09-11 · M10a 四票收口（grilling 全按推荐：分期启动 / Android 先 / 无公网部署——壳可配置地址 / 极光预选 / 生物识别后续）。

## A. 分期边界（Q1-A）

M10a = 后端三件套（token 认证 + 设备注册 + 版本协商）+ Capacitor 壳骨架；推送通道实接（极光）、iOS/TestFlight、生物识别、公网部署、商店分发 → **M10b**（前置：公网可达后端 + 极光账号）。

## B. token 设计要点（票01）

- access = 自写 HS256 JWT（~90 行，不引新依赖；`app.token.jwt-secret` 缺省 dev 派生串，生产必换）；refresh = opaque 256bit，库存 SHA-256 hex（原文零落库零日志）。
- **轮换语义偏移**：`UNIQUE(user_id, device_id)` 决定一设备一行 → 轮换 = 原行覆盖 hash + 回 ACTIVE（ROTATED 保留于状态机/CHECK，无法驻留）；旧 refresh 因覆盖立即失配，防重放验收口径不变（FlowTest 在案）。
- **吊销即刻生效**：Bearer 过滤器逐请求核对 auth_tokens 行 ACTIVE（JWT 30min 自然过期不作为信任窗口），顺带触碰 last_seen。
- 过滤器装配：非 bean 的 OncePerRequestFilter（防 servlet 容器全局链双跑），principal=username + ROLE_* 与 session 通道一致——受保护端点双通道零改动。

## C. Capacitor 壳要点（票03）

- **cap:sync 用 `vite build --base=/`**（偏离字面脚本）：vite base `/m/` 在 Capacitor 根路径托管下资产 404（SPA 回落返 HTML → 白屏）；Web `pnpm build` 完全未动。M10b 后端上 https 后可移除 cleartext/mixed-content 临时开关。
- 原生壳内 **SSE 与 Web Push 不可用**（EventSource 无法携带 Bearer）——如实记为 M10b 边界；锁屏推送替代路径 = 极光通道（M10b）。
- device_id 为 localStorage 持久随机 id（未接 @capacitor/device；登出不清——设备身份与会话解耦）。
- npx 被 NVM 信任策略拦截（NVM4306）：cap CLI 经 `node node_modules/@capacitor/cli/bin/capacitor` 直调。

## D. 验证面

- AuthTokenFlowTest 9/9：min-version 免认证 → login → Bearer 访问 → refresh 轮换（旧重放 401 防重放）→ revoke 单设备即刻失效（他设备不受影响）→ devices 清单（凭据不回显）→ 设备注册 upsert → 渠道值集宽化断言；全量 start 267 绿。
- mobile：tsc -b / vite build / cap:sync 全绿；oxlint 0 错误；CAPACITOR.md 七步真机冒烟清单在案（APK 构建需本机 Android SDK，CI 不出包）。

## E. M10b 前置清单

公网可达后端（部署形态决策）；极光账号与 appKey；iOS 线待 Apple 账号决策；access JWT 可加 jti 强唯一（M10b 顺手）；last_seen 节流写（量大时）。
