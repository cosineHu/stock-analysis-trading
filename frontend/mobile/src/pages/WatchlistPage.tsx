import { useEffect, useMemo, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router-dom'
import { ChevronDown, ChevronRight, Flag, Folder, Plus, Search, X } from 'lucide-react'
import { ActionSheet, Button, Dialog, Popup, SpinLoading, TextArea, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { klineApi, quotePct, watchApi, watchQK } from '../api/watch'
import type { WatchlistEntry, WatchlistGroup } from '../api/watch'
import { useWatchOnline, useWatchSnapshot } from '../hooks/useWatchSnapshot'
import { cachedAtLabel, isEntriesPayload, isGroupsPayload, isQuotesPayload, offlineQuotes } from '../lib/watchOfflineSnapshot'
import { fmtPct, fmtPrice, pctTone } from '../lib/format'
import { extProjectionsForKeys, specKeys } from '../lib/extProjection'
import { freshnessBadge } from '../lib/quoteFreshness'
import type { ExtProjection } from '../lib/extProjection'
import { ExtChips, ExtColumnsPicker } from '../components/ExtColumnsPicker'

// 自选页（/watchlist，tab2，票 M9-02）：
//  - GET /api/watchlist（列表序）+ GET /api/watchlist/groups → 分组折叠分区
//    （group_ids M:N：条目按归属在多个分组各出现一次；空 group_ids 归「未分组」）；
//  - 行内快照：GET /api/watchlist/quotes 15s 轮询（与看盘页同 query key 共享缓存），
//    缓存未命中的标的如实显示「—」（后端缺源字段 null 不补零）；
//  - 增删：搜索添加走 GET /api/kline/instruments/search（票19 本地目录 contains 过滤，
//    代码/名称均可命中）；删除走 DELETE /api/watchlist/{symbol}（二次确认）。

/** 分组色枚举 → 圆点底色（12 色，WatchlistGroupColor） */
const GROUP_DOT: Record<string, string> = {
  sky: 'bg-sky-400',
  blue: 'bg-blue-400',
  indigo: 'bg-indigo-400',
  violet: 'bg-violet-400',
  fuchsia: 'bg-fuchsia-400',
  rose: 'bg-rose-400',
  orange: 'bg-orange-400',
  amber: 'bg-amber-400',
  lime: 'bg-lime-400',
  emerald: 'bg-emerald-400',
  teal: 'bg-teal-400',
  cyan: 'bg-cyan-400',
}

interface Section {
  key: string
  name: string
  color: string | null
  entries: WatchlistEntry[]
}

const GROUP_COLOR_BG: Record<string, string> = {
  sky: '#0ea5e9', blue: '#3b82f6', indigo: '#6366f1', violet: '#8b5cf6',
  fuchsia: '#d946ef', rose: '#f43f5e', orange: '#f97316', amber: '#f59e0b',
  lime: '#84cc16', emerald: '#10b981', teal: '#14b8a6', cyan: '#06b6d4',
}

const UNGROUPED_KEY = '__ungrouped'
const POSITION_KEY = '__position'

export default function WatchlistPage() {
  const queryClient = useQueryClient()
  const entriesQ = useWatchSnapshot('entries', watchApi.list, isEntriesPayload)
  const groupsQ = useWatchSnapshot('groups', watchApi.groups, isGroupsPayload)
  const quotesQ = useWatchSnapshot('quotes', watchApi.quotes, isQuotesPayload)
  const online = useWatchOnline()
  const snapshotOnly = !online || !!entriesQ.data?.offline || !!groupsQ.data?.offline || !!quotesQ.data?.offline
  const readonly = !online || !entriesQ.data || !groupsQ.data || !!entriesQ.data?.offline || !!groupsQ.data?.offline || !!quotesQ.data?.offline
  const canWrite = () => !readonly && navigator.onLine && entriesQ.isCurrentOwner()
  const snapshotTimes = [
    ['自选', entriesQ.data], ['行情', quotesQ.data], ['分组', groupsQ.data],
  ] as const

  const entries = useMemo(() => entriesQ.data?.value.symbols ?? [], [entriesQ.data])
  const quotePayload = (quotesQ.data?.offline || !online) && quotesQ.data ? offlineQuotes(quotesQ.data.value) : quotesQ.data?.value
  const quoteBy = useMemo(
    () => new Map((quotePayload?.quotes ?? []).map(q => [q.symbol, q])),
    [quotePayload],
  )
  const inList = useMemo(() => new Set(entries.map(e => e.symbol)), [entries])

  // 扩展列投影（M145）：请求 spec（configId.field 逗号分隔）→ 行键列表；仅在
  // spec 非空时取数（enriched 是重面端点，无请求即不发）。未知 spec 后端 400，
  // 本页只提示不阻断（价格/分组主路径仍用轻面 quotes）。
  const [extColumns, setExtColumns] = useState('')
  const extKeys = useMemo(() => specKeys(extColumns), [extColumns])
  const enrichedQ = useQuery({
    queryKey: [...watchQK.enriched(extColumns), entriesQ.server, entriesQ.owner],
    queryFn: () => watchApi.enriched(extColumns),
    enabled: !readonly && extKeys.length > 0,
  })
  const extBySymbol = useMemo(() => {
    const map = new Map<string, ExtProjection[]>()
    for (const row of enrichedQ.data?.rows ?? []) {
      const items = extProjectionsForKeys(row as Record<string, unknown>, extKeys)
      if (items.length > 0) map.set(row.symbol, items)
    }
    return map
  }, [enrichedQ.data, extKeys])

  // 分组分区：标记持仓固定分区居首（布尔条目标记非真分组，桌面「持仓」页签同语义）；
  // 组序 = 分组栏序；未分组恒居末
  const sections = useMemo<Section[]>(() => {
    const groups = groupsQ.data?.value.groups ?? []
    const members = new Map<string, WatchlistEntry[]>()
    const ungrouped: WatchlistEntry[] = []
    const position: WatchlistEntry[] = []
    for (const e of entries) {
      if (e.position_flag) position.push(e)
      if ((e.group_ids ?? []).length === 0) {
        ungrouped.push(e)
        continue
      }
      for (const gid of e.group_ids ?? []) {
        const arr = members.get(gid)
        if (arr == null) members.set(gid, [e])
        else arr.push(e)
      }
    }
    return [
      // 持仓分区空时整体隐藏（虚拟分区，非常驻）
      ...(position.length > 0
        ? [{ key: POSITION_KEY, name: '持仓', color: null, entries: position }]
        : []),
      ...groups.map(g => ({
        key: g.id,
        name: g.name,
        color: typeof g.color === 'string' ? g.color : null,
        entries: members.get(g.id) ?? [],
      })),
      { key: UNGROUPED_KEY, name: '未分组', color: null, entries: ungrouped },
    ]
  }, [entries, groupsQ.data])

  const [collapsed, setCollapsed] = useState<Set<string>>(() => new Set())
  const toggle = (key: string) =>
    setCollapsed(prev => {
      const next = new Set(prev)
      if (next.has(key)) next.delete(key)
      else next.add(key)
      return next
    })

  const [removing, setRemoving] = useState(false)
  const onRemove = async (symbol: string) => {
    if (readonly || removing) return
    const ok = await Dialog.confirm({ content: `将 ${symbol} 移出自选？` })
    if (!ok) return
    setRemoving(true)
    try {
      if (!canWrite()) return
      await watchApi.remove(symbol)
      await queryClient.invalidateQueries({ queryKey: watchQK.all })
      Toast.show({ content: '已移除' })
    } catch (e) {
      Toast.show({ content: e instanceof ApiError ? e.message : '移除失败，请稍后重试', position: 'top' })
    } finally {
      setRemoving(false)
    }
  }

  // 选中分组时走增量加入，保留该标的已有的其他分组归属；「移出到未分组」仍是清空全部归属。
  const [groupSheet, setGroupSheet] = useState<{ entry: WatchlistEntry } | null>(null)
  const [groupPending, setGroupPending] = useState(false)
  const openGroupSheet = (e: WatchlistEntry) => setGroupSheet({ entry: e })
  const onAssignGroup = async (group: WatchlistGroup | null) => {
    if (readonly || !groupSheet || groupPending) return
    setGroupPending(true)
    try {
      if (!canWrite()) return
      if (group) await watchApi.addSymbolToGroup(groupSheet.entry.symbol, group.id)
      else await watchApi.setSymbolGroup(groupSheet.entry.symbol, null)
      await queryClient.invalidateQueries({ queryKey: watchQK.all })
      Toast.show({ content: group ? `已加入「${group.name}」` : '已移出到未分组' })
      setGroupSheet(null)
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '分组操作失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setGroupPending(false)
    }
  }

  // 批量导入（mobile-import 票）：粘贴文本（任意分隔符）→ import-codes 解析
  // + instruments 匹配 → 批量入库；matched/unmatched 计数如实 Toast。
  const [importOpen, setImportOpen] = useState(false)
  const [importText, setImportText] = useState('')
  const [importPending, setImportPending] = useState(false)
  const submitImport = async () => {
    if (readonly || !importText.trim() || importPending) return
    setImportPending(true)
    try {
      if (!canWrite()) return
      const r = await watchApi.importCodes(importText)
      // 两段式（桌面同构）：import-codes 仅解析报告——matched 代码批量入库
      // （POST /batch），unmatched 计数如实报告（不静默丢弃）
      const matched = (r.candidates ?? [])
        .filter(c => c.matched && !c.already_in_watchlist)
        .map(c => c.code)
      if (matched.length > 0) {
        if (!canWrite()) return
        await watchApi.batchAdd(matched)
      }
      Toast.show({
        content: `导入 ${matched.length} 只${r.unmatched_count > 0 ? ` · 未识别 ${r.unmatched_count}` : ''}${r.matched_count - matched.length > 0 ? ` · 已在自选 ${r.matched_count - matched.length}` : ''}`,
        duration: 2200,
      })
      await queryClient.invalidateQueries({ queryKey: watchQK.all })
      setImportOpen(false)
      setImportText('')
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '导入失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setImportPending(false)
    }
  }

  // 分组 CRUD（mobile-groups-mgmt 票）：新建（名称+12 色点选）/ 删除（成员
  // 条目保留归未分组——DeleteGroupOutcome.entries 语义）。重命名暂归桌面。
  const GROUP_COLORS = ['sky', 'blue', 'indigo', 'violet', 'fuchsia', 'rose',
    'orange', 'amber', 'lime', 'emerald', 'teal', 'cyan'] as const
  const [createOpen, setCreateOpen] = useState(false)
  const [newName, setNewName] = useState('')
  const [newColor, setNewColor] = useState<string>('sky')
  const [createPending, setCreatePending] = useState(false)
  const submitCreate = async () => {
    if (readonly || !newName.trim() || createPending) return
    setCreatePending(true)
    try {
      if (!canWrite()) return
      await watchApi.createGroup(newName.trim(), newColor)
      await queryClient.invalidateQueries({ queryKey: watchQK.groups })
      Toast.show({ content: `分组「${newName.trim()}」已创建` })
      setCreateOpen(false)
      setNewName('')
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '创建失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setCreatePending(false)
    }
  }
  const onDeleteGroup = async (g: WatchlistGroup) => {
    if (readonly) return
    const ok = await Dialog.confirm({ content: `删除分组「${g.name}」？成员条目将保留并归入未分组。` })
    if (!ok) return
    try {
      if (!canWrite()) return
      await watchApi.deleteGroup(g.id)
      await queryClient.invalidateQueries({ queryKey: watchQK.all })
      Toast.show({ content: '分组已删除' })
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '删除失败，请稍后重试',
        position: 'top',
      })
    }
  }

  // 标记持仓 toggle（布尔条目标记；「持仓」分区随之增减）
  const [flagPending, setFlagPending] = useState(false)
  const onTogglePosition = async (e: WatchlistEntry) => {
    if (readonly || flagPending) return
    setFlagPending(true)
    try {
      if (!canWrite()) return
      await watchApi.setPosition(e.symbol, !e.position_flag)
      await queryClient.invalidateQueries({ queryKey: watchQK.all })
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '操作失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setFlagPending(false)
    }
  }

  // 搜索添加：输入防抖 300ms → instruments/search 本地目录
  const [q, setQ] = useState('')
  const [debounced, setDebounced] = useState('')
  useEffect(() => {
    const t = setTimeout(() => setDebounced(q.trim()), 300)
    return () => clearTimeout(t)
  }, [q])
  const searchQ = useQuery({
    queryKey: ['instruments', 'search', entriesQ.server, debounced],
    queryFn: () => klineApi.searchInstruments(debounced, 10),
    enabled: !readonly && debounced.length > 0,
  })
  const [adding, setAdding] = useState<string | null>(null)
  const onAdd = async (symbol: string) => {
    if (readonly || adding != null) return
    setAdding(symbol)
    try {
      if (!canWrite()) return
      await watchApi.add(symbol)
      await queryClient.invalidateQueries({ queryKey: watchQK.all })
      Toast.show({ content: `已加入自选：${symbol}` })
    } catch (e) {
      Toast.show({ content: e instanceof ApiError ? e.message : '添加失败，请稍后重试', position: 'top' })
    } finally {
      setAdding(null)
    }
  }

  const loading = entriesQ.isPending && groupsQ.isPending
  const listErr = entriesQ.isError || groupsQ.isError

  return (
    <div className="flex flex-col gap-3">
      {!loading && snapshotOnly && (
        <div className="rounded-lg border border-amber-700/40 bg-amber-950/30 px-3 py-2 text-[11px] text-amber-300">
          离线只读快照 · {snapshotTimes.map(([label, value]) => `${label}：${cachedAtLabel(value?.savedAt) ?? '无缓存'}`).join(' · ')} · 行情非实时，写操作已禁用
        </div>
      )}
      {/* 搜索添加 */}
      <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
        <div className="flex items-center gap-2 rounded-lg bg-slate-800/60 px-2.5">
          <Search size={15} className="shrink-0 text-slate-500" />
          <input
            value={q}
            disabled={readonly}
            onChange={e => setQ(e.target.value)}
            placeholder="代码 / 名称搜索后添加"
            className="w-full bg-transparent py-2 text-sm text-slate-100 outline-none placeholder:text-slate-600"
          />
          {q.length > 0 && (
            <button type="button" aria-label="清空搜索" onClick={() => setQ('')} className="text-slate-500">
              <X size={15} />
            </button>
          )}
        </div>
        <button
          type="button"
          disabled={readonly}
          onClick={() => setImportOpen(true)}
          className="mt-2 w-full rounded-lg border border-dashed border-slate-700 py-2 text-xs text-slate-400 active:bg-slate-800/60"
        >
          批量导入（粘贴代码，任意分隔符）
        </button>
        <button
          type="button"
          disabled={readonly}
          onClick={() => setCreateOpen(true)}
          className="mt-2 w-full rounded-lg border border-dashed border-slate-700 py-2 text-xs text-slate-400 active:bg-slate-800/60"
        >
          新建分组
        </button>
        {debounced.length > 0 && (
          <div className="mt-2">
            {searchQ.isPending && (
              <div className="py-3 text-center">
                <SpinLoading color="primary" />
              </div>
            )}
            {searchQ.isError && (
              <p className="py-2 text-center text-xs text-red-400">
                {searchQ.error?.message ?? '搜索失败'}
              </p>
            )}
            {!searchQ.isPending && (searchQ.data?.results ?? []).length === 0 && (
              <p className="py-2 text-center text-xs text-slate-500">无匹配标的（本地目录）</p>
            )}
            {(searchQ.data?.results ?? []).map(r => {
              const added = inList.has(r.symbol)
              return (
                <div key={r.symbol} className="flex items-center gap-2 rounded-lg px-1.5 py-2">
                  <div className="min-w-0 flex-1">
                    <div className="truncate text-sm text-slate-100">{r.name}</div>
                    <div className="font-mono text-xs text-slate-500">
                      {r.symbol}
                      {r.code !== r.symbol ? ` · ${r.code}` : ''}
                    </div>
                  </div>
                  {added ? (
                    <span className="shrink-0 text-xs text-slate-600">已在自选</span>
                  ) : (
                    <button
                      type="button"
                      aria-label={`添加 ${r.symbol}`}
                      disabled={readonly || adding != null}
                      onClick={() => void onAdd(r.symbol)}
                      className="shrink-0 rounded-lg border border-slate-700 p-1.5 text-sky-300 active:bg-slate-800 disabled:opacity-50"
                    >
                      {adding === r.symbol ? <SpinLoading color="primary" /> : <Plus size={15} />}
                    </button>
                  )}
                </div>
              )
            })}
          </div>
        )}
      </div>

      {/* 扩展列投影（M145）：折叠选择器 + 取数失败提示（未知 spec 400 不阻断主列表） */}
      <div className="space-y-1">
        <ExtColumnsPicker
          value={extColumns}
          onChange={setExtColumns}
          hint="自选行将附该标的的扩展数据（如概念归属/资金流）。按行情截面日取分区，缺数据不显示。"
        />
        {extKeys.length > 0 && enrichedQ.isError && (
          <p className="px-1 text-[10px] text-amber-400/90">
            扩展列取数失败：{enrichedQ.error?.message ?? '未知错误'}
          </p>
        )}
      </div>

      {/* 分组列表 */}
      {loading ? (
        <div className="flex justify-center py-16">
          <SpinLoading color="primary" />
        </div>
      ) : listErr ? (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-8 text-center text-sm text-red-400">
          {(entriesQ.error ?? groupsQ.error ?? quotesQ.error)?.message ?? '自选加载失败'}
        </div>
      ) : entries.length === 0 ? (
        <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-8 text-center text-sm text-slate-500">
          自选为空，搜索代码 / 名称添加第一只标的
        </div>
      ) : (
        sections.map(sec => {
          const open = !collapsed.has(sec.key)
          return (
            <div key={sec.key} className="rounded-xl border border-slate-800 bg-slate-900/60">
              <button
                type="button"
                onClick={() => toggle(sec.key)}
                className="flex w-full items-center gap-2 px-3.5 py-2.5 text-left"
              >
                <span
                  className={`inline-block size-2 shrink-0 rounded-full ${
                    sec.color != null ? (GROUP_DOT[sec.color] ?? 'bg-slate-600') : 'bg-slate-600'
                  }`}
                />
                <span className="text-sm font-medium text-slate-100">{sec.name}</span>
                <span className="font-mono text-xs text-slate-500">{sec.entries.length}</span>
                {/* 分组均涨幅（参考「行情小助手」groups avgChange；日线口径） */}
                {(() => {
                  const g = (groupsQ.data?.value.groups ?? []).find(
                    x => String(x.id) === sec.key,
                  )
                  if (g?.avg_change_pct == null) return null
                  return (
                    <span
                      className={`rounded px-1.5 py-px font-mono text-[10px] ${
                        g.avg_change_pct > 0
                          ? 'bg-red-500/15 text-red-400'
                          : g.avg_change_pct < 0
                            ? 'bg-emerald-500/15 text-emerald-400'
                            : 'bg-slate-800 text-slate-400'
                      }`}
                    >
                      均 {fmtPct(g.avg_change_pct)}
                    </span>
                  )
                })()}
                <span className="ml-auto text-slate-500">
                  {open ? <ChevronDown size={16} /> : <ChevronRight size={16} />}
                </span>
              </button>
              {open && sec.key !== UNGROUPED_KEY && sec.key !== POSITION_KEY && (
                <div className="border-t border-slate-800/80 px-3 py-2">
                  <button
                    type="button"
                    disabled={readonly}
                    onClick={() => {
                      const g = (groupsQ.data?.value.groups ?? []).find(x => String(x.id) === sec.key)
                      if (g) void onDeleteGroup(g)
                    }}
                    className="text-[11px] text-rose-400/80 active:text-rose-400"
                  >
                    删除此分组（成员归未分组）
                  </button>
                </div>
              )}
              {open && (
                <div className="flex flex-col gap-1 border-t border-slate-800/80 p-2">
                  {sec.entries.length === 0 ? (
                    <p className="py-2 text-center text-xs text-slate-600">该分组暂无标的</p>
                  ) : (
                    sec.entries.map(e => {
                      const quote = quoteBy.get(e.symbol)
                      const chg = quotePct(quote)
                      const fresh = freshnessBadge(quote?.quote_freshness)
                      return (
                        <div
                          key={e.symbol}
                          className="rounded-lg px-2 py-2 active:bg-slate-800/50"
                        >
                          <div className="flex items-center gap-2">
                            <div className="min-w-0 flex-1">
                              <div className="truncate text-sm text-slate-100">
                                {quote?.name ?? '—'}
                              </div>
                              <div className="flex items-center gap-1">
                              <span className="font-mono text-xs text-slate-500">{e.symbol}</span>
                              {fresh && (
                                <span
                                  title={fresh.title}
                                  className={`rounded px-1 py-px text-[9px] ${
                                    fresh.tone === 'warn'
                                      ? 'bg-amber-500/15 text-amber-400'
                                      : 'bg-slate-800 text-slate-400'
                                  }`}
                                >
                                  {fresh.label}
                                </span>
                              )}
                            </div>
                            </div>
                            <div className="shrink-0 text-right">
                              <div className={`font-mono text-sm tabular-nums ${pctTone(chg)}`}>
                                {fmtPrice(quote?.price)}
                              </div>
                              <div className={`font-mono text-xs tabular-nums ${pctTone(chg)}`}>
                                {fmtPct(chg)}
                              </div>
                            </div>
                            <button
                              type="button"
                              aria-label={e.position_flag ? `取消持仓 ${e.symbol}` : `标记持仓 ${e.symbol}`}
                              disabled={readonly || flagPending}
                              onClick={() => void onTogglePosition(e)}
                              className={`shrink-0 rounded-lg p-1.5 active:bg-slate-800 disabled:opacity-50 ${
                                e.position_flag ? 'text-amber-400' : 'text-slate-500'
                              }`}
                            >
                              <Flag size={15} fill={e.position_flag ? 'currentColor' : 'none'} />
                            </button>
                            <button
                              type="button"
                              aria-label={`分组 ${e.symbol}`}
                              disabled={readonly}
                              onClick={() => openGroupSheet(e)}
                              className="shrink-0 rounded-lg p-1.5 text-slate-500 active:bg-slate-800"
                            >
                              <Folder size={15} />
                            </button>
                            <Link
                              to={`/stock-detail?symbol=${encodeURIComponent(e.symbol)}`}
                              className="shrink-0 rounded-lg px-1 py-1.5 text-[10px] text-sky-400"
                            >
                              详情
                            </Link>
                            <button
                              type="button"
                              aria-label={`移除 ${e.symbol}`}
                              disabled={readonly || removing}
                              onClick={() => void onRemove(e.symbol)}
                              className="shrink-0 rounded-lg p-1.5 text-slate-500 active:bg-slate-800 disabled:opacity-50"
                            >
                              <X size={15} />
                            </button>
                          </div>
                          {!readonly && extKeys.length > 0 && <ExtChips items={extBySymbol.get(e.symbol) ?? []} />}
                        </div>
                      )
                    })
                  )}
                </div>
              )}
            </div>
          )
        })
      )}
      <ActionSheet
        visible={!readonly && groupSheet != null}
        actions={[
          ...(groupsQ.data?.value.groups ?? []).map(g => ({
            key: g.id,
            text: `${g.name}（${(groupSheet?.entry.group_ids ?? []).includes(g.id) ? '已归属' : '加入'}）`,
            onClick: () => void onAssignGroup(g),
          })),
          {
            key: '__ungroup',
            text: '移出到未分组',
            danger: true,
            onClick: () => void onAssignGroup(null),
          },
        ]}
        onClose={() => setGroupSheet(null)}
        extra={groupSheet ? `将 ${groupSheet.entry.symbol} 加入分组` : ''}
      />

      {/* 批量导入（粘贴代码） */}
      <Popup
        visible={!readonly && importOpen}
        onMaskClick={() => !importPending && setImportOpen(false)}
        bodyStyle={{ background: '#0f172a', borderTopLeftRadius: 12, borderTopRightRadius: 12, padding: 16 }}
      >
        <div className="space-y-3 text-xs text-slate-300">
          <h2 className="text-sm font-semibold text-slate-100">批量导入自选</h2>
          <p className="text-[11px] text-slate-500">粘贴股票代码（空白 / 逗号 / 分号 / 顿号 / 竖线分隔均可），本地目录匹配后批量入库。</p>
          <TextArea
            value={importText}
            onChange={setImportText}
            placeholder={'600519.SH, 000001.SH / 300750.SZ｜601318.SH'}
            rows={4}
            className="rounded-lg border border-slate-800 bg-slate-900/70 text-[13px] text-slate-100"
          />
          <div className="flex gap-2">
            <Button block color="primary" loading={importPending} disabled={readonly} onClick={() => void submitImport()}>
              导入
            </Button>
            <Button block fill="outline" color="default" disabled={importPending} onClick={() => setImportOpen(false)}>
              取消
            </Button>
          </div>
        </div>
      </Popup>

      {/* 新建分组 */}
      <Popup
        visible={!readonly && createOpen}
        onMaskClick={() => !createPending && setCreateOpen(false)}
        bodyStyle={{
          background: '#0f172a',
          borderTopLeftRadius: 12,
          borderTopRightRadius: 12,
          padding: 16,
          maxHeight: '80vh',
          overflowY: 'auto',
        }}
      >
        <div className="space-y-3 text-xs text-slate-300">
          <h2 className="text-sm font-semibold text-slate-100">新建分组</h2>
          <input
            value={newName}
            onChange={e => setNewName(e.target.value)}
            placeholder="分组名称"
            maxLength={20}
            className="w-full rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2 text-sm text-slate-100 outline-none focus:border-sky-500/60"
          />
          <div className="flex flex-wrap gap-2">
            {GROUP_COLORS.map(c => (
              <button
                key={c}
                type="button"
                aria-label={`颜色 ${c}`}
                onClick={() => setNewColor(c)}
                className={`h-6 w-6 rounded-full border-2 ${
                  newColor === c ? 'border-slate-100' : 'border-transparent'
                }`}
                style={{ backgroundColor: GROUP_COLOR_BG[c] }}
              />
            ))}
          </div>
          <div className="flex gap-2">
            <Button block color="primary" loading={createPending} disabled={readonly} onClick={() => void submitCreate()}>
              创建
            </Button>
            <Button block fill="outline" color="default" disabled={createPending} onClick={() => setCreateOpen(false)}>
              取消
            </Button>
          </div>
        </div>
      </Popup>
    </div>
  )
}
