import { useState, type FormEvent } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Loader2, RefreshCw, Search, TriangleAlert } from 'lucide-react'
import { StockPanel } from '@/components/StockPanel'
import { stockDetailApi, type StockDetail, type StockDetailFinanceGroup, type StockDetailIncome, type StockDetailUnavailable } from './api'

// 个股详情扩展页（用户目标 2026-09-13，参考「行情小助手」/stock/detail 面；
// 设计 .scratch/stock-detail-groups/design.md）—— src/custom/ 自动发现挂载
// （heatmap/fund 先例，vendor 核心文件 0 diff）：路由 /stock-detail + 侧边栏
// 导航「股票详情」。页面 = 代码查询（6 位代码或 thscode）→ 快照卡（价/涨跌/
// 量/额/换手/高低开收，红涨绿跌）+ 技术指标（MA5-60/量比/连板连跌）+ 所属概念
// 热度（fuyao THS 概念涨跌，热度降序）+ 待接通区块诚实卡（资金流向/机构持仓/
// 最新资讯/财务——无真实数据源 available=false 注记，绝不补零）。
// 数据面 = GET /api/stock/detail（StockDetailQryExe 单请求聚合，60s 轮询）。

function errText(err: unknown): string {
  const msg = err instanceof Error ? err.message : String(err)
  return msg || '请求失败'
}

function fmtPrice(v: number | null | undefined, digits = 2): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toFixed(digits)
}

function fmtPct(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

// 红涨绿跌（A股语义）——hex 与 fund 页口径一致（vendor 无 success 语义色令牌）
const UP = '#e05252'
const DOWN = '#3ca37a'

/** 题材相位中文（红=加速、橙=升温、绿=退潮；颜色在行内以 UP/DOWN 标注） */
const PHASE_LABEL: Record<string, string> = {
  accelerating: '加速',
  warming: '升温',
  cooling: '退潮',
  unknown: '未知',
}
const FLAT = '#94a3b8'

function pctColor(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v) || v === 0) return FLAT
  return v > 0 ? UP : DOWN
}

function fmtVolume(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${(v / 1e4).toLocaleString('zh-CN', { maximumFractionDigits: 1 })}万手`
}

function fmtAmountYi(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${(v / 1e8).toLocaleString('zh-CN', { maximumFractionDigits: 2 })}亿`
}

function Card({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <section className="rounded-card border border-border bg-surface p-4">
      <h2 className="mb-2.5 text-xs font-medium text-secondary">{title}</h2>
      {children}
    </section>
  )
}

function Metric({ label, value, tone }: { label: string; value: string; tone?: string }) {
  return (
    <div>
      <div className="text-[10px] text-muted">{label}</div>
      <div className={`font-mono text-xs ${tone ?? 'text-foreground'}`}>{value}</div>
    </div>
  )
}

function PendingNote({ note }: { note: string }) {
  return (
    <div className="rounded-btn bg-base px-3 py-2 text-[11px] text-muted">{note}</div>
  )
}

