# Capacitor 壳（M10a 票03）

## ⚠️ 双构建纪律（必读）：dist 只有一份，两种 base

- **后端托管 /m/（PWA）**：`vite build`（默认 base=/m/）——dist/index.html 引用 /m/assets/*；
- **Capacitor APK**：`vite build --base=/ && cap sync android`——assets 进 android/ 壳；
- **每次跑完 cap:sync 构建完 APK，必须再跑一次 `vite build` 恢复 /m/ 托管态**——
  否则 8080/m/ 白页（index.html 引用 /assets/* 在后端 404）。
- 桌面 dev（3011）启动须带 `BACKEND_PORT=8080`（默认 3018 → proxy ECONNREFUSED 白屏）。

## 已验证构建命令（2026-09-11 实测，JDK21 + 命令行 SDK）

前置一次性：①Android SDK 装在 `C:/Applications/android_sdk`（cmdline-tools 需 `latest/` 标准层布局）；②JDK21 在 `C:/Applications/Java/jdk-21`；③`sdkmanager --licenses` + 装 `platforms;android-36 build-tools;36.0.0 platform-tools`；④android/local.properties 写 `sdk.dir=C:/Applications/android_sdk`（**正斜杠**，反斜杠转义会被 properties 规范吞掉成非法卷标）；⑤全局 GRADLE_USER_HOME（D:\gradle-8.4\init.d）的 init.gradle 含 http:// Bstek 仓库会卡死新 Gradle——构建时显式 `GRADLE_USER_HOME=C:/Users/11459/.gradle` 绕开（该目录 init.d 已放 Aliyun 镜像脚本）；⑥gradle-wrapper distributionUrl 已切腾讯镜像。

```bash
cd frontend/mobile
pnpm run cap:sync
cd android
JAVA_HOME=C:/Applications/Java/jdk-21 GRADLE_USER_HOME=C:/Users/11459/.gradle ./gradlew assembleDebug --no-daemon
# 产物：android/app/build/outputs/apk/debug/app-debug.apk（实测 7.17MB，95 tasks，6m19s）
```

## 装 Android Studio 后的三步（M10b 接线已完成，零改动可构建）

本机（开发机）当前无 Android SDK / 合适 JDK，代码接线已全部就绪；装完 Android Studio 后：

1. 用 Android Studio **打开 `frontend/mobile/android/`**（File → Open 选该目录），IDE 会
   自动下载缺失组件（Gradle 8.14.3 发行版、AGP 8.13.0、SDK Platform 36、Build-Tools 36.0.0、
   Platform-Tools；接受 license 即可）。
2. `local.properties`（`sdk.dir`）由 Android Studio **自动生成**，无需手写、不入库。
3. 构建出包：直接 IDE 里 Build → Build APK，或终端用 Android Studio 自带 JBR 跑：
   `JAVA_HOME="<Android Studio 安装目录>/jbr" ./gradlew assembleDebug`
   （Windows PowerShell 设 `$env:JAVA_HOME`；JDK 17–21 均可）。产物
   `android/app/build/outputs/apk/debug/app-debug.apk`。

> 极光 AppKey 注入零操作：`android/app/build.gradle` 构建期自动解析仓库根 `.env` 的
> `JPUSH_APP_KEY` 注入 manifestPlaceholders（`.env` 已配置即生效；未配置也能构建，
> 仅推送不可用）。改 .env 后需重新跑 `pnpm cap:sync`（web 资产）并重新出包。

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
- NDJSON/SSE 流式请求同样走 `src/api/client.ts` 的 `rawStreamingFetch`：Web 保留同源 cookie，原生用 API base + Bearer + 同一 refresh/replay；SSE 由 `src/api/sseStream.ts` 解析，页面分别持有重连策略并通过 AbortSignal 释放 reader。凭据不放 URL。Research session SSE 与 Backtest strategy stream 已输出 wire event id 并支持 `Last-Event-ID`；实时告警流仍无 wire ID（用历史 catch-up），Backtest optimize-robust/walkforward 没有回放历史，不支持 cursor resume。断线续传依各端点契约，不能把客户端自动重连误认为 Last-Event-ID 恢复。

## 真机冒烟清单（同局域网）

1. `pnpm cap:sync && cd android && gradlew assembleDebug`，APK 装机启动 → 进入登录页，
   出现「后端 API 地址」输入框。
2. 填 `http://<PC 局域网 IP>:8080` + 用户名密码 → 登录成功进入看盘 tab。
3. 我的 tab：显示用户名/角色、数据源状态（Bearer 通了受保护 GET）。
4. 我的 tab → 原生壳设置：修改 API 地址保存 → 数据源状态刷新（新地址生效）。
5. 自选 tab 增删标的（DELETE 端点走绝对地址）。
6. 授权过期冒烟（可选）：后端改 `app.token.jwt-secret` 重启 → 任一请求 401 → 自动 refresh →
   （refresh 同样失效时）回登录页，无死循环。
7. 推送（M10b 已接线，待真机验证）：Android 13+ 首启弹通知权限；登录成功后 10s/60s 内
   （rid 就绪即上报）后端 `device` 表应出现 `platform=android, channel=jpush` 记录；
   极光控制台按 registration_id 下发测试推送 → 通知栏可达。rid 仅落库上报，应用内不显示/不打日志。
8. 原生壳内 Web Push / SSE 提醒流（AlertsPage EventSource）不可用——EventSource 无法携带
   Bearer 头，待后端支持 token 查询参数或 Capacitor HTTP 插件方案（遗留）。

## 极光推送接线（M10b，仅自有通道）

- **libs**（`android/app/libs/`，入库）：`jpush-android-6.2.1.jar`、`jcore-android-5.5.1.aar`
  （含 arm64 so）、`joperate-android-2.2.0.jar`；厂商通道插件 jar 刻意未引入（本期不接）。
- **gradle**（`android/app/build.gradle`）：jpush/joperate 经既有 `fileTree(*.jar)` 引入；
  jcore 为 aar 须 `flatDir` + `implementation(name: 'jcore-android-5.5.1', ext: 'aar')`；
  `manifestPlaceholders` 注入 `JPUSH_PKGNAME` / `JPUSH_APPKEY`（构建期解析仓库根 `.env`
  的 `JPUSH_APP_KEY`，客户端公开值）/ `JPUSH_CHANNEL="workbench"`。Master Secret 不进任何构建文件。
- **manifest**（`app/src/main/AndroidManifest.xml`）：手工合并 SDK 清单 Required 段——
  `JPUSH_MESSAGE` signature 权限、`INTERNET`/`ACCESS_NETWORK_STATE`/`POST_NOTIFICATIONS`、
  jpush_config 组件（PopWinActivity/PushActivity/SchedulerReceiver/DataProvider/JNotifyActivity/
  JTransitActivity/PushService/PushReceiver/AlarmReceiver/AsusPushMessageReceiver）、
  `JPUSH_CHANNEL`+`JPUSH_APPKEY` meta-data、`InitProvider`；`tools:overrideLibrary` 抹平
  jcore minSdk 19。SDK res（通知布局/样式 `jpush_style.xml` 等）已拷入 `app/src/main/res/`。
  厂商段（xiaomi/huawei/oppo/vivo/meizu/honor/fcm）与 jmrtc/location 权限未合并
  （无对应插件 jar，合并即缺 placeholder/缺类）。
- **原生桥**：`com.cosine.workbench.push.JPushPlugin`（`@CapacitorPlugin(name="JPush")`），
  `load()` 里 `setDebugMode(false)+init`；`MainActivity` 于 `super.onCreate` 前
  `registerPlugin(JPushPlugin.class)`，Android 13+ 动态申请 `POST_NOTIFICATIONS`。
- **JS 上报**：`src/api/jpush.ts`——`registerPlugin('JPush')` 代理取 rid（空串=未就绪），
  已登录（localStorage 有 access token）则 `POST /api/devices/register`
  `{platform:"android",channel:"jpush",token:rid,app_version:"0.0.0"}`（走 client.ts 的
  apiBase+Bearer）；调度点 = 启动 10s/60s（`main.tsx` isNative 分支）+ 登录成功后再一轮
  （`LoginPage.tsx`）。幂等 upsert（后端按 user+platform+channel）。

## 已知边界 / 遗留

- gradle assembleDebug 未在本仓 CI 验证（CI 不出包）；M10b 接线后开发机亦未出包验证
  （本机无 Android SDK/JDK，见顶部三步，用户装 Android Studio 后即可构建）。
- 极光仅接自有通道：厂商通道（华为/小米/OPPO/vivo/荣耀/魅族/FCM）未接，对应机型后台
  杀进程后推送到达率受自有通道限制；后续接厂商通道需引入对应插件 jar + manifest 厂商段
  + 各自 placeholder。
- 极光 registration_id 上报依赖 JPush 异步注册成功 + 用户已登录；两者都满足前不落库，
  靠 10s/60s 调度兜底（弱网/极光侧故障时本次会话可能不上报，属预期降级）。
- SSE（/m/alerts 提醒流、AI 研报流）与 Web Push 订阅在原生壳内不可用（同上遗留）。
- 退出登录暂为本地清 token；`POST /api/auth/token/revoke` 吊销接入为 M10b（后端票 01 已就绪）。
