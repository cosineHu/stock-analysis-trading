# workbench-mobile（frontend/mobile）

量化交易智能工作台移动端 —— mobile-first PWA（M9，自研新工程，非 vendored 插槽）。
设计基线：[.scratch/m9-mobile-pwa/spec.md](../../.scratch/m9-mobile-pwa/spec.md)。

## 技术栈

- React 18 + TypeScript + Vite（`base: '/m/'`）
- Tailwind CSS v4（`@tailwindcss/vite` 插件；**深色为默认**：`html.dark` + `data-prefers-color-scheme=dark` 常驻）
- antd-mobile 5（组件）+ lucide-react（图标）
- react-router-dom 7（`basename='/m/'`）
- @tanstack/react-query 5（desktop 同族栈）
- vite-plugin-pwa 1（manifest + Workbox SW）

## 启动

```bash
pnpm install
BACKEND_PORT=8080 pnpm dev     # Windows PowerShell: $env:BACKEND_PORT='8080'; pnpm dev
```

- dev 服务：http://localhost:5173/m/ （`/api` 代理到 `http://127.0.0.1:$BACKEND_PORT`，缺省 8080）
- 类型检查：`node node_modules/typescript/bin/tsc --noEmit`（或 `pnpm tsc -b` 等价）
- 生产构建：`pnpm build`（产物 `dist/`，票 07 由 adapter 托管到同域 `/m/`）

## PWA 说明

- **manifest**：名称「量化工作台」/ `display: standalone` / theme & background `#0b1220` / 192+512 图标
  （占位图标由 `scripts/generate-pwa-icons.mjs` 纯 Node 生成，可替换为正式设计稿）
- **Service Worker**：`registerType: 'autoUpdate'`；Workbox `navigateFallback: '/m/'` 壳缓存
  （导航请求离线回落到应用壳；`/api/*` 明确不回落，永远走网络）；`devOptions.enabled=false`（dev 不注册 SW）
- **安装**：构建产物经 HTTPS（或 adapter 同域部署）后浏览器出现安装引导
- **safe-area**：`viewport-fit=cover` + 布局壳 `env(safe-area-inset-*)`（顶栏顶部 / TabBar 底部）

## 认证（spec Q2）

同域 `/m/` 路径 + Redis session cookie 与桌面端共享，零新认证面：

- 登录：`POST /api/auth/login`（`{username,password}`，200 置 cookie）
- 当前用户：`GET /api/auth/me`；退出：`POST /api/auth/logout`
- `src/api/client.ts`：同源 `/api` 前缀 fetch + cookie 自动携带 + COLA 信封解包
  （失败 → `ApiError(message, errCode)`；`SingleResponse` 成功 → 解包 `data`）+ **401 统一跳 `/m/login`**

## 路由

| 路径 | 页面 | 状态 |
|---|---|---|
| `/m/` | 看盘（tab1） | 占位 → 票02 |
| `/m/watchlist` | 自选（tab2） | 占位 → 票02 |
| `/m/alerts` | 提醒（tab3） | 占位 → 票03 |
| `/m/daily` | AI 日报（tab4） | 占位 → 票04 |
| `/m/me` | 我的（tab5）：用户/数据源状态/退出 | **本票已实现** |
| `/m/login` | 登录（无壳） | **本票已实现** |
| `/m/events` `/m/heatmap` `/m/research` `/m/track` `/m/settings` | 有壳非 tab 页 | 占位 → 票05 |