function DetailBody({ d }: { d: StockDetail }) {
  const q = d.quote
  const ind = d.indicators
  const concepts = [...(d.concepts ?? [])].sort(
    (a, b) => (b.change_pct ?? -999) - (a.change_pct ?? -999),
  )
  return (
    <div className="mx-auto grid max-w-5xl gap-3 lg:grid-cols-2">
      {/* 快照卡（整宽） */}
      <section className="rounded-card border border-border bg-surface p-4 lg:col-span-2">
        <div className="flex items-baseline justify-between">
          <div>
            <div className="text-base font-semibold text-foreground">{d.name}</div>
            <div className="font-mono text-[11px] text-muted">
              {d.symbol} · {q?.trade_date ?? d.trade_date ?? '—'}
            </div>
          </div>
          <div className="text-right">
            <div className="font-mono text-3xl font-semibold" style={{ color: pctColor(q?.change_pct) }}>
              {fmtPrice(q?.close)}
            </div>
            <div className="font-mono text-xs" style={{ color: pctColor(q?.change_pct) }}>
              {fmtPct(q?.change_pct)}
            </div>
          </div>
        </div>
        <div className="mt-3 grid grid-cols-4 gap-x-4 gap-y-2 border-t border-border pt-3 lg:grid-cols-8">
          {[
            ['今开', fmtPrice(q?.open)],
            ['最高', fmtPrice(q?.high)],
            ['最低', fmtPrice(q?.low)],
            ['昨收', fmtPrice(q?.prev_close)],
            ['成交量', fmtVolume(q?.volume)],
            ['成交额', fmtAmountYi(q?.amount)],
            ['换手率', q?.turnover_rate == null ? '—' : fmtPct(q.turnover_rate)],
            ['涨跌幅', fmtPct(q?.change_pct)],
          ].map(([label, value, tone]) => (
            <Metric key={label} label={label} value={value} tone={tone} />
          ))}
        </div>
      </section>

      {/* K 线（对齐 /m/ 合并逻辑：详情+K线同页；StockPanel 供应商组件直接复用） */}
      <section className="rounded-card border border-border bg-surface p-4 lg:col-span-2">
        <StockPanel symbol={d.symbol} height={420} showIntraday />
      </section>

      {/* 技术指标 */}
      <Card title="技术指标（日线口径）">
        <div className="grid grid-cols-3 gap-x-4 gap-y-2">
          <Metric label="MA5" value={fmtPrice(ind?.ma5)} />
          <Metric label="MA10" value={fmtPrice(ind?.ma10)} />
          <Metric label="MA20" value={fmtPrice(ind?.ma20)} />
          <Metric label="MA30" value={fmtPrice(ind?.ma30)} />
          <Metric label="MA60" value={fmtPrice(ind?.ma60)} />
          <Metric label="量比(5d)" value={fmtPrice(ind?.vol_ratio_5d)} />
        </div>
        <div className="mt-2.5 flex flex-wrap gap-1.5">
          {(ind?.limit_up_streak ?? 0) > 0 && (
            <span
              className="rounded px-1.5 py-0.5 text-[10px]"
              style={{ background: 'rgba(224,82,82,0.12)', color: UP }}
            >
              连板 {ind?.limit_up_streak}
            </span>
          )}
          {(ind?.limit_down_streak ?? 0) > 0 && (
            <span
              className="rounded px-1.5 py-0.5 text-[10px]"
              style={{ background: 'rgba(60,163,122,0.12)', color: DOWN }}
            >
              连跌 {ind?.limit_down_streak}
            </span>
          )}
        </div>
      </Card>

      {/* 所属概念热度（含题材相位：≥3 加速 / >0 升温 / ≤0 退潮） */}
      <Card
        title={
          d.market_position?.primary_theme
            ? `所属概念热度（THS 概念指数涨跌）· 主题材「${d.market_position.primary_theme.name}」${
                PHASE_LABEL[d.market_position.primary_theme.phase] ?? ''
              }`
            : '所属概念热度（THS 概念指数涨跌）'
        }
      >
        {concepts.length === 0 ? (
          <p className="py-1 text-[11px] text-muted">无概念标签数据</p>
        ) : (
          <div className="space-y-1">
            {concepts.slice(0, 12).map(c => (
              <div key={c.name} className="flex items-center gap-2 text-xs">
                <span className="truncate text-foreground">{c.name}</span>
                {c.phase != null && c.phase !== 'unknown' && (
                  <span
                    className="shrink-0 rounded px-1 py-px text-[9px]"
                    style={{
                      background: c.phase === 'cooling' ? 'rgba(60,163,122,0.12)' : 'rgba(224,82,82,0.12)',
                      color: c.phase === 'cooling' ? DOWN : UP,
                    }}
                  >
                    {PHASE_LABEL[c.phase] ?? c.phase}
                  </span>
                )}
                <span className="ml-auto shrink-0 font-mono" style={{ color: pctColor(c.change_pct) }}>
                  {fmtPct(c.change_pct)}
                </span>
              </div>
            ))}
          </div>
        )}
      </Card>

      {/* 资金流向（东财 push2his；主力净额=超大单+大单，红涨绿跌口径） */}
      {d.fund_flow?.available ? (
        <Card title={`资金流向 · ${d.fund_flow.trade_date}`}>
          <div className="flex items-baseline justify-between">
            <span className="text-[11px] text-secondary">主力净额</span>
            <span className="font-mono text-lg font-semibold" style={{ color: (d.fund_flow.main_net ?? 0) > 0 ? UP : (d.fund_flow.main_net ?? 0) < 0 ? DOWN : undefined }}>
              {fmtAmountYi(d.fund_flow.main_net)}
            </span>
          </div>
          <div className="mt-1 grid grid-cols-2 gap-x-4 gap-y-0.5 text-[11px] lg:grid-cols-4">
            {([
              ['超大单', d.fund_flow.super_large_net],
              ['大单', d.fund_flow.large_net],
              ['中单', d.fund_flow.medium_net],
              ['小单', d.fund_flow.small_net],
            ] as [string, number | null | undefined][]).map(([label, v]) => (
              <div key={label} className="flex justify-between gap-2">
                <span className="text-secondary">{label}</span>
                <span className="font-mono text-foreground">{fmtAmountYi(v)}</span>
              </div>
            ))}
          </div>
          <div className="mt-1.5 flex justify-between border-t border-border pt-1.5 text-[11px]">
            <span className="text-secondary">5 日主力合计（{d.fund_flow.days ?? '—'} 日样本）</span>
            <span className="font-mono text-foreground">{fmtAmountYi(d.fund_flow.main_net_5d)}</span>
          </div>
        </Card>
      ) : (
        <Card title="资金流向">
          <PendingNote note={(d.fund_flow as StockDetailUnavailable | undefined)?.note ?? '暂未接通'} />
        </Card>
      )}

      {/* 机构持仓（东财十大流通股东中的机构，最新报告期） */}
      {d.institution?.available ? (
        <Card title={`机构持仓（${d.institution.report_date} 报告期 · ${d.institution.count} 家 · 合计占流通 ${d.institution.free_ratio_sum != null ? `${d.institution.free_ratio_sum.toFixed(2)}%` : '—'}）`}>
          <div className="space-y-1">
            {(d.institution.holders ?? []).slice(0, 8).map(h => (
              <div key={h.name} className="flex items-center gap-2 text-[11px]">
                <span className="shrink-0 rounded px-1 py-px text-[9px] text-accent" style={{ background: 'rgba(59,130,246,0.10)' }}>
                  {h.org_type}
                </span>
                <span className="truncate text-foreground">{h.name}</span>
                <span className="ml-auto shrink-0 font-mono text-muted">
                  {h.free_ratio_pct != null ? `${h.free_ratio_pct.toFixed(2)}%` : '—'}
                </span>
              </div>
            ))}
          </div>
        </Card>
      ) : null}

      {/* 最新资讯（东财个股公告 top 8） */}
      {d.news?.available ? (
        <Card title="最新资讯（公告）">
          <div className="space-y-1.5">
            {(d.news.items ?? []).map((n, i) => (
              <div key={n.art_code ?? i} className="text-[11px] leading-relaxed">
                <div className="text-foreground">{n.title}</div>
                <div className="font-mono text-[9px] text-muted">{n.notice_date ?? ''}</div>
              </div>
            ))}
          </div>
        </Card>
      ) : (
        <Card title="最新资讯">
          <PendingNote note={(d.news as StockDetailUnavailable | undefined)?.note ?? '暂未接通'} />
        </Card>
      )}

      {/* 机构持仓降级注记（数据源失败时如实标注） */}
      {d.institution && !d.institution.available ? (
        <Card title="机构持仓">
          <PendingNote note={(d.institution as StockDetailUnavailable).note ?? '暂未接通'} />
        </Card>
      ) : null}

      {/* 估值（fuyao 估值快照五项；null/负数如实——亏损 PE 为负正常） */}
      {d.valuation?.available ? (
        <Card title="估值">
          <div className="grid grid-cols-3 gap-x-4 gap-y-1 lg:grid-cols-5">
            {([
              ['PE(TTM)', d.valuation.pe_ttm],
              ['PE(MRQ)', d.valuation.pe_mrq],
              ['PB', d.valuation.pb_mrq],
              ['PS(TTM)', d.valuation.ps_ttm],
              ['PC(TTM)', d.valuation.pcf_ttm],
            ] as [string, number | null | undefined][]).map(([label, v]) => (
              <div key={label}>
                <div className="text-[10px] text-muted">{label}</div>
                <div className="font-mono text-xs text-foreground">{fmtPrice(v, 2)}</div>
              </div>
            ))}
          </div>
        </Card>
      ) : null}

      {/* 分红送股（fuyao 复权因子事件流；除权日降序前 8 条） */}
      {d.dividends?.available ? (
        <Card title="分红送股">
          {(d.dividends.events ?? []).length === 0 ? (
            <p className="py-1 text-[11px] text-muted">无分红送股记录</p>
          ) : (
            <div className="space-y-1">
              {(d.dividends.events ?? []).map((ev, i) => (
                <div key={`${ev.ex_date ?? i}-${i}`} className="flex items-center gap-3 text-[11px]">
                  <span className="shrink-0 font-mono text-muted">{ev.ex_date ?? '—'}</span>
                  <span className="ml-auto flex shrink-0 gap-3 font-mono text-foreground">
                    {ev.dividend_per_share != null && <span>派 {ev.dividend_per_share.toFixed(2)} 元</span>}
                    {ev.per_share_bonus != null && <span>送 {ev.per_share_bonus} 股</span>}
                  </span>
                </div>
              ))}
            </div>
          )}
        </Card>
      ) : null}

      {/* 财务（fuyao 定期披露，接通后真实渲染） */}
      {d.finance && d.finance.available ? (
        <Card title={`财务（报告期 ${(d.finance as { report?: string }).report ?? '—'}）`}>
          <div className="space-y-2">
            {(d.finance as { groups?: StockDetailFinanceGroup[] }).groups?.map(g => (
              <div key={g.key}>
                <div className="mb-0.5 text-[10px] text-muted">{g.label}</div>
                <div className="grid grid-cols-2 gap-x-4 gap-y-0.5 lg:grid-cols-3">
                  {g.items.slice(0, 5).map(i => (
                    <div key={i.label} className="flex justify-between gap-2 text-[11px]">
                      <span className="truncate text-secondary">{i.label}</span>
                      <span className="shrink-0 font-mono text-foreground">{i.value}</span>
                    </div>
                  ))}
                </div>
              </div>
            ))}
            {(d.finance as { income?: StockDetailIncome | null }).income && (
              <div className="flex flex-wrap gap-x-4 gap-y-0.5 border-t border-border pt-1.5 text-[11px]">
                <span className="text-secondary">
                  营业收入{' '}
                  <span className="font-mono text-foreground">
                    {fmtAmountYi((d.finance as { income?: StockDetailIncome | null }).income?.operating_income)}
                  </span>
                </span>
                <span className="text-secondary">
                  归母净利{' '}
                  <span className="font-mono text-foreground">
                    {fmtAmountYi((d.finance as { income?: StockDetailIncome | null }).income?.parent_holder_net_profit)}
                  </span>
                </span>
                <span className="text-secondary">
                  基本EPS{' '}
                  <span className="font-mono text-foreground">
                    {fmtPrice((d.finance as { income?: StockDetailIncome | null }).income?.basic_eps, 2)}
                  </span>
                </span>
              </div>
            )}
          </div>
        </Card>
      ) : (
        <Card title="财务">
          <PendingNote note={(d.finance as StockDetailUnavailable | undefined)?.note ?? '暂未接通'} />
        </Card>
      )}

    </div>
  )
}

