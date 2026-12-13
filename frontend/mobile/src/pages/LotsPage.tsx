import { useMemo, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Pencil, Trash2 } from 'lucide-react'
import { Button, Dialog, Popup, SpinLoading, Toast } from 'antd-mobile'
import { ApiError } from '../api/client'
import { lotApi } from '../api/lot'
import type { Lot } from '../api/lot'
import { klineApi } from '../api/watch'
import { fmtPct, fmtPrice, pctTone } from '../lib/format'
import { parseLeadDays } from '../lib/lotsDraft'

// 持仓台账页（mobile-lots 票）：桌面「持仓提醒」（custom/lots）的移动形态。
// 批次登记语义全复用 LotTspController：qty/成本价必须正数、止盈/止损 % 可 0
// （不设）、提醒日可空（空 = 无日期规则）；引擎每轮从 lots 现读派生虚拟规则
// （target/stop 价格规则 + remind/lead 日期规则），移动增删改即时生效。
// 现价 = kline 日K 最近收盘（桌面 CostPnL 同口径：纯价格比例无数量参与），
// 名称走 instruments 目录面；盈亏色 A 股语义（红涨绿跌，lib/format 同口径）。
// 表单用原生 date/number input（antd-mobile DatePicker 依赖重，移动轻表单）。

function remainingDays(remind?: string | null): number | null {
  if (!remind) return null
  const ms = new Date(`${remind}T00:00:00`).getTime()
  if (Number.isNaN(ms)) return null
  const today = new Date()
  today.setHours(0, 0, 0, 0)
  return Math.floor((ms - today.getTime()) / 86400000)
}

function RemindBadge({ remind }: { remind?: string | null }) {
  const n = remainingDays(remind)
  if (n == null) return null
  return n < 0 ? (
    <span className="shrink-0 rounded border border-amber-500/40 bg-amber-500/15 px-1.5 py-0.5 text-[10px] text-amber-400">
      已超期{-n}天
    </span>
  ) : (
    <span className="shrink-0 rounded border border-slate-700 bg-slate-800/60 px-1.5 py-0.5 text-[10px] text-slate-400">
      {n}天后提醒
    </span>
  )
}

function CostPnL({ close, cost }: { close?: number | null; cost: number }) {
  if (close == null || !(cost > 0)) {
    return <span className="font-mono text-[13px] text-slate-500">—</span>
  }
  const pnl = ((close - cost) / cost) * 100
  return (
    <span className={`font-mono text-[13px] ${pctTone(pnl)}`}>
      {fmtPct(pnl)}
      <span className="ml-1 text-[10px] text-slate-500">现 {fmtPrice(close)}</span>
    </span>
  )
}

interface Draft {
  id: string
  symbol: string
  qty: string
  cost_price: string
  buy_date: string
  target_pct: string
  stop_pct: string
  remind_date: string
  lead_days: string
}

const emptyDraft = (): Draft => ({
  id: '',
  symbol: '',
  qty: '',
  cost_price: '',
  buy_date: '',
  target_pct: '',
  stop_pct: '',
  remind_date: '',
  lead_days: '1',
})

const draftOf = (l: Lot): Draft => ({
  id: String(l.id ?? ''),
  symbol: l.symbol,
  qty: String(l.qty ?? ''),
  cost_price: String(l.cost_price ?? ''),
  buy_date: l.buy_date ?? '',
  target_pct: String(l.target_pct ?? ''),
  stop_pct: String(l.stop_pct ?? ''),
  remind_date: l.remind_date ?? '',
  lead_days: String(l.lead_days ?? 1),
})

