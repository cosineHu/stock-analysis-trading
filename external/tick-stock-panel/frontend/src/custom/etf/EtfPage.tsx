// ETF 看板页（§四十一）—— extensions 插槽页（fund/heatmap 先例同构）：
//   覆盖率条（vendor lib api.dataStatus 的 etf_daily/etf_enriched 卡，如实透出
//   同步状态）+ 看板表（/api/etf/board，instruments_etf 目录 × kline_etf_enriched
//   最新分区投影，零外呼纯本地数据面；涨跌幅默认降序，可过滤可排序）+
//   行详情（/api/kline/daily 面路由日K 30 行 + /api/fund/snapshot 场内档实时
//   快照）。红涨 #e05252 / 绿跌 #3ca37a（fund/heatmap 同款）。null=未同步
//   不补零（后端零 fabrication 口径的前端镜像）。
import { useState, useMemo } from 'react'
import { useQuery } from '@tanstack/react-query'
import { AlertTriangle, Loader2, RefreshCw, Search } from 'lucide-react'
import { PageHeader } from '@/components/PageHeader'
import { EmptyState } from '@/components/EmptyState'
import { cn } from '@/lib/cn'
import { api, type KlineRow } from '@/lib/api'
import { EtfApiError, etfApi, etfQK } from './api'

/** 涨跌语义色（fund/heatmap 同款：红涨 / 绿跌） */
const UP = '#e05252'
const DOWN = '#3ca37a'
const FLAT = '#94a3b8'

function pctColor(v: number | null): string {
  if (v == null || !Number.isFinite(v) || v === 0) return FLAT
  return v > 0 ? UP : DOWN
}

