import { Navigate, Route, Routes } from 'react-router-dom'
import MobileShell from './layouts/MobileShell'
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

// 路由（票 01）：/m/ basename 下——
//  5 tab：/（看盘）/watchlist /alerts /daily /me；
//  无壳：/login；
//  有壳非 tab 占位：/events /heatmap /research /track /settings（后续票填）。
export default function App() {
  return (
    <Routes>
      <Route element={<MobileShell />}>
        <Route index element={<WatchPage />} />
        <Route path="watchlist" element={<WatchlistPage />} />
        <Route path="alerts" element={<AlertsPage />} />
        <Route path="daily" element={<DailyPage />} />
        <Route path="me" element={<MePage />} />
        <Route path="events" element={<EventsPage />} />
        <Route path="heatmap" element={<HeatmapPage />} />
        <Route path="research" element={<ResearchPage />} />
        <Route path="track" element={<TrackPage />} />
        <Route path="settings" element={<SettingsPage />} />
        <Route path="*" element={<Navigate to="/" replace />} />
      </Route>
      <Route path="login" element={<LoginPage />} />
    </Routes>
  )
}
