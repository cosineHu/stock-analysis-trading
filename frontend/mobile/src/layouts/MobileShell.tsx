import { Outlet, useLocation, useNavigate } from 'react-router-dom'
import OnlineBanner from '../components/OnlineBanner'
import { TabBar } from 'antd-mobile'
import type { LucideIcon } from 'lucide-react'
import { BellRing, ChartCandlestick, Globe2, Newspaper, Search, UserRound } from 'lucide-react'

// 布局壳（票 01；tab 重构 mobile-capabilities 票）：顶栏（页面标题）+ 内容区 +
// 底部 tab（核心 5）。tab1=市场全景（无个人配置也有内容），tab2=自选看盘；
// 分组管理（/watchlist）降级为页内入口不占 tab。safe-area：header 顶 inset-top
// （刘海屏）、nav 底 inset-bottom（Home indicator）。

interface TabItem {
  key: string
  title: string
  icon: LucideIcon
}

const TABS: TabItem[] = [
  { key: '/', title: '市场', icon: Globe2 },
  { key: '/watch', title: '自选', icon: ChartCandlestick },
  { key: '/alerts', title: '提醒', icon: BellRing },
  { key: '/daily', title: '日报', icon: Newspaper },
  { key: '/me', title: '我的', icon: UserRound },
]

/** 顶栏标题表：5 tab + 有壳非 tab 页（分组管理/事件/热力/对话/观察/设置 + 知识库/基金/连板梯队/概念行业） */
const TITLES: Record<string, string> = {
  '/': '市场',
  '/watch': '自选',
  '/watchlist': '自选分组',
  '/alerts': '监控提醒',
  '/daily': 'AI 日报',
  '/me': '我的',
  '/events': '事件日历',
  '/heatmap': '热力图',
  '/research': 'Agent 对话',
  '/track': '策略观察',
  '/settings': '设置',
  '/knowledge': '知识库',
  '/fund': '基金',
  '/limit-ladder': '连板梯队',
  '/concept-analysis': '概念·行业',
  '/stock-detail': '股票详情',
  '/sync': '数据同步',
  '/assistant': 'AI 助手',
  '/lots': '持仓台账',
  '/abnormal': '异动雷达',
  '/recap': '复盘数据',
  '/signals': '信号库',
  '/factors': '因子库',
  '/rps': '板块轮动',
  '/screener': '智能选股',
  '/paper': '模拟盘',
  '/etf': 'ETF 看板',
  // 以下四页经「我的 → 更多功能」/市场磁贴/日报可达，但此前漏配——顶栏
  // 一律回落成「量化工作台」。标题与 MePage MORE 列表逐字一致（M50）。
  '/regime': '市场环境',
  '/artifacts': '研究档案',
  '/lab': '实验室战报',
  '/backtest': '策略回测',
  // M70 全局搜标的（投资科学 dock「搜索」形态）
  '/search': '搜标的',
}

export default function MobileShell() {
  const navigate = useNavigate()
  const { pathname } = useLocation()
  const title = TITLES[pathname] ?? '量化工作台'

  return (
    <div className="flex min-h-full flex-col bg-slate-950 text-slate-100">
      <header className="sticky top-0 z-10 border-b border-slate-800 bg-slate-950/90 pt-[env(safe-area-inset-top)] backdrop-blur">
        <div className="flex items-center justify-between pr-2">
          <h1 className="px-4 py-3 text-base font-semibold">{title}</h1>
          {/* M70 全局搜标的入口（登录后有壳页面常驻右上角，投资科学 dock 同思路） */}
          {pathname !== '/search' && (
            <button
              type="button"
              onClick={() => navigate('/search')}
              aria-label="搜标的"
              className="grid h-9 w-9 place-items-center rounded-full text-slate-400 active:bg-slate-800"
            >
              <Search size={18} strokeWidth={1.8} />
            </button>
          )}
        </div>
      </header>
      {/* M48：PWA 离线提示（断网黄条，联网自动消失）——壳层一处覆盖全页 */}
      <OnlineBanner />

      <main className="flex-1 px-4 pb-8 pt-3">
        <Outlet />
      </main>

      <nav className="sticky bottom-0 z-10 border-t border-slate-800 bg-slate-950/95 pb-[env(safe-area-inset-bottom)] backdrop-blur">
        <TabBar activeKey={pathname} onChange={key => navigate(key)}>
          {TABS.map(tab => (
            <TabBar.Item
              key={tab.key}
              title={tab.title}
              icon={<tab.icon size={22} strokeWidth={1.8} />}
            />
          ))}
        </TabBar>
      </nav>
    </div>
  )
}
