import { Radar } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { ObservePage } from './ObservePage'

/**
 * 策略观察扩展（票 M4-10）—— src/custom/ 自动发现挂载：
 * 路由 /track/observe（静态绝对路径，不覆盖核心路由）+ 侧边栏导航项。
 * vendor 核心文件 0 diff：本扩展全部文件位于 custom/stock-observe/ 内。
 */
const extension: FrontendExtension = {
  id: 'stock.observe',
  apiVersion: 1,
  routes: [
    { id: 'stock-observe', path: '/track/observe', component: ObservePage },
  ],
  navigation: [
    {
      id: 'stock-observe',
      routeId: 'stock-observe',
      label: '策略观察',
      icon: Radar,
      order: 500,
    },
  ],
}

export default extension
