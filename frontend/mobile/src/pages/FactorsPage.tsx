import { useMemo, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { AlertTriangle, ChevronDown, ChevronRight, Search } from 'lucide-react'
import { PullToRefresh, Segmented, SpinLoading } from 'antd-mobile'
import { factorApi } from '../api/factors'
import type { FactorAssetType, FactorItem } from '../api/factors'

// 因子库页（mobile-factors 票）：FactorTspController 目录面的移动形态。
// 只做浏览/检索/展开看口径；公式校验与试算（validate/trial/custom）留桌面
// ——公式编辑需即时编译反馈，移动端不适合。零后端改动。
// 零编造口径：available=false 的因子如实标「缺列」并列出缺失输入列，
// 不隐藏、不假装可用（这些因子当前算不出来，隐藏会让人误以为库里没有）。

const STABILITY_LABEL: Record<string, string> = {
  stable: '稳定', unstable: '不稳定', deprecated: '已废弃',
}

function FactorCard({ item, open, onToggle }: { item: FactorItem; open: boolean; onToggle: () => void }) {
  return (
    <li className={`rounded-xl border bg-slate-900/60 ${item.available ? 'border-slate-800' : 'border-amber-500/30'}`}>
      <button
        type="button"
        onClick={onToggle}
        className="flex w-full items-start justify-between gap-2 p-3 text-left"
        aria-label={`展开 ${item.label}`}
      >
        <span className="flex min-w-0 items-start gap-1.5">
          <span className="mt-0.5 shrink-0 text-slate-500">
            {open ? <ChevronDown size={14} /> : <ChevronRight size={14} />}
          </span>
          <span className="min-w-0">
            <span className="flex items-center gap-1.5">
              <span className="truncate text-sm font-medium text-slate-100">{item.label}</span>
              {item.kind === 'virtual' && (
                <span className="shrink-0 rounded border border-violet-500/40 bg-violet-500/15 px-1 py-0.5 text-[9px] leading-none text-violet-400">
                  派生
                </span>
              )}
              {!item.available && (
                <span className="flex shrink-0 items-center gap-0.5 rounded border border-amber-500/40 bg-amber-500/15 px-1 py-0.5 text-[9px] leading-none text-amber-400">
                  <AlertTriangle size={8} />
                  缺列
                </span>
              )}
            </span>
            <span className="mt-0.5 block truncate font-mono text-[10px] text-slate-600">{item.id}</span>
          </span>
        </span>
        <span className="shrink-0 text-[10px] text-slate-500">{item.group}</span>
      </button>

      {open && (
        <div className="space-y-2 border-t border-slate-800/80 px-3 py-2">
          <p className="text-[12px] leading-relaxed text-slate-300">{item.formula}</p>
          <div className="flex flex-wrap gap-x-3 gap-y-1 text-[10px] text-slate-500">
            <span>预热 {item.warmup_bars} 根</span>
            {item.unit !== 'none' && <span>单位 {item.unit}</span>}
            <span>{STABILITY_LABEL[item.stability] ?? item.stability}</span>
            {item.pit && <span className="text-sky-400">PIT</span>}
            {item.scale_free && <span>无量纲</span>}
            <span>适用 {item.asset_types.join('/')}</span>
            {item.status && <span className="text-emerald-400">状态 {item.status}</span>}
            {item.archived && <span className="text-slate-400">已归档</span>}
          </div>
          {item.dependencies.length > 0 && (
            <p className="font-mono text-[10px] text-slate-600">
              依赖 {item.dependencies.join(' · ')}
            </p>
          )}
          {!item.available && item.missing_dependencies.length > 0 && (
            <p className="rounded border border-amber-500/30 bg-amber-500/10 px-2 py-1 text-[10px] text-amber-400">
              缺输入列 {item.missing_dependencies.join(' · ')} — 该因子当前无法计算（不隐藏，如实标注）
            </p>
          )}
        </div>
      )}
    </li>
  )
}

export default function FactorsPage() {
  const [asset, setAsset] = useState<FactorAssetType>('stock')
  const [group, setGroup] = useState<string>('全部')
  const [q, setQ] = useState('')
  const [openId, setOpenId] = useState<string | null>(null)
  const [onlyAvailable, setOnlyAvailable] = useState(false)

  const q_ = useQuery({
    queryKey: ['factors', asset],
    queryFn: () => factorApi.list(asset),
    staleTime: 300_000,
  })

  const all = q_.data?.factors ?? []
  const groups = useMemo(() => {
    const set = new Set(all.map(f => f.group))
    return ['全部', ...Array.from(set)]
  }, [all])

  const visible = useMemo(() => {
    const kw = q.trim().toLowerCase()
    return all.filter(f => {
      if (group !== '全部' && f.group !== group) return false
      if (onlyAvailable && !f.available) return false
      if (kw && !`${f.id} ${f.label}`.toLowerCase().includes(kw)) return false
      return true
    })
  }, [all, group, q, onlyAvailable])

  const unavailableCount = all.filter(f => !f.available).length

  return (
    <PullToRefresh onRefresh={async () => { await q_.refetch() }}>
      <Segmented
        value={asset}
        onChange={v => { setAsset(v as FactorAssetType); setGroup('全部'); setOpenId(null) }}
        className="mb-2"
        options={[
          { value: 'stock', label: '股票' },
          { value: 'etf', label: 'ETF' },
        ]}
      />

      <div className="mb-2 flex items-center gap-2 rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2">
        <Search size={14} className="shrink-0 text-slate-500" />
        <input
          value={q}
          onChange={e => setQ(e.target.value)}
          placeholder="搜索因子 id / 名称"
          className="min-w-0 flex-1 bg-transparent text-sm text-slate-100 outline-none placeholder:text-slate-600"
        />
      </div>

      <p className="mb-2 px-1 text-[11px] text-slate-500">
        共 {all.length} 个因子
        {unavailableCount > 0 ? ` · ${unavailableCount} 个缺列不可用` : ''}
        {group !== '全部' || q || onlyAvailable ? ` · 筛出 ${visible.length} 个` : ''}
      </p>

      <div className="mb-3 flex gap-1.5 overflow-x-auto pb-1">
        {groups.map(g => (
          <button
            key={g}
            type="button"
            onClick={() => { setGroup(g); setOpenId(null) }}
            className={`shrink-0 rounded-full border px-2.5 py-1 text-[11px] transition-colors ${
              group === g
                ? 'border-sky-500/50 bg-sky-500/20 text-sky-300'
                : 'border-slate-700 bg-slate-900/60 text-slate-400'
            }`}
          >
            {g}
          </button>
        ))}
        <button
          type="button"
          onClick={() => setOnlyAvailable(v => !v)}
          className={`shrink-0 rounded-full border px-2.5 py-1 text-[11px] ${
            onlyAvailable
              ? 'border-emerald-500/50 bg-emerald-500/20 text-emerald-300'
              : 'border-slate-700 bg-slate-900/60 text-slate-400'
          }`}
        >
          仅可用
        </button>
      </div>

      {q_.isPending && <div className="grid place-items-center py-16"><SpinLoading color="primary" /></div>}
      {q_.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {q_.error?.message ?? '加载失败'}
        </p>
      )}
      {q_.isSuccess && visible.length === 0 && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          无匹配因子 · 换个分组或清空搜索
        </p>
      )}

      <ul className="space-y-2">
        {visible.map(f => (
          <FactorCard
            key={f.id}
            item={f}
            open={openId === f.id}
            onToggle={() => setOpenId(openId === f.id ? null : f.id)}
          />
        ))}
      </ul>

      <p className="mt-3 px-1 text-[10px] leading-relaxed text-slate-600">
        因子公式校验与试算、自建因子请在桌面端操作。这里只展示目录口径（公式/预热/依赖/可用性）。
      </p>
    </PullToRefresh>
  )
}
