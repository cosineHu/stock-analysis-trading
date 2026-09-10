import { CalendarRange } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { AiEventsPage } from './AiEventsPage'

/**
 * 事件日历扩展（票 M8，spec §10.4）—— src/custom/ 自动发现挂载（ai-research 先例）：
 * 路由 /ai/events + 侧边栏导航项「事件日历」。页面 = 财经事件窗口/手工事件时间线
 * （规则窗口 id ew-* + manual 录入）+ 盘前风向标面 + 手工录入表单（ADMIN，外部日程
 * 以官方公布为准零预填）+ 事件详情/个股级预约披露/事件影响 AI 分析（触发 + verdict
 * 渲染 + §10.7 五元组披露）。vendor 核心文件 0 diff：本扩展全部文件位于 custom/ai-events/ 内。
 */
const extension: FrontendExtension = {
  id: 'ai.events',
  apiVersion: 1,
  routes: [
    { id: 'ai-events', path: '/ai/events', component: AiEventsPage },
  ],
  navigation: [
    {
      id: 'ai-events',
      routeId: 'ai-events',
      label: '事件日历',
      icon: CalendarRange,
      order: 466,
    },
  ],
}

export default extension
