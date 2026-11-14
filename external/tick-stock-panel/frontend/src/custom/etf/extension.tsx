import { TrendingUp } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { EtfPage } from './EtfPage'

/**
 * ETF 看板扩展（§四十一）—— src/custom/ 自动发现挂载（fund/heatmap 先例）：
 * 路由 /etf + 侧边栏导航项「ETF」。页面 = 覆盖率条（/api/data/status 的
 * etf_daily/etf_enriched 卡）+ 看板表（instruments_etf 目录 × kline_etf_enriched
 * 最新分区投影，/api/etf/board，零外呼纯本地数据面；涨跌幅/收盘/量额，可排序
 * 可过滤）+ 行详情（/api/kline/daily 面路由日K 30 行 + /api/fund/snapshot
 * 场内档实时快照）。vendor 核心文件 0 diff。
 */
const extension: FrontendExtension = {
  id: 'stock.etf',
  apiVersion: 1,
  routes: [{ id: 'etf', path: '/etf', component: EtfPage }],
  navigation: [
    {
      id: 'etf',
      routeId: 'etf',
      label: 'ETF',
      icon: TrendingUp,
      order: 495,
    },
  ],
}

export default extension
