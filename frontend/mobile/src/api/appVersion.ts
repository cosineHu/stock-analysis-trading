// App 版本协商 API（M99，M10a 票02 的消费端）：GET /api/app/min-version 免认证
// （App 启动期无凭据即可协商，WebSecurityConfig 白名单）。后端缺省 min/latest
// 均 "0.0.0" = 不强制任何版本。
//
// 只对**原生壳**有意义：Web PWA 走 workbox autoUpdate（新 SW 接管即自动刷新），
// 没有「用户留在旧版本」这回事；原生包是应用商店分发的，装了就得靠提示升级。
//
// 比较逻辑在 lib/version.ts（纯函数，可 node:test 直测——本文件 import 了
// ./client 依赖 fetch/DOM，无法直测）。

import { apiGet } from './client'

export { compareVersion, needsUpgrade } from '../lib/version'

export interface MinVersionInfo {
  min_version: string
  latest_version: string
}

export const appVersionApi = {
  /** 免认证（App 首登前置面）——启动期可直接调。 */
  minVersion: () => apiGet<MinVersionInfo>('/app/min-version'),
}
