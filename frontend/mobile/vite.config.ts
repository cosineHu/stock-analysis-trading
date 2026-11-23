import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import tailwindcss from '@tailwindcss/vite'
import { VitePWA } from 'vite-plugin-pwa'

// 后端代理目标：BACKEND_PORT 惯例与 desktop（external/tick-stock-panel）同款，
// 缺省 8080（本仓 Java COLA start 模块端口）。
const backendPort = process.env.BACKEND_PORT || '8080'
const backendTarget = `http://127.0.0.1:${backendPort}`

export default defineConfig({
  // spec Q2：同域 /m/ 路径托管，dev/build 双态一致
  base: '/m/',
  build: {
    rollupOptions: {
      output: {
        // vendor 稳定缓存（路由分包配套，见 src/App.tsx）：react 族与 antd-mobile
        // 独立成 chunk，页面代码改动不再打掉 vendor 的内容 hash；echarts 不在此列
        // ——它只被懒加载的热力图页消费，rollup 自动归入该路由异步 chunk。
        // 函数形态：vite 8 本处类型只收 GetManualChunk（对象形态 TS2769），
        // 且能顺带把 antd-mobile 的私有依赖（@use-gesture 族）圈进同一 chunk
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined
          if (id.includes('antd-mobile') || id.includes('@use-gesture')) {
            return 'vendor-ui'
          }
          if (/\/node_modules\/(\.?react|react-dom|react-router|react-router-dom|scheduler)\//.test(id)) {
            return 'vendor-react'
          }
          return undefined
        },
      },
    },
  },
  plugins: [
    react(),
    tailwindcss(),
    VitePWA({
      // spec Q4：manifest + SW 静态壳缓存；autoUpdate = 新 SW 接管后自动刷新
      registerType: 'autoUpdate',
      includeAssets: ['favicon.svg'],
      manifest: {
        name: '量化工作台',
        short_name: '量化工作台',
        description: '量化交易智能工作台移动端（M9 PWA）',
        lang: 'zh-CN',
        theme_color: '#0b1220',
        background_color: '#0b1220',
        display: 'standalone',
        start_url: '/m/',
        scope: '/m/',
        icons: [
          { src: 'pwa-192x192.png', sizes: '192x192', type: 'image/png' },
          { src: 'pwa-512x512.png', sizes: '512x512', type: 'image/png' },
          {
            src: 'pwa-512x512.png',
            sizes: '512x512',
            type: 'image/png',
            purpose: 'maskable',
          },
        ],
      },
      workbox: {
        // SPA 壳缓存：所有导航请求回落到 /m/ 壳；/api 与推送日志诊断位不回落
        navigateFallback: '/m/',
        navigateFallbackDenylist: [/^\/api\//, /^\/m\/__last-push$/],
        // 票 08：push/notificationclick 监听挂进主 SW（importScripts 共享全局作用域）；
        // v=N 查询参数让片段更新可被 SW 版本化发现（片段不在 precache 清单）。
        // v4（M103）：片段改为优先消费后端 `path`，深链表与后端对齐。
        importScripts: ['/m/push-sw.js?v=4'],
      },
      devOptions: {
        enabled: false,
      },
    }),
  ],
  server: {
    proxy: {
      // dev 时 /api 转发到后端（cookie 同源透传，session 共享）
      '/api': backendTarget,
    },
  },
})
