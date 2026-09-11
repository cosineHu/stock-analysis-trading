import { PieChart } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { FundPage } from './FundPage'

/**
 * 基金扩展（§10.11 基金 MVP）—— src/custom/ 自动发现挂载（heatmap/knowledge
 * 先例）：路由 /fund + 侧边栏导航项「基金」。页面 = 基金代码查询输入（6 位代码，
 * 可选类型 otc/exchange/reits/auto）→ 资料卡（名称/类型/经理/规模）+ 净值历史
 * 列表 + ETF/LOF 场内快照区（红涨绿跌）。vendor 核心文件 0 diff。
 */
const extension: FrontendExtension = {
  id: 'stock.fund',
  apiVersion: 1,
  routes: [{ id: 'fund', path: '/fund', component: FundPage }],
  navigation: [
    {
      id: 'fund',
      routeId: 'fund',
      label: '基金',
      icon: PieChart,
      order: 490,
    },
  ],
}

export default extension
