# Capacitor 壳（M10a 票03）

mobile 工程的 Android 原生壳：webDir=dist、appId `com.cosine.workbench`、appName 量化工作台、
`androidScheme: https`（配置见 [capacitor.config.ts](capacitor.config.ts)）。Web PWA 行为不变，
原生壳走 token 认证双通道（spec §11.5-1，冻结契约票 01）。

- 平台：`@capacitor/core`（deps）+ `@capacitor/cli` / `@capacitor/android`（devDeps）
- Android 模板：minSdk 24 / compile+target 36 / Gradle 8.14.3 / AGP 8.13.0（`android/` 已生成并入库）
- `android/` 自带 Android 模板 .gitignore（构建产物不入库，平台工程本体入库）

## 构建链（本地出 APK；CI 不出包）

```bash
pnpm install
pnpm cap:sync                # tsc -b && vite build --base=/ && cap sync android
cd android && ./gradlew assembleDebug   # Windows: gradlew.bat assembleDebug
# 产物 android/app/build/outputs/apk/debug/app-debug.apk
```

注意事项：

- **`cap:sync` 里 vite 用 `--base=/`**（与 Web 构建 `pnpm build` 的 base `/m/` 不同）：
  Capacitor 本地服务把 dist 挂在 WebView 根路径（`https://localhost/`），若沿用 `/m/` base，
  `/m/assets/*` 在壳内 404（SPA 回落返回 HTML → 白屏）。Web 部署仍用 `pnpm build`，互不影响。
- 原生壳内 router `basename='/'`（见 `src/main.tsx`，按 `isNative()` 切换）；PWA Service Worker
  仅 Web 注册（同文件门控）。
- `npx cap <cmd>` 被本机 NVM 信任策略拦截时的替代：`node node_modules/@capacitor/cli/bin/capacitor <cmd>`
  （`pnpm run cap:sync` 不受影响）。
- gradle 构建需 Android SDK（`local.properties` 的 `sdk.dir` 或 `ANDROID_HOME`）+ JDK 21+；
  `cap sync` 首次后如增删 Capacitor 插件需再次 sync。

## API 地址配置（原生壳专用）

- 原生环境 fetch 不再同源：`src/api/client.ts` 按 `isNative()` 取 `getApiBase()` 拼
  绝对地址；配置存 localStorage `app.api_base`（`src/api/native.ts`）。
- **默认空**：登录页（原生分支）顶部显示「后端 API 地址」输入框（如 `http://192.168.1.10:8080`），
  未填不能登录；登录后可在 **我的 tab → 原生壳设置** 修改（保存即生效并重拉全部查询）。
- 后端与手机须同一局域网；后端默认端口 8080（`BACKEND_PORT` 同 desktop 惯例）。
- 明文 http：`server.cleartext: true` + `android.allowMixedContent: true` 已在
  capacitor.config.ts 打开（WebView 运行在 https(scheme) 之上，且 API 28+ 默认禁明文）。
  公网部署（M10b）后端上 https 后可移除。

## 原生 token 认证（冻结契约，票 01）

- 登录：`POST /api/auth/token/login` `{username,password,device_id,device_name?}` →
  `{access_token, refresh_token, token_type:"Bearer", expires_in:1800, device_id}`。
  `device_id` = localStorage 持久随机 id（未接 @capacitor/device 插件，重新登录同设备）；
  `device_name` = UA 摘要（如 `Android 14 · SM-S918B`）。
- 后续请求自动附 `Authorization: Bearer <access_token>`（与后端 cookie session 并存的双通道）。
- **401 自动刷新**：持 refresh 时自动 `POST /api/auth/token/refresh` `{device_id, refresh_token}`
  一次并重放原请求；重放仍 401 或 refresh 失效 → 清本地 token、跳登录页。
- token 存取：localStorage `app.token.access` / `app.token.refresh`；Web 环境全程不触碰
  （cookie session 原路径不变）。
- 逻辑收敛为纯函数（apiBase 校验/拼接、token 对解析、UA 摘要、401 重放判定等，见
  `src/api/native.ts`）；mobile 无测试框架，以纯函数形态留可测面，门禁 = `tsc -b` + build 绿。

## 真机冒烟清单（同局域网）

1. `pnpm cap:sync && cd android && gradlew assembleDebug`，APK 装机启动 → 进入登录页，
   出现「后端 API 地址」输入框。
2. 填 `http://<PC 局域网 IP>:8080` + 用户名密码 → 登录成功进入看盘 tab。
3. 我的 tab：显示用户名/角色、数据源状态（Bearer 通了受保护 GET）。
4. 我的 tab → 原生壳设置：修改 API 地址保存 → 数据源状态刷新（新地址生效）。
5. 自选 tab 增删标的（DELETE 端点走绝对地址）。
6. 授权过期冒烟（可选）：后端改 `app.token.jwt-secret` 重启 → 任一请求 401 → 自动 refresh →
   （refresh 同样失效时）回登录页，无死循环。
7. 推送：本期仅预留（极光实接 + `POST /api/devices/register` 为 M10b）；原生壳内 Web Push /
   SSE 提醒流（AlertsPage EventSource）不可用——EventSource 无法携带 Bearer 头，待后端
   支持 token 查询参数或 Capacitor HTTP 插件方案（遗留）。

## 已知边界 / 遗留

- gradle assembleDebug 未在本仓 CI 验证（CI 不出包，本机按上文构建链执行）。
- SSE（/m/alerts 提醒流、AI 研报流）与 Web Push 订阅在原生壳内不可用（同上遗留）。
- 退出登录暂为本地清 token；`POST /api/auth/token/revoke` 吊销接入为 M10b（后端票 01 已就绪）。
