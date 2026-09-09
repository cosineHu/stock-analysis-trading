import { Newspaper } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { AiDailyPage } from './AiDailyPage'

/**
 * AI 日报扩展（票 M5-03）—— src/custom/ 自动发现挂载（§10.5 extensions 插槽先例）：
 * 路由 /ai/daily（静态绝对路径，不覆盖核心路由）+ 侧边栏导航项「AI 日报」。
 * 页面 = 报告列表（/api/ai/reports 分页）+ 详情（披露五元组横幅 + content_html
 * iframe sandbox 受控渲染，见 AiDailyPage.tsx 文件头说明）。
 * vendor 核心文件 0 diff：本扩展全部文件位于 custom/ai-daily/ 内。
 */
const extension: FrontendExtension = {
  id: 'ai.daily',
  apiVersion: 1,
  routes: [
    { id: 'ai-daily', path: '/ai/daily', component: AiDailyPage },
  ],
  navigation: [
    {
      id: 'ai-daily',
      routeId: 'ai-daily',
      label: 'AI 日报',
      icon: Newspaper,
      order: 460,
    },
  ],
}

export default extension
