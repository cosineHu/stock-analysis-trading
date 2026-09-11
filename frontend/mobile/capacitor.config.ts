import type { CapacitorConfig } from '@capacitor/cli'

// Capacitor 壳配置（M10a 票03 / spec §11.5-2 形态②）。
// 构建链见 CAPACITOR.md：pnpm build:web → cap:sync → android/gradlew assembleDebug。
//
// server 两项附加开关的原因（同局域网 http 后端冒烟必需）：
//  - cleartext: true —— API 28+ 默认禁明文 http；局域网后端（http://192.168.x.x:8080）需放行。
//    公网部署（M10b）后端上 https 后可移除。
//  - allowMixedContent: true —— WebView 页面运行在 androidScheme https（https://localhost）
//    之上，fetch http:// 后端属混合内容，默认被 WebView 拦截。
const config: CapacitorConfig = {
  appId: 'com.cosine.workbench',
  appName: '量化工作台',
  webDir: 'dist',
  server: {
    androidScheme: 'https',
    cleartext: true,
  },
  android: {
    allowMixedContent: true,
  },
  plugins: {
    // fetch/XHR 走原生层——WebView(https://localhost) 对 http 后端属跨域，无 CORS 头
    // 会被浏览器层拦截；原生层无此限制（PWA/Web 运行时不打补丁，行为不变）
    CapacitorHttp: {
      enabled: true,
    },
  },
}

export default config
