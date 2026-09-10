import { GitCompareArrows } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { UpstreamSyncPage } from './UpstreamSyncPage'

/**
 * 上游同步扩展（票 M7-02）—— src/custom/ 自动发现挂载（§10.5 extensions 插槽，
 * ai-research 先例）：路由 /upstream（静态绝对路径，不覆盖核心路由）+ 侧边栏导航项
 * 「上游同步」（order 470：研究 Agent 465 之后、策略观察 500 之前）。页面 = 6 上游
 * checkpoint 卡片网格（tier/状态徽标 + pinned→head 短 hash）+ Tier C port-trace
 * 表格 + 缓存刷新（POST /api/upstream/refresh，结果缓存约 10 分钟）。
 * vendor 核心文件 0 diff：本扩展全部文件位于 custom/upstream-sync/ 内。
 */
const extension: FrontendExtension = {
  id: 'upstream-sync',
  apiVersion: 1,
  routes: [
    { id: 'upstream-sync', path: '/upstream', component: UpstreamSyncPage },
  ],
  navigation: [
    {
      id: 'upstream-sync',
      routeId: 'upstream-sync',
      label: '上游同步',
      icon: GitCompareArrows,
      order: 470,
    },
  ],
}

export default extension