export function StockDetailPage() {
  const [input, setInput] = useState('600519')
  const [symbol, setSymbol] = useState('600519.SH')
  const [refreshKey, setRefreshKey] = useState(0)

  const detailQ = useQuery({
    queryKey: ['stock-detail-ext', symbol, refreshKey],
    queryFn: () => stockDetailApi.detail(symbol),
    enabled: symbol !== '',
    refetchInterval: 60_000,
  })

  const submit = (e: FormEvent) => {
    e.preventDefault()
    const raw = input.trim()
    if (!raw) return
    setSymbol(/^[a-z]{2}\d{6}$/i.test(raw) ? raw.toUpperCase() : raw)
    setRefreshKey(k => k + 1)
  }

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      {/* 查询头 */}
      <div className="flex flex-wrap items-center gap-2 border-b border-border px-5 py-2">
        <span className="text-xs font-medium text-foreground">股票详情</span>
        <span className="hidden text-[10px] text-muted lg:inline">
          快照 / 技术指标 / 所属概念热度——数据源本地盘后数据面 + fuyao，60s 缓存
        </span>
        <form onSubmit={submit} className="ml-auto flex items-center gap-1.5">
          <div className="relative">
            <Search className="pointer-events-none absolute left-2 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted" />
            <input
              value={input}
              onChange={e => setInput(e.target.value)}
              placeholder="代码，如 600519"
              className="h-8 w-44 rounded-btn border border-border bg-surface pl-7 pr-2 font-mono text-xs text-foreground placeholder:text-muted focus:border-accent/50 focus:outline-none"
            />
          </div>
          <button
            type="submit"
            className="inline-flex h-8 items-center gap-1 rounded-btn border border-accent/40 bg-accent/10 px-2.5 text-xs font-medium text-accent hover:bg-accent/20 transition-colors"
          >
            查询
          </button>
          <button
            type="button"
            onClick={() => setRefreshKey(k => k + 1)}
            className="inline-flex h-8 items-center gap-1 rounded-btn border border-border px-2 text-xs text-secondary hover:bg-elevated hover:text-foreground transition-colors"
            title="刷新"
          >
            <RefreshCw className={`h-3.5 w-3.5 ${detailQ.isFetching ? 'animate-spin' : ''}`} />
          </button>
        </form>
      </div>

      {/* 内容区 */}
      <div className="min-h-0 flex-1 overflow-y-auto p-4">
        {detailQ.isPending ? (
          <div className="flex h-32 items-center justify-center gap-2 text-xs text-muted">
            <Loader2 className="h-4 w-4 animate-spin" />
            加载中…
          </div>
        ) : detailQ.isError ? (
          <div className="flex items-start gap-1.5 rounded-btn bg-danger/10 px-3 py-2 text-xs text-danger">
            <TriangleAlert className="mt-px h-3.5 w-3.5 shrink-0" />
            <span>加载失败：{errText(detailQ.error)}</span>
          </div>
        ) : !detailQ.data.available ? (
          <div className="flex items-start gap-1.5 rounded-btn bg-warning/10 px-3 py-2 text-xs text-warning">
            <TriangleAlert className="mt-px h-3.5 w-3.5 shrink-0" />
            <span>{detailQ.data.note ?? '暂无数据'}</span>
          </div>
        ) : (
          <DetailBody d={detailQ.data} />
        )}
      </div>
    </div>
  )
}
