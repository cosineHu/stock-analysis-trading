import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Search, TriangleAlert } from 'lucide-react'
import { Button, Input, SpinLoading } from 'antd-mobile'
import { ApiError } from '../api/client'
import { fundApi } from '../api/fund'

// 基金页（§10.11 移动化，桌面 custom/fund 移动布局 /m/fund）：
//   代码查询（auto 类型推导）→ 资料卡（经理/规模/单位净值）+ 场内快照
//   （ETF 红涨绿跌；场外 degraded note 如实）+ 重仓持仓（定期披露，
//   M33：后端 /fund/holdings 早已在、移动端此前零消费——补齐数据面；
//   披露低频 1h TTL，期间涨跌红绿）+ 净值列表（最新在前，
//   30/90/365/1826 日档位）。degraded 黄条 + null 不补零沿桌面语义。

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtDate(ms: number | null): string {
  if (ms == null) return '—'
  return new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Shanghai' }).format(new Date(ms))
}

/** 涨跌语义色（与热力图同色系：红涨 #e05252 / 绿跌 #3ca37a） */
function pctColor(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v) || v === 0) return '#94a3b8'
  return v > 0 ? '#e05252' : '#3ca37a'
}

function fmtPct(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

const NAV_RANGES = [
  { days: 30, label: '月' },
  { days: 90, label: '季' },
  { days: 365, label: '年' },
  { days: 1826, label: '五年' },
] as const

export default function FundPage() {
  const [draft, setDraft] = useState('')
  const [symbol, setSymbol] = useState<string | null>(null)
  const [navDays, setNavDays] = useState<number>(90)

  const code = symbol ?? ''
  const enabled = code.trim().length > 0

  const profileQuery = useQuery({
    queryKey: ['fund', 'profile', code],
    queryFn: () => fundApi.profile(code),
    enabled,
  })
  const navQuery = useQuery({
    queryKey: ['fund', 'nav', code, navDays],
    queryFn: () => fundApi.nav(code, navDays),
    enabled,
  })
  const snapshotQuery = useQuery({
    queryKey: ['fund', 'snapshot', code],
    queryFn: () => fundApi.snapshot(code),
    enabled,
  })
  const holdingsQuery = useQuery({
    queryKey: ['fund', 'holdings', code],
    queryFn: () => fundApi.holdings(code),
    enabled,
  })

  const profile = profileQuery.data?.profile ?? null
  const snapshot = snapshotQuery.data?.snapshot ?? null
  const holdings = holdingsQuery.data?.holdings ?? null
  const points = [...(navQuery.data?.points ?? [])].reverse() // 最新在前

  return (
    <div className="space-y-3">
      {/* 查询行 */}
      <div className="flex items-center gap-2 rounded-xl border border-slate-800 bg-slate-900/60 px-3 py-2">
        <Input
          value={draft}
          onChange={setDraft}
          placeholder="基金代码，如 159915.SZ / 025480.OF"
          className="flex-1"
          clearable
          enterKeyHint="search"
        />
        <Button
          size="small"
          color="primary"
          disabled={draft.trim() === ''}
          onClick={() => setSymbol(draft.trim() || null)}
        >
          <Search className="h-3.5 w-3.5" />
        </Button>
      </div>

      {!enabled ? (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center text-sm text-slate-500">
          输入基金代码查询资料 / 净值 / 场内快照
        </div>
      ) : (
        <>
          {/* 降级黄条（degraded=true：上游未就绪/无场内行情等，note 说明） */}
          {(profileQuery.data?.degraded || navQuery.data?.degraded
            || snapshotQuery.data?.degraded || holdingsQuery.data?.degraded) && (
            <div className="flex items-start gap-1.5 rounded-xl border border-amber-500/30 bg-amber-500/10 p-2.5 text-xs text-amber-400">
              <TriangleAlert className="mt-0.5 h-3.5 w-3.5 shrink-0" />
              <span>
                {snapshotQuery.data?.note ?? navQuery.data?.note ?? profileQuery.data?.note ?? '数据降级'}
              </span>
            </div>
          )}

          {/* 资料卡 */}
          {profileQuery.isPending ? (
            <div className="flex items-center gap-2 py-4 text-sm text-slate-400">
              <SpinLoading style={{ '--size': '18px' }} /> 查询中…
            </div>
          ) : profileQuery.isError ? (
            <p className="py-2 text-sm text-red-400">{errText(profileQuery.error)}</p>
          ) : profile ? (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <p className="text-sm font-semibold text-slate-100">
                {profile.fund_name ?? profile.thscode}
              </p>
              <p className="mt-0.5 font-mono text-xs text-slate-500">{profile.thscode}</p>
              <div className="mt-2 grid grid-cols-2 gap-2 text-xs">
                <div className="rounded-lg bg-slate-900 p-2">
                  <p className="text-slate-500">基金公司</p>
                  <p className="mt-0.5 text-slate-200">{profile.mgmt_name ?? '—'}</p>
                </div>
                <div className="rounded-lg bg-slate-900 p-2">
                  <p className="text-slate-500">成立日期</p>
                  <p className="mt-0.5 font-mono text-slate-200">{fmtDate(profile.estab_date_ms)}</p>
                </div>
                <div className="rounded-lg bg-slate-900 p-2">
                  <p className="text-slate-500">基金经理</p>
                  <p className="mt-0.5 text-slate-200">{profile.manager_name ?? '—'}</p>
                </div>
                <div className="rounded-lg bg-slate-900 p-2">
                  <p className="text-slate-500">最新单位净值</p>
                  <p className="mt-0.5 font-mono text-slate-200">{profile.unit_nav ?? '—'}</p>
                </div>
              </div>
              {profile.managers.length > 0 && (
                <p className="mt-2 text-xs text-slate-500">
                  经理任职回报：
                  {profile.managers
                    .map(m => `${m.manager_name} ${m.tenure_return_pct == null ? '—' : `${m.tenure_return_pct.toFixed(2)}%`}`)
                    .join(' · ')}
                </p>
              )}
            </div>
          ) : null}

          {/* 场内快照（ETF/LOF；场外 degraded） */}
          {snapshot && (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <div className="flex items-baseline gap-2">
                <p className={`font-mono text-2xl font-semibold ${pctColor(snapshot.price_change_ratio_pct)}`}>
                  {snapshot.last_price ?? '—'}
                </p>
                <p className={`font-mono text-sm ${pctColor(snapshot.price_change_ratio_pct)}`}>
                  {fmtPct(snapshot.price_change_ratio_pct)}
                </p>
                <span className="ml-auto font-mono text-xs text-slate-500">
                  {snapshot.ticker}
                </span>
              </div>
              <div className="mt-2 grid grid-cols-4 gap-2 text-center text-[10px] text-slate-500">
                <div>
                  <p>高</p>
                  <p className="mt-0.5 font-mono text-xs text-slate-300">{snapshot.high_price ?? '—'}</p>
                </div>
                <div>
                  <p>低</p>
                  <p className="mt-0.5 font-mono text-xs text-slate-300">{snapshot.low_price ?? '—'}</p>
                </div>
                <div>
                  <p>开盘</p>
                  <p className="mt-0.5 font-mono text-xs text-slate-300">{snapshot.open_price ?? '—'}</p>
                </div>
                <div>
                  <p>昨收</p>
                  <p className="mt-0.5 font-mono text-xs text-slate-300">{snapshot.prev_price ?? '—'}</p>
                </div>
              </div>
            </div>
          )}

          {/* 重仓持仓（定期披露；degraded=null 不渲染，note 在黄条） */}
          {holdingsQuery.isPending ? (
            <div className="flex items-center gap-2 py-2 text-sm text-slate-400">
              <SpinLoading style={{ '--size': '18px' }} /> 持仓加载中…
            </div>
          ) : holdingsQuery.isError ? null : holdings ? (
            <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <div className="flex items-baseline">
                <p className="text-sm font-semibold text-slate-100">重仓持仓</p>
                <span className="ml-auto text-xs text-slate-500">
                  披露 {fmtDate(holdings.publish_date_ms)}
                </span>
              </div>
              <div className="mt-2 grid grid-cols-3 gap-2 text-[10px] text-slate-500">
                <div>
                  <p>股票占净值</p>
                  <p className="mt-0.5 font-mono text-xs text-slate-300">
                    {holdings.total_stock_ratio_pct == null
                      ? '—'
                      : `${holdings.total_stock_ratio_pct.toFixed(2)}%`}
                  </p>
                </div>
                <div>
                  <p>主营行业</p>
                  <p className="mt-0.5 truncate text-xs text-slate-300">
                    {holdings.main_industry ?? '—'}
                  </p>
                </div>
                <div>
                  <p>持仓集中度</p>
                  <p className="mt-0.5 font-mono text-xs text-slate-300">
                    {holdings.concentration_ratio == null
                      ? '—'
                      : // 上游命名分界：*_ratio 是 0–1 比率（生产实证 0.232 = 23.2%，
                        // 与股票仓位 22.51% 同尺度）；*_pct 才是百分数。直显差 100 倍
                        `${(holdings.concentration_ratio * 100).toFixed(2)}%`}
                  </p>
                </div>
              </div>
              <div className="mt-2 max-h-64 space-y-1 overflow-y-auto">
                {holdings.rows.map((r, i) => (
                  <div key={`${r.thscode}-${i}`} className="flex items-center px-1.5 py-1 text-xs">
                    <span className="text-slate-200">{r.stock_name}</span>
                    <span className="ml-1.5 font-mono text-[10px] text-slate-500">
                      {r.thscode ?? ''}
                    </span>
                    <span className="ml-auto font-mono text-slate-300">
                      {r.hold_ratio == null ? '—' : `${r.hold_ratio.toFixed(2)}%`}
                    </span>
                    <span
                      className={`ml-3 w-16 text-right font-mono ${pctColor(
                        r.period_increase_rate_pct,
                      )}`}
                    >
                      {fmtPct(r.period_increase_rate_pct)}
                    </span>
                  </div>
                ))}
              </div>
            </div>
          ) : null}

          {/* 净值列表（最新在前） */}
          <div>
            <div className="mb-2 flex items-center gap-1.5">
              {NAV_RANGES.map(r => (
                <button
                  key={r.days}
                  type="button"
                  onClick={() => setNavDays(r.days)}
                  className={`rounded-full px-2.5 py-0.5 text-xs ${
                    navDays === r.days
                      ? 'bg-sky-500/20 text-sky-400'
                      : 'bg-slate-800 text-slate-400'
                  }`}
                >
                  {r.label}
                </button>
              ))}
              <span className="ml-auto text-xs text-slate-500">单位 / 累计净值</span>
            </div>
            {navQuery.isPending ? (
              <div className="flex items-center gap-2 py-4 text-sm text-slate-400">
                <SpinLoading style={{ '--size': '18px' }} /> 加载中…
              </div>
            ) : navQuery.isError ? (
              <p className="py-2 text-sm text-red-400">{errText(navQuery.error)}</p>
            ) : points.length === 0 ? (
              <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
                暂无净值数据
              </div>
            ) : (
              <div className="max-h-96 space-y-1 overflow-y-auto rounded-xl border border-slate-800 bg-slate-900/60 p-2">
                {points.map(p => (
                  <div key={p.nav_date} className="flex items-center px-1.5 py-1 text-xs">
                    <span className="font-mono text-slate-400">{p.nav_date}</span>
                    <span className="ml-auto font-mono text-slate-200">{p.unit_nav ?? '—'}</span>
                    <span className="ml-4 w-16 text-right font-mono text-slate-400">
                      {p.adj_nav ?? '—'}
                    </span>
                  </div>
                ))}
              </div>
            )}
          </div>
        </>
      )}
    </div>
  )
}
