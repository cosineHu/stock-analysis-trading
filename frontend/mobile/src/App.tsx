import { Suspense, lazy, type ComponentType, type ReactNode } from 'react'
import { Navigate, Route, Routes } from 'react-router-dom'
import MobileShell from './layouts/MobileShell'
import PageErrorBoundary from './components/PageErrorBoundary'
import { SpinLoading } from 'antd-mobile'

// 路由级代码分包（checkpoint 2026-11-12 补记·十九）：全部页面 lazy 化后，
// echarts（仅热力图）/ lightweight-charts（仅 K 线面板）等重库只进真正
// 消费它们的异步 chunk，首屏入口不再拉全量单块 JS（原 1.8MB）。
// 注意：lazy() 必须在模块顶层调用——放在组件 render 内会每次渲染新建
// 组件类型导致整页重挂载（丢滚动位置与组件状态）。
const LazyMarketPage = lazy(() => import('./pages/MarketPage'))
const LazyWatchPage = lazy(() => import('./pages/WatchPage'))
const LazyWatchlistPage = lazy(() => import('./pages/WatchlistPage'))
const LazyAlertsPage = lazy(() => import('./pages/AlertsPage'))
const LazyDailyPage = lazy(() => import('./pages/DailyPage'))
const LazyMePage = lazy(() => import('./pages/MePage'))
const LazyLoginPage = lazy(() => import('./pages/LoginPage'))
const LazyEventsPage = lazy(() => import('./pages/EventsPage'))
const LazyHeatmapPage = lazy(() => import('./pages/HeatmapPage'))
const LazyResearchPage = lazy(() => import('./pages/ResearchPage'))
const LazyTrackPage = lazy(() => import('./pages/TrackPage'))
const LazySettingsPage = lazy(() => import('./pages/SettingsPage'))
const LazyKnowledgePage = lazy(() => import('./pages/KnowledgePage'))
const LazyFundPage = lazy(() => import('./pages/FundPage'))
const LazyLadderPage = lazy(() => import('./pages/LadderPage'))
const LazyConceptPage = lazy(() => import('./pages/ConceptPage'))
const LazyStockDetailPage = lazy(() => import('./pages/StockDetailPage'))
const LazySyncPage = lazy(() => import('./pages/SyncPage'))
const LazyAssistantPage = lazy(() => import('./pages/AssistantPage'))
const LazyLotsPage = lazy(() => import('./pages/LotsPage'))
const LazyAbnormalPage = lazy(() => import('./pages/AbnormalPage'))
const LazyRecapPage = lazy(() => import('./pages/RecapPage'))
const LazySignalsPage = lazy(() => import('./pages/SignalsPage'))
const LazyFactorsPage = lazy(() => import('./pages/FactorsPage'))
const LazyRpsPage = lazy(() => import('./pages/RpsPage'))
const LazyScreenerPage = lazy(() => import('./pages/ScreenerPage'))
const LazyPaperPage = lazy(() => import('./pages/PaperPage'))
const LazyEtfPage = lazy(() => import('./pages/EtfPage'))
const LazyRegimePage = lazy(() => import('./pages/RegimePage'))
const LazyArtifactsPage = lazy(() => import('./pages/ArtifactsPage'))
const LazyLabPage = lazy(() => import('./pages/LabPage'))
const LazyBacktestPage = lazy(() => import('./pages/BacktestPage'))
const LazySearchPage = lazy(() => import('./pages/SearchPage'))

// 懒加载页统一 fallback：antd-mobile 已随壳（TabBar）进入口 chunk，
// 这里复用 SpinLoading 不引入新依赖。
// M47：每页再包一层 PageErrorBoundary——渲染异常给「重试/返回市场」出口而非
// 白屏；边界在 Suspense 外侧，lazy 加载失败与渲染失败都能兜住。
function page(children: ReactNode) {
  return (
    <PageErrorBoundary>
      <Suspense
        fallback={
          <div className="grid place-items-center py-24">
            <SpinLoading color="primary" />
          </div>
        }
      >
        {children}
      </Suspense>
    </PageErrorBoundary>
  )
}

const el = (C: ComponentType) => page(<C />)

// 路由（mobile-capabilities 票）：/m/ basename 下——
//  5 tab：/（市场全景）/watch（自选看盘）/alerts /daily /me；
//  无壳：/login；
//  有壳非 tab（入口在「市场」磁贴与「我的 → 更多功能」）：/watchlist（分组管理）
//  /events /heatmap /research /track /settings /knowledge /fund /limit-ladder
//  /concept-analysis /stock-detail（自选/看盘行点击进入）。
export default function App() {
  return (
    <Routes>
      <Route element={<MobileShell />}>
        <Route index element={el(LazyMarketPage)} />
        <Route path="watch" element={el(LazyWatchPage)} />
        <Route path="watchlist" element={el(LazyWatchlistPage)} />
        <Route path="alerts" element={el(LazyAlertsPage)} />
        <Route path="daily" element={el(LazyDailyPage)} />
        <Route path="me" element={el(LazyMePage)} />
        <Route path="events" element={el(LazyEventsPage)} />
        <Route path="heatmap" element={el(LazyHeatmapPage)} />
        <Route path="research" element={el(LazyResearchPage)} />
        <Route path="track" element={el(LazyTrackPage)} />
        <Route path="settings" element={el(LazySettingsPage)} />
        <Route path="knowledge" element={el(LazyKnowledgePage)} />
        <Route path="fund" element={el(LazyFundPage)} />
        <Route path="limit-ladder" element={el(LazyLadderPage)} />
        <Route path="concept-analysis" element={el(LazyConceptPage)} />
        <Route path="stock-detail" element={el(LazyStockDetailPage)} />
        <Route path="sync" element={el(LazySyncPage)} />
        <Route path="assistant" element={el(LazyAssistantPage)} />
        <Route path="lots" element={el(LazyLotsPage)} />
        <Route path="abnormal" element={el(LazyAbnormalPage)} />
        <Route path="recap" element={el(LazyRecapPage)} />
        <Route path="signals" element={el(LazySignalsPage)} />
        <Route path="factors" element={el(LazyFactorsPage)} />
        <Route path="rps" element={el(LazyRpsPage)} />
        <Route path="screener" element={el(LazyScreenerPage)} />
        <Route path="paper" element={el(LazyPaperPage)} />
        <Route path="etf" element={el(LazyEtfPage)} />
        <Route path="regime" element={el(LazyRegimePage)} />
        <Route path="artifacts" element={el(LazyArtifactsPage)} />
        <Route path="lab" element={el(LazyLabPage)} />
        <Route path="backtest" element={el(LazyBacktestPage)} />
        <Route path="search" element={el(LazySearchPage)} />
        <Route path="*" element={<Navigate to="/" replace />} />
      </Route>
      <Route path="login" element={el(LazyLoginPage)} />
    </Routes>
  )
}
