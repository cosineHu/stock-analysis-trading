import { BarChart3 } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { StockDetailPage } from './StockDetailPage'

/**
 * 个股详情扩展（用户目标 2026-09-13，参考「行情小助手」/stock/detail 面）——
 * src/custom/ 自动发现挂载（heatmap/fund 先例，vendor 核心文件 0 diff）：
 * 路由 /stock-detail + 侧边栏导航「股票详情」。页面 = 代码查询 → 快照卡
 * （价/涨跌/量/额/换手/高低开收）+ 技术指标（MA5-60/量比/连板连跌）+ 所属概念
 * 热度（fuyao THS 概念涨跌）+ 待接通区块诚实卡（资金流向/机构持仓/最新资讯/
 * 财务——无真实数据源注记，接通后自动点亮）。数据面 = GET /api/stock/detail
 * （StockDetailQryExe 单请求聚合，公共只读市场面）。
 */
const extension: FrontendExtension = {
  id: 'stock.detail',
  apiVersion: 1,
  routes: [{ id: 'stock-detail', path: '/stock-detail', component: StockDetailPage }],
  navigation: [
    {
      id: 'stock-detail',
      routeId: 'stock-detail',
      label: '股票详情',
      icon: BarChart3,
      order: 485,
    },
  ],
}

export default extension
