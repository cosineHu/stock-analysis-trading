import { BookOpen } from 'lucide-react'
import type { FrontendExtension } from '@/extensions/types'
import { KnowledgePage } from './KnowledgePage'

/**
 * 研究知识库扩展（§10.9 雏形）—— src/custom/ 自动发现挂载（heatmap 第四例）：
 * 路由 /knowledge + 侧边栏导航项「知识库」。列表（period 徽标/结论归档徽标）+
 * 详情（结论卡片 胜率/累乘收益/对照基准 + 正文 iframe sandbox 受控渲染）+
 * ADMIN 归档结论表单（零编造：conclusion 仅显式写入）。vendor 核心文件 0 diff。
 */
const extension: FrontendExtension = {
  id: 'stock.knowledge',
  apiVersion: 1,
  routes: [{ id: 'knowledge', path: '/knowledge', component: KnowledgePage }],
  navigation: [
    {
      id: 'knowledge',
      routeId: 'knowledge',
      label: '知识库',
      icon: BookOpen,
      order: 480,
    },
  ],
}

export default extension
