import { Navigate, Route, Routes } from 'react-router-dom'
import MobileShell from './layouts/MobileShell'
import MarketPage from './pages/MarketPage'
import WatchPage from './pages/WatchPage'
import WatchlistPage from './pages/WatchlistPage'
import AlertsPage from './pages/AlertsPage'
import DailyPage from './pages/DailyPage'
import MePage from './pages/MePage'
import LoginPage from './pages/LoginPage'
import EventsPage from './pages/EventsPage'
import HeatmapPage from './pages/HeatmapPage'
import ResearchPage from './pages/ResearchPage'
import TrackPage from './pages/TrackPage'
import SettingsPage from './pages/SettingsPage'
import KnowledgePage from './pages/KnowledgePage'
import FundPage from './pages/FundPage'
import LadderPage from './pages/LadderPage'
import ConceptPage from './pages/ConceptPage'
import StockDetailPage from './pages/StockDetailPage'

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
        <Route index element={<MarketPage />} />
        <Route path="watch" element={<WatchPage />} />
        <Route path="watchlist" element={<WatchlistPage />} />
        <Route path="alerts" element={<AlertsPage />} />
        <Route path="daily" element={<DailyPage />} />
        <Route path="me" element={<MePage />} />
        <Route path="events" element={<EventsPage />} />
        <Route path="heatmap" element={<HeatmapPage />} />
        <Route path="research" element={<ResearchPage />} />
        <Route path="track" element={<TrackPage />} />
        <Route path="settings" element={<SettingsPage />} />
        <Route path="knowledge" element={<KnowledgePage />} />
        <Route path="fund" element={<FundPage />} />
        <Route path="limit-ladder" element={<LadderPage />} />
        <Route path="concept-analysis" element={<ConceptPage />} />
        <Route path="stock-detail" element={<StockDetailPage />} />
        <Route path="*" element={<Navigate to="/" replace />} />
      </Route>
      <Route path="login" element={<LoginPage />} />
    </Routes>
  )
}
