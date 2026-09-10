import { Flame } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { HeatmapPage } from './HeatmapPage'

/**
 * 板块热力图扩展（票 M8-03）—— src/custom/ 自动发现挂载（§10.5 extensions 插槽，
 * ai-research 先例）：路由 /heatmap（静态绝对路径，不覆盖核心路由）+ 侧边栏导航项
 * 「板块热力」。页面 = tag 四 tab（概念/行业/区域/特色）+ ECharts treemap（红涨
 * 绿跌着色、面积=member_count 等比/null 等面积、label 显示板块名+涨跌幅）+ 点击
 * 板块快照详情侧栏（MVP 无成分下钻，显示板块快照原文）+ degraded 黄条 + 空态。
 * vendor 核心文件 0 diff：本扩展全部文件位于 custom/heatmap/ 内。
 */
const extension: FrontendExtension = {
  id: 'stock.heatmap',
  apiVersion: 1,
  routes: [
    { id: 'heatmap', path: '/heatmap', component: HeatmapPage },
  ],
  navigation: [
    {
      id: 'heatmap',
      routeId: 'heatmap',
      label: '板块热力',
      icon: Flame,
      order: 475,
    },
  ],
}

export default extension
