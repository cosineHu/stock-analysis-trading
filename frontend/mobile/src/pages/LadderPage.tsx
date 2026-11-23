import { useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { ChevronDown, RefreshCw, TriangleAlert } from 'lucide-react'
import { SpinLoading } from 'antd-mobile'
import { ApiError } from '../api/client'
import { ladderApi, type LimitLadderStock } from '../api/ladder'

// 连板梯队页（M3-02 官方口径移动化，桌面 /limit-ladder 移动布局 /m/limit-ladder）：
//   涨停/跌停双方向切换 + 梯队列表（板数徽标降序 + 成分行：涨跌幅红涨绿跌/
//   一字板标记/封板状态）；counts 双向计数头 + sealed 未就绪降级黄条。

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

function fmtPct(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

function pctColor(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v) || v === 0) return '#94a3b8'
  return v > 0 ? '#e05252' : '#3ca37a'
}

const SEALED_LABEL: Record<string, string> = {
  real: '真封',
  fake: '炸板',
  pending: '待确认',
}

function StockRow({ s }: { s: LimitLadderStock }) {
  const pct = s.change_pct
  return (
    <Link
      to={`/stock-detail?symbol=${encodeURIComponent(s.symbol)}`}
      className="flex items-center gap-2 border-t border-slate-800/60 px-2.5 py-1.5 first:border-t-0 active:bg-slate-800/50"
    >
      <span className="truncate text-xs text-slate-200">{s.name ?? s.symbol}</span>
      {s.is_one_word && (
        <span className="rounded bg-rose-500/15 px-1 py-px text-[10px] text-rose-400">一字</span>
      )}
      {s.sealed_status != null && (
        <span
          className={`rounded px-1 py-px text-[10px] ${
            s.sealed_status === 'real'
              ? 'bg-emerald-500/15 text-emerald-400'
              : s.sealed_status === 'fake'
                ? 'bg-amber-500/15 text-amber-400'
                : 'bg-slate-800 text-slate-500'
          }`}
        >
          {SEALED_LABEL[s.sealed_status] ?? s.sealed_status}
        </span>
      )}
      <span className="ml-auto font-mono text-xs" style={{ color: pctColor(pct) }}>
        {fmtPct(pct)}
      </span>
      <span className="w-14 text-right font-mono text-xs text-slate-400">
        {s.close ?? '—'}
      </span>
    </Link>
  )
}

