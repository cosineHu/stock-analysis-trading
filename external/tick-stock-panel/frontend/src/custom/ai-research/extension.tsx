import { Bot } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { AiResearchPage } from './AiResearchPage'

/**
 * 研究 Agent 扩展（票 M6-05）—— src/custom/ 自动发现挂载（§10.5 extensions 插槽，
 * ai-daily 先例）：路由 /ai/research（静态绝对路径，不覆盖核心路由）+ 侧边栏导航项
 * 「研究 Agent」。页面 = 会话列表侧栏 + 对话消息流 + SSE 流式渲染（text/thinking/
 * 工具卡片增量），run_backtest 结果 run card 深链 /backtest?run={run_id}，
 * HITL confirm_required 空载本地态，key_source=system 显示「系统通道」徽标。
 * vendor 核心文件 0 diff：本扩展全部文件位于 custom/ai-research/ 内。
 */
const extension: FrontendExtension = {
  id: 'ai.research',
  apiVersion: 1,
  routes: [
    { id: 'ai-research', path: '/ai/research', component: AiResearchPage },
  ],
  navigation: [
    {
      id: 'ai-research',
      routeId: 'ai-research',
      label: '研究 Agent',
      icon: Bot,
      order: 465,
    },
  ],
}

export default extension
