import { useMemo, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useSearchParams } from 'react-router-dom'
import { ChevronLeft, Download, RefreshCw, TriangleAlert } from 'lucide-react'
import { SearchBar, SpinLoading, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { extDataApi, type ExtConfig, type ExtRow } from '../api/extdata'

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

  return (
    <div className="space-y-3">
      {/* 段控 + 刷新 */}
      <div className="flex items-center gap-2">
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
        <button
          onClick={() => rowsQ.refetch()}
          className="ml-auto flex items-center gap-1 text-xs text-slate-400"
        >
          <RefreshCw className={`h-3.5 w-3.5 ${rowsQ.isFetching ? 'animate-spin' : ''}`} />
        </button>
      </div>

      {/* 搜索 + 获取数据 */}
      <div className="flex items-center gap-2">
        <div className="flex-1">
          <SearchBar
            value={keyword}
            onChange={setKeyword}
            placeholder="搜索标签"
            clearable
            style={{ '--background': '#0f172a', '--border-radius': '8px' } as React.CSSProperties}
          />
        </div>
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
            数据日期 {config?.latest_sync_date ?? '—'} · {labels.length} 个标签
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