function fmtPct(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${v > 0 ? '+' : ''}${v.toFixed(2)}%`
}

/** ETF 价格 3 位小数（vendor lib/format.ts ETF 精度口径） */
function fmtPrice(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toFixed(3)
}

function fmtBig(v: number | null): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return v.toLocaleString('zh-CN')
}

function errText(err: unknown): string {
  if (err instanceof EtfApiError) {
    return err.code ? `${err.message}（${err.code}）` : err.message
  }
  return err instanceof Error ? err.message : String(err)
}

type SortKey = 'change_pct' | 'close' | 'volume' | 'amount' | 'name'

const SORT_COLS: ReadonlyArray<{ key: SortKey; label: string }> = [
  { key: 'name', label: '名称 / 代码' },
  { key: 'close', label: '收盘' },
  { key: 'change_pct', label: '涨跌幅' },
  { key: 'volume', label: '成交量' },
  { key: 'amount', label: '成交额' },
]

function Card({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <div className="overflow-hidden rounded-xl border border-border bg-surface/40">
      <div className="border-b border-border/60 px-3 py-2 text-xs font-semibold text-foreground">
        {title}
      </div>
      {children}
    </div>
  )
}

function Row({ label, value, valueClass }: { label: string; value: string; valueClass?: string }) {
  return (
    <div className="flex items-center justify-between gap-2 border-b border-border/40 px-3 py-1.5 last:border-b-0">
      <span className="text-[10px] text-muted">{label}</span>
      <span className={cn('truncate font-mono text-[11px] text-foreground', valueClass)} title={value}>
        {value}
      </span>
    </div>
  )
}

export function EtfPage() {
  const [filter, setFilter] = useState('')
  const [sortKey, setSortKey] = useState<SortKey>('change_pct')
  const [sortDesc, setSortDesc] = useState(true)
  const [selected, setSelected] = useState<string | null>(null)

  const boardQ = useQuery({ queryKey: etfQK.board(), queryFn: etfApi.board })
  const coverageQ = useQuery({ queryKey: ['etf', 'coverage'], queryFn: api.dataStatus })
  const klineQ = useQuery({
    queryKey: ['etf', 'kline', selected],
    queryFn: () => api.klineDaily(selected ?? '', 30),
    enabled: selected != null,
  })
  const snapshotQ = useQuery({
    queryKey: etfQK.snapshot(selected ?? ''),
    queryFn: () => etfApi.snapshot(selected ?? ''),
    enabled: selected != null,
  })

  const rows = boardQ.data?.rows ?? []
  const visible = useMemo(() => {
    const kw = filter.trim().toLowerCase()
    const filtered = kw
      ? rows.filter(r =>
          r.symbol.toLowerCase().includes(kw) ||
          (r.name ?? '').toLowerCase().includes(kw))
      : rows
    const dir = sortDesc ? -1 : 1
    return [...filtered].sort((a, b) => {
      if (sortKey === 'name') {
        const an = (a.name ?? a.symbol).toLowerCase()
        const bn = (b.name ?? b.symbol).toLowerCase()
        return an < bn ? -dir : an > bn ? dir : 0
      }
      const av = a[sortKey]
      const bv = b[sortKey]
      // null（未同步）恒排末尾，升降序一致——不参与涨跌排名
      if (av == null && bv == null) return 0
      if (av == null) return 1
      if (bv == null) return -1
      return av < bv ? -dir : av > bv ? dir : 0
    })
  }, [rows, filter, sortKey, sortDesc])

  const toggleSort = (key: SortKey) => {
    if (sortKey === key) {
      setSortDesc(d => !d)
    } else {
      setSortKey(key)
      setSortDesc(key !== 'name')
    }
  }

  const etfDaily = coverageQ.data?.etf_daily ?? null
  const etfEnriched = coverageQ.data?.etf_enriched ?? null

  const selectedRow = selected != null ? rows.find(r => r.symbol === selected) ?? null : null

  return (
    <div className="flex h-full flex-col">
      <PageHeader
        title="ETF 看板"
        subtitle={
          boardQ.data?.as_of
            ? `已同步 ${boardQ.data.total} 只 · enriched 最新 ${boardQ.data.as_of}`
            : '尚未同步任何 ETF enriched 数据（数据页发起同步后点亮）'
        }
        right={
          <button
            className="flex items-center gap-1 rounded-md border border-border px-2 py-1 text-[11px] text-secondary hover:text-foreground"
            onClick={() => { boardQ.refetch(); coverageQ.refetch() }}
          >
            <RefreshCw className={cn('h-3 w-3', boardQ.isFetching && 'animate-spin')} />
            刷新
          </button>
        }
      />

      {/* 覆盖率条（/api/data/status etf 卡如实透出；null=未同步） */}
      <div className="flex flex-wrap items-center gap-2 px-5 py-2 text-[11px] text-secondary">
        <span className="rounded-md border border-border px-2 py-0.5">
          kline_etf_daily: {etfDaily ? `${etfDaily.rows} 行 · 最新 ${etfDaily.latest_date}` : '未同步'}
        </span>
        <span className="rounded-md border border-border px-2 py-0.5">
          kline_etf_enriched: {etfEnriched ? `${etfEnriched.rows} 行 · 最新 ${etfEnriched.latest_date}` : '未同步'}
        </span>
      </div>

      {boardQ.isLoading ? (
        <div className="flex flex-1 items-center justify-center">
          <Loader2 className="h-6 w-6 animate-spin text-muted" />
        </div>
      ) : boardQ.isError ? (
        <div className="px-5 py-3">
          <div className="flex items-start gap-2 rounded-lg border border-amber-500/30 bg-amber-500/10 px-3 py-2 text-[12px] text-amber-600">
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0" />
            <span>{errText(boardQ.error)}</span>
          </div>
        </div>
      ) : rows.length === 0 ? (
        <EmptyState
          title="看板空"
          hint="instruments_etf 目录与 kline_etf_enriched 均无数据——先在数据页执行 ETF 同步管线（instruments → daily → adj_factor → enriched）。"
        />
      ) : (
        <div className={cn('flex min-h-0 flex-1 gap-4 px-5 pb-4', selected ? 'flex-col lg:flex-row' : '')}>
          {/* 看板表 */}
          <div className="flex min-h-0 flex-col overflow-hidden rounded-xl border border-border bg-surface/40 lg:flex-1">
            <div className="flex items-center gap-2 border-b border-border/60 px-3 py-2">
              <Search className="h-3.5 w-3.5 text-muted" />
              <input
                value={filter}
                onChange={e => setFilter(e.target.value)}
                placeholder="过滤代码 / 名称"
                className="w-48 bg-transparent text-[11px] text-foreground outline-none placeholder:text-muted"
              />
              <span className="ml-auto text-[10px] text-muted">{visible.length} / {boardQ.data?.total ?? 0}</span>
            </div>
            <div className="min-h-0 flex-1 overflow-auto">
              <table className="w-full border-collapse text-[11px]">
                <thead className="sticky top-0 z-10 bg-surface">
                  <tr className="text-left text-[10px] text-muted">
                    {SORT_COLS.map(c => (
                      <th
                        key={c.key}
                        className="cursor-pointer select-none border-b border-border/60 px-3 py-1.5 font-medium hover:text-foreground"
                        onClick={() => toggleSort(c.key)}
                      >
                        {c.label}
                        {sortKey === c.key && <span className="ml-1">{sortDesc ? '↓' : '↑'}</span>}
                      </th>
                    ))}
                  </tr>
                </thead>
                <tbody>
                  {visible.map(r => (
                    <tr
                      key={r.symbol}
                      className={cn(
                        'cursor-pointer border-b border-border/30 hover:bg-surface/60',
                        selected === r.symbol && 'bg-surface/80',
                      )}
                      onClick={() => setSelected(r.symbol === selected ? null : r.symbol)}
                    >
                      <td className="max-w-[220px] truncate px-3 py-1.5 text-foreground" title={`${r.name ?? '（未命名）'} ${r.symbol}`}>
                        <span className="text-secondary">{r.name ?? '（未命名）'}</span>
                        <span className="ml-2 font-mono text-muted">{r.symbol}</span>
                      </td>
                      <td className="px-3 py-1.5 font-mono">{fmtPrice(r.close)}</td>
                      <td className="px-3 py-1.5 font-mono" style={{ color: pctColor(r.change_pct) }}>
                        {fmtPct(r.change_pct)}
                      </td>
                      <td className="px-3 py-1.5 font-mono text-muted">{fmtBig(r.volume)}</td>
                      <td className="px-3 py-1.5 font-mono text-muted">{fmtBig(r.amount)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          </div>

          {/* 行详情（点选展开：实时快照 + 日K 30 行） */}
          {selected != null && (
            <div className="flex w-full shrink-0 flex-col gap-3 lg:w-80">
              <Card title={`实时快照 · ${selected}`}>
                {snapshotQ.isLoading ? (
                  <div className="flex items-center justify-center py-4">
                    <Loader2 className="h-4 w-4 animate-spin text-muted" />
                  </div>
                ) : snapshotQ.isError ? (
                  <div className="px-3 py-3 text-[11px] text-amber-600">{errText(snapshotQ.error)}</div>
                ) : snapshotQ.data?.degraded || !snapshotQ.data?.snapshot ? (
                  <div className="px-3 py-3 text-[11px] text-secondary">
                    {snapshotQ.data?.note ?? '上游未就绪（如实缺位，不补零）'}
                  </div>
                ) : (
                  <div>
                    <Row label="最新价" value={fmtPrice(snapshotQ.data.snapshot.last_price)}
                      valueClass={pctColor(snapshotQ.data.snapshot.price_change_ratio_pct)} />
                    <Row label="涨跌幅" value={fmtPct(snapshotQ.data.snapshot.price_change_ratio_pct)}
                      valueClass={pctColor(snapshotQ.data.snapshot.price_change_ratio_pct)} />
                    <Row label="成交量" value={fmtBig(snapshotQ.data.snapshot.volume)} />
                    <Row label="成交额" value={fmtBig(snapshotQ.data.snapshot.turnover)} />
                  </div>
                )}
              </Card>

              <Card title={`日K（前复权 · 近 30 交易日）`}>
                {klineQ.isLoading ? (
                  <div className="flex items-center justify-center py-4">
                    <Loader2 className="h-4 w-4 animate-spin text-muted" />
                  </div>
                ) : klineQ.isError ? (
                  <div className="px-3 py-3 text-[11px] text-amber-600">{errText(klineQ.error)}</div>
                ) : (klineQ.data?.rows ?? []).length === 0 ? (
                  <div className="px-3 py-3 text-[11px] text-secondary">该标的本地无日K数据</div>
                ) : (
                  <div className="max-h-64 overflow-auto">
                    <table className="w-full border-collapse text-[11px]">
                      <thead className="sticky top-0 bg-surface">
                        <tr className="text-left text-[10px] text-muted">
                          <th className="border-b border-border/60 px-3 py-1 font-medium">日期</th>
                          <th className="border-b border-border/60 px-2 py-1 font-medium">收</th>
                          <th className="border-b border-border/60 px-2 py-1 font-medium">高</th>
                          <th className="border-b border-border/60 px-2 py-1 font-medium">低</th>
                        </tr>
                      </thead>
                      <tbody>
                        {[...(klineQ.data?.rows ?? [])].reverse().map((k: KlineRow) => (
                          <tr key={k.date} className="border-b border-border/30">
                            <td className="px-3 py-1 font-mono text-muted">{k.date}</td>
                            <td className="px-2 py-1 font-mono">{fmtPrice(k.close)}</td>
                            <td className="px-2 py-1 font-mono">{fmtPrice(k.high)}</td>
                            <td className="px-2 py-1 font-mono">{fmtPrice(k.low)}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </Card>

              {selectedRow && (
                <Card title="看板行（本地数据面）">
                  <Row label="收盘（前复权）" value={fmtPrice(selectedRow.close)} />
                  <Row label="涨跌幅（对次新分区）" value={fmtPct(selectedRow.change_pct)}
                    valueClass={pctColor(selectedRow.change_pct)} />
                  <Row label="成交量" value={fmtBig(selectedRow.volume)} />
                  <Row label="成交额" value={fmtBig(selectedRow.amount)} />
                </Card>
              )}
            </div>
          )}
        </div>
      )}
    </div>
  )
}