export default function LadderPage() {
  const [direction, setDirection] = useState<'up' | 'down'>('up')
  // [M25-P3] 晋级率行展开的层（null = 全收起）
  const [expandedPromo, setExpandedPromo] = useState<number | null>(null)

  const ladderQuery = useQuery({
    queryKey: ['ladder', direction],
    queryFn: () => ladderApi.ladder(undefined, direction),
  })

  const result = ladderQuery.data
  const tiers = result?.tiers.filter(t => t.count > 0) ?? []

  return (
    <div className="space-y-3">
      {/* 方向切换 + 刷新 */}
      <div className="flex items-center gap-2">
        <div className="flex rounded-lg border border-slate-800 bg-slate-900/60 p-0.5">
          {(['up', 'down'] as const).map(d => (
            <button
              key={d}
              type="button"
              onClick={() => setDirection(d)}
              className={`rounded-md px-3 py-1 text-xs ${
                direction === d
                  ? d === 'up'
                    ? 'bg-rose-500/20 text-rose-400'
                    : 'bg-emerald-500/20 text-emerald-400'
                  : 'text-slate-400'
              }`}
            >
              {d === 'up' ? '连板梯队' : '连跌梯队'}
            </button>
          ))}
        </div>
        <button
          type="button"
          onClick={() => void ladderQuery.refetch()}
          className="ml-auto text-slate-500 active:opacity-70"
          aria-label="刷新"
        >
          <RefreshCw className="h-4 w-4" />
        </button>
      </div>

      {/* 双向计数头 + sealed 降级条 */}
      {result?.counts && (
        <p className="text-xs text-slate-500">
          涨停 <span className="font-mono text-rose-400">{result.counts.up}</span>
          <span className="mx-2 text-slate-700">/</span>
          跌停 <span className="font-mono text-emerald-400">{result.counts.down}</span>
          {result.sealed_ready === false && (
            <span className="ml-2 text-slate-600">· 封板修正未就绪</span>
          )}
        </p>
      )}
      {result?.sealed_ready === false && (
        <div className="flex items-start gap-1.5 rounded-xl border border-amber-500/30 bg-amber-500/10 p-2.5 text-xs text-amber-400">
          <TriangleAlert className="mt-0.5 h-3.5 w-3.5 shrink-0" />
          <span>五档封板数据未就绪，sealed 状态列降级展示</span>
        </div>
      )}

      {ladderQuery.isPending ? (
        // 该端点每次现算全市场 enriched（实测 ~4.5s，无缓存——上游同语义），
        // 裸「加载中…」会像卡死；给出预期耗时，避免用户重复点击/退页
        <div className="flex items-center gap-2 py-8 text-sm text-slate-400">
          <SpinLoading style={{ '--size': '18px' }} /> 梯队计算中…（全市场现算，约 5 秒）
        </div>
      ) : ladderQuery.isError ? (
        <p className="py-4 text-sm text-red-400">{errText(ladderQuery.error)}</p>
      ) : (result?.promotion?.length ?? 0) > 0 && (
        // [M21-P2] 连板晋级率（M17 后端 promotion 块）：纯 enriched 本地口径，
        // 与下方 tiers 官方矩阵独立（口径可能微小出入）。rate=null = 昨日该层
        // 0 样本（不冒充 0%）；空数组（昨日分区缺）整卡不渲染。
        // [M25-P3] 每行可展开晋级/断板名单（M25-P1 后端成员明细）：断板名单是
        // 复盘最关键的一列——tiers 只列今日在板的，看不出昨日谁掉队。
        <div className="mb-2 rounded-xl border border-slate-800 bg-slate-900/60 p-3">
          <p className="mb-1.5 text-[13px] font-medium text-slate-300">连板晋级率</p>
          <div className="space-y-1">
            {result!.promotion!.map(r => {
              const promoted = r.promoted ?? []
              const broken = r.broken ?? []
              const hasMembers = promoted.length > 0 || broken.length > 0
              const open = expandedPromo === r.from
              return (
                <div key={r.from}>
                  <button
                    type="button"
                    disabled={!hasMembers}
                    onClick={() => setExpandedPromo(open ? null : r.from)}
                    className="flex w-full items-center gap-2 text-[11px] disabled:opacity-100"
                  >
                    <span className="w-14 shrink-0 text-left text-slate-400">
                      {r.from}板→{r.from + 1}板
                    </span>
                    <span className="font-mono text-slate-500">
                      昨 {r.yesterday} → 今 {r.today}
                    </span>
                    {hasMembers && (
                      <ChevronDown
                        className={`h-3 w-3 shrink-0 text-slate-600 transition-transform ${open ? 'rotate-180' : ''}`}
                      />
                    )}
                    <span
                      className={`ml-auto font-mono font-medium ${
                        r.rate == null ? 'text-slate-600' : r.rate >= 0.3 ? 'text-red-400' : 'text-slate-300'
                      }`}
                    >
                      {r.rate == null ? '样本 0' : `${(r.rate * 100).toFixed(1)}%`}
                    </span>
                  </button>
                  {open && (
                    <div className="mt-1 space-y-1 rounded-lg bg-slate-950/50 p-2">
                      {promoted.length > 0 && (
                        <div className="flex flex-wrap items-baseline gap-x-1.5 gap-y-1">
                          <span className="text-[9px] text-red-400">晋级</span>
                          {promoted.map(m => (
                            <Link
                              key={m.symbol}
                              to={`/stock-detail?symbol=${encodeURIComponent(m.symbol)}`}
                              className="rounded bg-red-500/10 px-1.5 py-0.5 text-[10px] text-red-300"
                            >
                              {m.name ?? m.symbol}
                            </Link>
                          ))}
                        </div>
                      )}
                      {broken.length > 0 && (
                        <div className="flex flex-wrap items-baseline gap-x-1.5 gap-y-1">
                          <span className="text-[9px] text-slate-500">断板</span>
                          {broken.map(m => (
                            <Link
                              key={m.symbol}
                              to={`/stock-detail?symbol=${encodeURIComponent(m.symbol)}`}
                              className="rounded bg-slate-800/80 px-1.5 py-0.5 text-[10px] text-slate-400"
                            >
                              {m.name ?? m.symbol}
                            </Link>
                          ))}
                        </div>
                      )}
                    </div>
                  )}
                </div>
              )
            })}
          </div>
          <p className="mt-1.5 text-[9px] leading-relaxed text-slate-600">
            口径：本地 enriched 严格连续涨停计数（与上方官方矩阵独立）；晋级 = 昨日
            N 板股今日再板。断板名单是复盘关键列——tiers 只列今日在板的
          </p>
        </div>
      )}
      {ladderQuery.isSuccess && tiers.length === 0 ? (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center text-sm text-slate-500">
          {direction === 'up' ? '今日无连板' : '今日无连跌'}
        </div>
      ) : (
        <div className="space-y-2">
          {tiers.map(t => (
            <div key={t.boards} className="rounded-xl border border-slate-800 bg-slate-900/60">
              <div className="flex items-center gap-2 px-2.5 py-2">
                <span
                  className={`flex h-6 w-6 items-center justify-center rounded font-mono text-xs font-semibold ${
                    direction === 'up' ? 'bg-rose-500/15 text-rose-400' : 'bg-emerald-500/15 text-emerald-400'
                  }`}
                >
                  {t.boards}
                </span>
                <span className="text-xs text-slate-400">
                  {direction === 'up' ? `${t.boards} 板` : `${t.boards} 连跌`}
                </span>
                <span className="ml-auto text-xs text-slate-500">{t.count} 只</span>
              </div>
              <div className="border-t border-slate-800">
                {t.stocks.map(s => (
                  <StockRow key={s.symbol} s={s} />
                ))}
              </div>
            </div>
          ))}
        </div>
      )}
    </div>
  )
}