export default function LotsPage() {
  const qc = useQueryClient()
  const [editOpen, setEditOpen] = useState(false)
  const [draft, setDraft] = useState<Draft>(emptyDraft)
  const [pending, setPending] = useState(false)

  const lotsQ = useQuery({ queryKey: ['lots'], queryFn: lotApi.list })
  const lots = lotsQ.data?.lots ?? []
  const symbols = useMemo(() => Array.from(new Set(lots.map(l => l.symbol))), [lots])

  // 名称 + 最近收盘（instruments 目录面 + 日K 最近收盘；批次 ≤50，并发可控）
  const facesQ = useQuery({
    queryKey: ['lots-faces', symbols],
    enabled: symbols.length > 0,
    queryFn: async () => {
      const [names, closes] = await Promise.all([
        klineApi.names(symbols).then(r => r.names).catch(() => ({}) as Record<string, string>),
        Promise.all(
          symbols.map(async (s): Promise<[string, number | null]> => {
            try {
              const rows = (await klineApi.daily(s, 2)).rows
              return [s, rows.length > 0 ? rows[rows.length - 1].close : null]
            } catch {
              return [s, null] // 读失败如实「—」（ADR-0003 不补零）
            }
          }),
        ),
      ])
      return { names, closeBy: Object.fromEntries(closes) as Record<string, number | null> }
    },
  })

  const invalidate = () => void qc.invalidateQueries({ queryKey: ['lots'] })

  const submit = async () => {
    if (pending) return
    const qty = Number(draft.qty)
    const cost = Number(draft.cost_price)
    const leadDays = parseLeadDays(draft.lead_days)
    if (!draft.symbol.trim() || !(qty > 0) || !(cost > 0)) {
      Toast.show({ content: '代码、数量、成本价为必填（数量/成本须正数）', position: 'top' })
      return
    }
    if (leadDays === null) {
      Toast.show({ content: '提前提醒天数须为 0 或正整数', position: 'top' })
      return
    }
    setPending(true)
    try {
      await lotApi.save({
        ...(draft.id ? { id: draft.id } : {}),
        symbol: draft.symbol.trim(),
        qty,
        cost_price: cost,
        buy_date: draft.buy_date || null,
        target_pct: Number(draft.target_pct) || 0,
        stop_pct: Number(draft.stop_pct) || 0,
        remind_date: draft.remind_date || null,
        lead_days: leadDays,
      })
      Toast.show({ content: draft.id ? '批次已更新' : '批次已登记' })
      setEditOpen(false)
      invalidate()
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '保存失败，请稍后重试',
        position: 'top',
      })
    } finally {
      setPending(false)
    }
  }

  const onDelete = async (l: Lot) => {
    const ok = await Dialog.confirm({ content: `删除批次「${l.symbol} ${l.qty}股」？` })
    if (!ok) return
    try {
      await lotApi.remove(l.id)
      Toast.show({ content: '批次已删除' })
      invalidate()
    } catch (err) {
      Toast.show({
        content: err instanceof ApiError ? err.message : '删除失败，请稍后重试',
        position: 'top',
      })
    }
  }

  const inputCls =
    'w-full rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2 text-sm text-slate-100 outline-none focus:border-sky-500/60'

  return (
    <div className="min-h-[70vh]">
      <button
        type="button"
        onClick={() => {
          setDraft(emptyDraft())
          setEditOpen(true)
        }}
        className="mb-3 w-full rounded-lg border border-dashed border-slate-700 py-2 text-xs text-slate-400 active:bg-slate-800/60"
      >
        登记持仓批次（数量 / 成本 / 止盈止损 / 提醒日）
      </button>

      {lotsQ.isPending && (
        <div className="grid place-items-center py-16">
          <SpinLoading color="primary" />
        </div>
      )}
      {lotsQ.isError && (
        <p className="rounded-xl border border-rose-500/30 bg-rose-500/10 p-3 text-xs text-rose-400">
          {lotsQ.error?.message ?? '加载失败'}
        </p>
      )}
      {lotsQ.isSuccess && lots.length === 0 && (
        <p className="rounded-xl border border-slate-800 bg-slate-900/60 p-4 text-center text-xs text-slate-500">
          暂无持仓批次 · 点上方按钮登记第一笔
        </p>
      )}

      <ul className="space-y-2">
        {lots.map(l => {
          const close = facesQ.data?.closeBy[l.symbol] ?? null
          const name = facesQ.data?.names[l.symbol]
          return (
            <li key={l.id} className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
              <div className="flex items-center justify-between">
                <div className="min-w-0">
                  <p className="truncate text-sm font-medium text-slate-100">
                    {l.symbol}
                    {name ? <span className="ml-1.5 text-xs font-normal text-slate-400">{name}</span> : null}
                  </p>
                  <p className="mt-0.5 text-[11px] text-slate-500">
                    {l.qty}股 · 成本 {fmtPrice(l.cost_price)}
                    {l.buy_date ? ` · 买于 ${l.buy_date}` : ''}
                  </p>
                </div>
                <CostPnL close={close} cost={l.cost_price} />
              </div>
              <div className="mt-2 flex flex-wrap items-center gap-1.5">
                {(l.target_pct > 0 || l.stop_pct > 0) && (
                  <>
                    {l.target_pct > 0 && (
                      <span className="rounded border border-red-500/30 bg-red-500/10 px-1.5 py-0.5 text-[10px] text-red-400">
                        止盈 +{l.target_pct}%
                      </span>
                    )}
                    {l.stop_pct > 0 && (
                      <span className="rounded border border-emerald-500/30 bg-emerald-500/10 px-1.5 py-0.5 text-[10px] text-emerald-400">
                        止损 -{l.stop_pct}%
                      </span>
                    )}
                  </>
                )}
                {l.target_pct === 0 && l.stop_pct === 0 && (
                  <span className="rounded border border-slate-700 bg-slate-800/60 px-1.5 py-0.5 text-[10px] text-slate-500">
                    未设止盈止损
                  </span>
                )}
                <RemindBadge remind={l.remind_date} />
                <span className="ml-auto flex gap-3">
                  <button
                    type="button"
                    aria-label={`编辑 ${l.symbol}`}
                    onClick={() => {
                      setDraft(draftOf(l))
                      setEditOpen(true)
                    }}
                    className="text-slate-400 active:text-sky-400"
                  >
                    <Pencil size={14} />
                  </button>
                  <button
                    type="button"
                    aria-label={`删除 ${l.symbol}`}
                    onClick={() => void onDelete(l)}
                    className="text-slate-400 active:text-rose-400"
                  >
                    <Trash2 size={14} />
                  </button>
                </span>
              </div>
            </li>
          )
        })}
      </ul>

      <Popup
        visible={editOpen}
        onMaskClick={() => !pending && setEditOpen(false)}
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
          <h2 className="text-sm font-semibold text-slate-100">
            {draft.id ? '编辑批次' : '登记持仓批次'}
          </h2>
          <input
            value={draft.symbol}
            onChange={e => setDraft(d => ({ ...d, symbol: e.target.value }))}
            placeholder="股票代码（如 600519 或 600519.SH）"
            inputMode="text"
            className={inputCls}
          />
          <div className="grid grid-cols-2 gap-2">
            <input
              value={draft.qty}
              onChange={e => setDraft(d => ({ ...d, qty: e.target.value }))}
              placeholder="数量（股）*"
              inputMode="decimal"
              className={inputCls}
            />
            <input
              value={draft.cost_price}
              onChange={e => setDraft(d => ({ ...d, cost_price: e.target.value }))}
              placeholder="成本价 *"
              inputMode="decimal"
              className={inputCls}
            />
            <input
              value={draft.target_pct}
              onChange={e => setDraft(d => ({ ...d, target_pct: e.target.value }))}
              placeholder="止盈%（0 不设）"
              inputMode="decimal"
              className={inputCls}
            />
            <input
              value={draft.stop_pct}
              onChange={e => setDraft(d => ({ ...d, stop_pct: e.target.value }))}
              placeholder="止损%（0 不设）"
              inputMode="decimal"
              className={inputCls}
            />
          </div>
          <div className="grid grid-cols-2 gap-2">
            <label className="block">
              <span className="mb-1 block text-[11px] text-slate-500">买入日（可空）</span>
              <input
                type="date"
                value={draft.buy_date}
                onChange={e => setDraft(d => ({ ...d, buy_date: e.target.value }))}
                className={inputCls}
              />
            </label>
            <label className="block">
              <span className="mb-1 block text-[11px] text-slate-500">提醒日（可空）</span>
              <input
                type="date"
                value={draft.remind_date}
                onChange={e => setDraft(d => ({ ...d, remind_date: e.target.value }))}
                className={inputCls}
              />
            </label>
          </div>
          <input
            value={draft.lead_days}
            onChange={e => setDraft(d => ({ ...d, lead_days: e.target.value }))}
            placeholder="提前提醒天数（默认 1）"
            inputMode="numeric"
            className={inputCls}
          />
          <p className="text-[11px] leading-relaxed text-slate-500">
            止盈止损按收盘价触发提醒；提醒日到点（含提前天数）触发日期提醒——规则由引擎每轮现读批次派生，登记后即时生效。
          </p>
          <div className="flex gap-2">
            <Button block color="primary" loading={pending} onClick={() => void submit()}>
              保存
            </Button>
            <Button block fill="outline" color="default" disabled={pending} onClick={() => setEditOpen(false)}>
              取消
            </Button>
          </div>
        </div>
      </Popup>
    </div>
  )
}
