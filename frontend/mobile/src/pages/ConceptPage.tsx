import { useMemo, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useSearchParams } from 'react-router-dom'
import { ChevronLeft, Download, RefreshCw, TriangleAlert } from 'lucide-react'
import { SearchBar, SpinLoading, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { extDataApi, type ExtConfig, type ExtRow } from '../api/extdata'
import { ladderApi } from '../api/ladder'
import { aggregateLimitHeat, limitUpSetOf, resolvePrevFace } from '../lib/conceptHeat'

// 概念/行业分析页（mobile-capabilities 票，桌面 /concept-analysis 移动化）：
//   段控 概念(ext_gn_ths)/行业(ext_hy_ths) → 全量行 columns 投影轻量拉取 →
//   客户端按分隔符（、，,；;|/空格-）拆维度标签计数（热度降序）→ 点标签钻取
//   成分股（dimension-members 服务端边界匹配 + instruments 真名）。
//   「获取数据」= POST presets/{id}/fetch（30s+，与桌面同语义），成功后失效重查。

/** 维度标签拆分：与后端 dimension-members 边界正则同一分隔符集合。 */
function splitLabels(raw: string | null | undefined): string[] {
  if (!raw) return []
  return raw.split(/[、，,；;|/\s-]+/).map(s => s.trim()).filter(Boolean)
}

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

/** 配置 id → 段控定义（字段名从 fields 动态取，不硬编码列名）。 */
const SEGMENTS = [
  { key: 'ext_gn_ths', label: '概念' },
  { key: 'ext_hy_ths', label: '行业' },
  { key: 'limit_heat', label: '涨停热度' },
] as const

function dimFieldOf(config: ExtConfig): string {
  // 维度字段 = fields 中除 symbol/code/代码类基础列外、label 含「所属」的列；
  // 兜底：倒数第二列（上游布局 symbol,code,代码,简称,所属X）。
  const hit = config.fields.find(f => f.name.includes('所属') || f.label.includes('所属'))
  if (hit) return hit.name
  return config.fields[config.fields.length - 1]?.name ?? ''
}

interface LabelCount {
  label: string
  count: number
}

function countLabels(rows: ExtRow[], field: string): LabelCount[] {
  const counts = new Map<string, number>()
  for (const row of rows) {
    for (const label of splitLabels(row[field])) {
      counts.set(label, (counts.get(label) ?? 0) + 1)
    }
  }
  return [...counts.entries()]
    .map(([label, count]) => ({ label, count }))
    .sort((a, b) => b.count - a.count)
}

function MembersDrill({
  configId,
  field,
  value,
  onBack,
}: {
  configId: string
  field: string
  value: string
  onBack: () => void
}) {
  const membersQ = useQuery({
    queryKey: ['extdata', 'members', configId, field, value],
    queryFn: () => extDataApi.dimensionMembers(configId, field, value),
  })
  return (
    <div>
      <button
        onClick={onBack}
        className="mb-2 flex items-center gap-1 text-xs text-sky-400"
      >
        <ChevronLeft className="h-4 w-4" /> {value}
      </button>
      {membersQ.isPending ? (
        <div className="flex justify-center py-10">
          <SpinLoading color="default" />
        </div>
      ) : membersQ.isError ? (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
          加载失败：{errText(membersQ.error)}
        </div>
      ) : (
        <>
          <p className="mb-1.5 text-[11px] text-slate-500">
            共 {membersQ.data?.total ?? 0} 只成分股
          </p>
          <div className="divide-y divide-slate-800/60 rounded-xl border border-slate-800 bg-slate-900/60">
            {(membersQ.data?.rows ?? []).map((row, i) => {
              const sym = row['股票代码'] ?? row['symbol'] ?? ''
              return (
                <Link
                  key={i}
                  to={`/stock-detail?symbol=${encodeURIComponent(String(sym))}`}
                  className="flex items-center gap-2 px-3 py-2 text-xs active:bg-slate-800/50"
                >
                  <span className="truncate text-slate-100">
                    {row['股票简称'] ?? row['name'] ?? '—'}
                  </span>
                  <span className="ml-auto shrink-0 font-mono text-[11px] text-slate-400">
                    {sym || '—'}
                  </span>
                </Link>
              )
            })}
            {(membersQ.data?.rows?.length ?? 0) === 0 && (
              <div className="px-3 py-4 text-center text-xs text-slate-500">无成分股数据</div>
            )}
          </div>
        </>
      )}
    </div>
  )
}

export default function ConceptPage() {
  const queryClient = useQueryClient()
  const [seg, setSeg] = useState<(typeof SEGMENTS)[number]['key']>('ext_gn_ths')
  // ?keyword= 直达（首页题材热榜卡点击钻取同语义）
  const [params] = useSearchParams()
  const [keyword, setKeyword] = useState(params.get('keyword') ?? '')
  const [drill, setDrill] = useState<string | null>(null)
  const [fetching, setFetching] = useState(false)

  const configsQ = useQuery({ queryKey: ['extdata', 'configs'], queryFn: extDataApi.configs })
  const config = configsQ.data?.items.find(c => c.id === seg)
  const field = config ? dimFieldOf(config) : ''

  const rowsQ = useQuery({
    queryKey: ['extdata', 'rows', seg, field],
    queryFn: () => extDataApi.rows(seg, { columns: field }),
    enabled: field !== '',
  })

  const labels = useMemo(
    () => countLabels(rowsQ.data?.rows ?? [], field),
    [rowsQ.data, field],
  )
  const filtered = useMemo(
    () => (keyword ? labels.filter(l => l.label.includes(keyword)) : labels),
    [labels, keyword],
  )

  const fetchPreset = async () => {
    setFetching(true)
    try {
      const res = await extDataApi.fetchPreset(seg)
      Toast.show({ content: `已同步 ${res.rows ?? 0} 行`, position: 'top' })
      await queryClient.invalidateQueries({ queryKey: ['extdata'] })
    } catch (e) {
      Toast.show({ content: `同步失败：${errText(e)}`, position: 'top' })
    } finally {
      setFetching(false)
    }
  }

  if (drill != null && config) {
    return <MembersDrill configId={config.id} field={field} value={drill} onBack={() => setDrill(null)} />
  }

  // [M26-P1 修] 段控/搜索条对所有段共享——此前 limit_heat 分支整页 return，
  // 段控不渲染，点进涨停热度后用户被困（只能退出页面重进才能切回概念/行业）。
  // 段控三段通用；搜索条两态共用（keyword 过滤语义一致）；「获取数据」只属于
  // ext 表段（limit_heat 无 preset 面），留在 ext 分支内。
  const segTabs = (
    <div className="flex rounded-lg border border-slate-800 bg-slate-900/60 p-0.5">
      {SEGMENTS.map(s => (
        <button
          key={s.key}
          onClick={() => {
            setSeg(s.key)
            setDrill(null)
          }}
          className={`rounded-md px-3 py-1 text-xs transition-colors ${
            seg === s.key ? 'bg-sky-500/20 text-sky-300' : 'text-slate-400'
          }`}
        >
          {s.label}
        </button>
      ))}
    </div>
  )

  const searchBar = (
    <div className="min-w-0 flex-1">
      <SearchBar
        value={keyword}
        onChange={setKeyword}
        placeholder="搜索标签"
        clearable
        style={{ '--background': '#0f172a', '--border-radius': '8px' } as React.CSSProperties}
      />
    </div>
  )

  // [M22] 涨停热度段（开盘啦题材库形态的吸收）：列表独立渲染分支——ext 表逻辑
  // （configs/rows/dimField）与本段无关，skip 避免空转请求
  if (seg === 'limit_heat') {
    return (
      <div className="space-y-3">
        {segTabs}
        <div className="flex items-center gap-2">{searchBar}</div>
        <LimitHeatList keyword={keyword} />
      </div>
    )
  }

  return (
    <div className="space-y-3">
      {/* 段控 + 刷新 */}
      <div className="flex items-center gap-2">
        {segTabs}
        <button
          onClick={() => rowsQ.refetch()}
          className="ml-auto flex items-center gap-1 text-xs text-slate-400"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${rowsQ.isFetching ? 'animate-spin' : ''}`} />
        </button>
      </div>

      {/* 搜索 + 获取数据 */}
      <div className="flex items-center gap-2">
        {searchBar}
        <button
          onClick={fetchPreset}
          disabled={fetching}
          className="flex shrink-0 items-center gap-1 rounded-lg border border-slate-700 bg-slate-900 px-2.5 py-2 text-[11px] text-slate-300 disabled:opacity-50"
        >
          {fetching ? (
            <SpinLoading style={{ '--size': '12px' }} />
          ) : (
            <Download className="h-3.5 w-3.5" />
          )}
          获取数据
        </button>
      </div>

      {configsQ.isError ? (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
          <TriangleAlert className="mr-1 inline h-3.5 w-3.5" />
          配置加载失败：{errText(configsQ.error)}
        </div>
      ) : rowsQ.isPending ? (
        <div className="flex justify-center py-12">
          <SpinLoading color="default" />
        </div>
      ) : rowsQ.isError ? (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
          数据加载失败：{errText(rowsQ.error)}
        </div>
      ) : (
        <>
          <p className="text-[11px] text-slate-500">
            {configsQ.isPending
              ? '数据日期加载中…'
              : `数据日期 ${config?.latest_sync_date ?? '—'} · ${labels.length} 个标签`}
            · {rowsQ.data?.total ?? 0} 行
          </p>
          <div className="divide-y divide-slate-800/60 rounded-xl border border-slate-800 bg-slate-900/60">
            {filtered.slice(0, 200).map(l => (
              <button
                key={l.label}
                onClick={() => setDrill(l.label)}
                className="flex w-full items-center gap-2 px-3 py-2 text-left text-xs"
              >
                <span className="truncate text-slate-100">{l.label}</span>
                <span className="ml-auto shrink-0 rounded bg-sky-500/15 px-1.5 py-0.5 text-[10px] text-sky-300">
                  {l.count}
                </span>
              </button>
            ))}
            {filtered.length === 0 && (
              <div className="px-3 py-6 text-center text-xs text-slate-500">
                {keyword ? '无匹配标签' : '暂无数据——先点「获取数据」同步'}
              </div>
            )}
            {filtered.length > 200 && (
              <div className="px-3 py-2 text-center text-[11px] text-slate-500">
                仅显示前 200 个，共 {filtered.length} 个——请用搜索缩小范围
              </div>
            )}
          </div>
        </>
      )}
    </div>
  )
}

// [M22] 涨停热度段（开盘啦题材库完整页形态的吸收——M17 首页热榜的完整化）：
// 概念涨停数全列表 + 排名跃升标记（较昨日上升/下降 N 位）。数据面零后端改动：
// limit-ladder 今日 + 昨日面两请求 × ext_gn_ths 概念映射（symbol+概念两列投影）。
// 跃升依赖昨日面：昨日分区缺 → 跃升整列降级如实缺（ADR-0003）。点行跳概念钻取
// （?keyword= 复用 ext 维度成员端点——涨停热度是计数视角、成员面归 ext 既有钻取，
// 不重复建设）。
//
// [M127] 「昨日面」取自后端 `prev_as_of`，不再用设备时钟推。此前实现用
// `new Date()` + 同月回绕算昨日，两处都错：
//   ① 月末回绕算出不存在的日期（2026-12-01 → "2026-12-30"、2026-11-01 →
//      "2026-11-31"、2027-01-01 → "2027-01-31"）；
//   ② 更根本的是「今日面」本身就是**最新分区**（周末/盘前为上周五），而设备
//      时钟的「昨日」是日历昨日——实测两面对比时「昨日」as_of=2026-11-23 比
//      「今日」as_of=2026-11-20 晚三天，跃升列拿未来位次算差值，整列编数。
function LimitHeatList({ keyword }: { keyword: string }) {
  const todayQ = useQuery({
    queryKey: ['ladder', 'heat-today'],
    queryFn: () => ladderApi.ladder(),
    staleTime: 60_000,
  })
  // 昨日面日只认后端给的基准分区，且必须严格早于今日面（resolvePrevFace 兜方向）；
  // 缺失（首日无更早分区/后端回归给倒序）→ 不请求、跃升列降级
  const prevAsOf = resolvePrevFace(todayQ.data?.as_of, todayQ.data?.prev_as_of)
  const prevQ = useQuery({
    queryKey: ['ladder', 'heat-prev', prevAsOf],
    queryFn: () => ladderApi.ladder(prevAsOf ?? undefined),
    enabled: prevAsOf != null,
    staleTime: 10 * 60_000,
  })
  const configsQ = useQuery({ queryKey: ['extdata', 'configs'], queryFn: extDataApi.configs })
  const config = configsQ.data?.items.find(c => c.id === 'ext_gn_ths')
  const field = config?.fields.find(f => f.name.includes('所属') || f.label.includes('所属'))?.name
  const rowsQ = useQuery({
    queryKey: ['extdata', 'rows', 'ext_gn_ths', 'symbol', field],
    queryFn: () => extDataApi.rows('ext_gn_ths', { columns: `symbol,${field}` }),
    enabled: field != null,
    staleTime: 5 * 60_000,
  })

  const rows = useMemo(() => {
    if (field == null || !rowsQ.data) return []
    const todaySet = limitUpSetOf(todayQ.data?.tiers ?? [])
    const prevSet = limitUpSetOf(prevQ.data?.tiers ?? [])
    return aggregateLimitHeat(rowsQ.data.rows, row => row[field] ?? null, todaySet, prevSet)
  }, [todayQ.data, prevQ.data, rowsQ.data, field])

  const filtered = keyword ? rows.filter(r => r.label.includes(keyword)) : rows

  if (todayQ.isPending || rowsQ.isPending) {
    return <div className="flex justify-center py-12"><SpinLoading color="default" /></div>
  }
  if (rowsQ.isError) {
    return (
      <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
        <TriangleAlert className="mr-1 inline h-3.5 w-3.5" />
        概念映射加载失败：{errText(rowsQ.error)}
      </div>
    )
  }
  return (
    <div>
      <p className="text-[11px] leading-relaxed text-slate-500">
        {rows.length} 个题材有今日涨停
        {todayQ.data?.as_of ? `（${todayQ.data.as_of}）` : ''}
        {' '}· 排名跃升 = 较昨日位次变化
        {prevAsOf == null
          ? '（无更早交易日，跃升列降级）'
          : prevQ.isError
            ? '（昨日面加载失败，跃升列降级）'
            : ''}
      </p>
      <div className="divide-y divide-slate-800/60 rounded-xl border border-slate-800 bg-slate-900/60">
        {filtered.slice(0, 100).map((r, i) => (
          <div key={r.label} className="flex items-center gap-2 px-3 py-2 text-xs">
            <span className={`w-6 shrink-0 text-right font-mono ${i < 3 ? 'text-red-400' : 'text-slate-500'}`}>
              {i + 1}.
            </span>
            <Link
              to={`/concept-analysis?keyword=${encodeURIComponent(r.label)}`}
              className="min-w-0 truncate text-slate-100"
            >
              {r.label}
            </Link>
            <span className="ml-auto flex shrink-0 items-center gap-1.5">
              {r.delta != null && r.delta !== 0 && (
                <span className={`font-mono text-[10px] ${r.delta > 0 ? 'text-red-400' : 'text-emerald-400'}`}>
                  {Math.abs(r.delta)}{r.delta > 0 ? '↑' : '↓'}
                </span>
              )}
              <span className="rounded border border-red-500/40 px-1.5 py-0.5 text-[10px] text-red-400">
                {r.count}个涨停
              </span>
            </span>
          </div>
        ))}
        {filtered.length === 0 && (
          <div className="px-3 py-6 text-center text-xs text-slate-500">
            {keyword ? '无匹配题材' : '今日暂无题材涨停（或概念映射未同步）'}
          </div>
        )}
        {filtered.length > 100 && (
          <div className="px-3 py-2 text-center text-[11px] text-slate-500">
            仅显示前 100 个，共 {filtered.length} 个——请用搜索缩小范围
          </div>
        )}
      </div>
    </div>
  )
}
