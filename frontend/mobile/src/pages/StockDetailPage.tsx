import { useState } from 'react'
import { Link, useSearchParams } from 'react-router-dom'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { ChevronLeft, Loader2, RadioTower, Star, TriangleAlert } from 'lucide-react'
import { Button, Popup, SpinLoading, Toast } from 'antd-mobile'
import { ApiError, request } from '../api/client'
import { levelsApi } from '../api/levels'
import type { PriceLevel } from '../api/levels'
import { stockDetailApi, stockReportApi, financialReportApi, financialMetricsApi, financialIncomeApi, financialTablesApi, type StockReport, type FinancialReport, type StockDetail } from '../api/stockdetail'
import { ReportHistory } from '../components/ReportHistory'
import { decisionApi, type DecisionSignal } from '../api/decision'
import { AiAnalyzeCard } from '../components/AiAnalyzeCard'
import { watchApi, watchQK } from '../api/watch'
import { KlinePanel } from '../components/KlinePanel'
import { fmtPct, fmtPrice, pctTone } from '../lib/format'
import { fmtIndicatorValue, fmtSignedYi, latestQuarters, toYi } from '../lib/financialTrend'

// 股票详情页（stock-detail-groups 票，参考「行情小助手」/stock/detail 面）：
// GET /api/stock/detail 单请求聚合——快照卡（价/涨跌/量/额/换手/高低/开收）+
// 技术指标（MA5-60/量比/连板）+ 所属概念热度（fuyao THS 概念口径）；财务/资金
// 流向/机构持仓/资讯四区块按后端 available 分形：true 渲染真数据（M43 接通
// 资金流向/机构持仓/资讯——后端东财面早有真数据、此前前端只画降级卡把真值
// 静默丢弃），false 如实"暂未接通"卡（零编造）。成交量/额万手/亿元人性化。

function errText(e: unknown): string {
  if (e instanceof ApiError) return e.code ? `${e.message}（${e.code}）` : e.message
  return e instanceof Error ? e.message : String(e)
}

// ── M73 个股研报历史（投资科学「股票投研」页吸收件）/ M89 财务解读历史 ──
// 两处共用 components/ReportHistory 共享块（M89 从本页 M73 实现抽出，避免第三份
// 拷贝）。后端 store 按 kind 分文件、无 symbol 过滤参数 → 前端按 symbol 分桶。

/** STOCK kind 报告的历史块（symbol 分桶 + as_of 徽章）。 */
function StockReportHistory({
  symbol,
  saveContent,
  saveAsOf,
}: {
  symbol: string
  /** 生成完成的正文（null = 无可存状态，不渲染保存按钮） */
  saveContent: string | null
  saveAsOf: string | null
}) {
  return (
    <ReportHistory
      api={stockReportApi}
      queryKey={['stock-reports']}
      filter={r => (r as StockReport).symbol === symbol}
      saveContent={saveContent}
      savePayload={{ symbol, as_of: saveAsOf ?? undefined }}
      badgeOf={r => (r as StockReport).as_of ?? '历史'}
      emptyHint="该股还没有研报——生成后点「存为报告」"
      collapsedLabel="研报历史"
    />
  )
}

/** FINANCIAL kind 报告的历史块（M89：财务解读此前只有流式卡、无历史存档面）。 */
function FinancialReportHistory({
  symbol,
  name,
  saveContent,
  saveSummary,
}: {
  symbol: string
  name?: string
  saveContent: string | null
  saveSummary: string | null
}) {
  return (
    <ReportHistory
      api={financialReportApi}
      queryKey={['financial-reports']}
      filter={r => (r as FinancialReport).symbol === symbol}
      saveContent={saveContent}
      savePayload={{ symbol, name }}
      saveSummary={saveSummary}
      badgeOf={() => '财务'}
      emptyHint="该股还没有财务解读——生成后点「存为报告」"
      collapsedLabel="财务解读历史"
    />
  )
}

/** 手 → 万手 / 元 → 亿元 人性化（缺料 —）。 */
function fmtVolume(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${(v / 1e4).toLocaleString('zh-CN', { maximumFractionDigits: 1 })}万手`
}

function fmtAmountYi(v: number | null | undefined): string {
  if (v == null || !Number.isFinite(v)) return '—'
  return `${(v / 1e8).toLocaleString('zh-CN', { maximumFractionDigits: 2 })}亿`
}

function Grid({ items }: { items: [string, string, string?][] }) {
  return (
    <div className="grid grid-cols-3 gap-x-3 gap-y-1.5">
      {items.map(([label, value, tone]) => (
        <div key={label}>
          <div className="text-[10px] text-slate-500">{label}</div>
          <div className={`font-mono text-xs ${tone ?? 'text-slate-200'}`}>{value}</div>
        </div>
      ))}
    </div>
  )
}

function SectionCard({ title, children }: { title: string; children: React.ReactNode }) {
  return (
    <section className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
      <h2 className="mb-2 text-[13px] font-medium text-slate-300">{title}</h2>
      {children}
    </section>
  )
}

function Pending({ note }: { note: string }) {
  return (
    <div className="rounded-lg bg-slate-800/40 px-3 py-2 text-[11px] text-slate-500">
      {note}
    </div>
  )
}

/** 题材相位中文与配色（红涨绿跌口径；红=加速、橙=升温、绿=退潮） */
const PHASE_LABEL: Record<string, string> = {
  accelerating: '加速',
  warming: '升温',
  cooling: '退潮',
  unknown: '未知',
}
const PHASE_CLS: Record<string, string> = {
  accelerating: 'bg-red-500/15 text-red-400',
  warming: 'bg-orange-500/15 text-orange-400',
  cooling: 'bg-emerald-500/15 text-emerald-400',
}

// ===== 关键价位（mobile-levels 票）=====
// 桌面 custom/stock-analysis「个股分析」页 levels 面的移动形态（嵌入详情页，
// 同桌面 PriceAlertDialog 挂详情的惯例）：上方压力/下方支撑由近及远两组 +
// 枢轴 P 独立行 + 距现价百分比 + 类型徽章/强度。带状通道曲线（布林/Keltner/
// ATR 日序列）留桌面图表；组内空（如 gap=0）如实不渲染。红涨绿跌口径：
// 上方压力 rose、下方支撑 emerald（同快捷监控按钮）。
const LEVEL_TYPE_LABEL: Record<string, string> = {
  sr: '密集区', pivot: '枢轴', extreme: '前高前低', boll: '布林带',
  keltner_s: 'Kelt短', keltner_m: 'Kelt中', keltner_l: 'Kelt长',
  atr_stop: 'ATR', gap: '缺口', fib: '斐波那契', round: '整数关口',
}
const STRENGTH_LABEL: Record<string, string> = { strong: '强', medium: '中', weak: '弱' }
const SIDE_VALUE_CLS: Record<string, string> = {
  resistance: 'text-rose-300',
  support: 'text-emerald-300',
  neutral: 'text-slate-300',
}

function LevelRow({ lv, cur }: { lv: PriceLevel; cur: number | null }) {
  const dist = cur != null && cur !== 0 ? (((lv.value - cur) / cur) * 100).toFixed(1) : null
  return (
    <div className="flex items-center justify-between py-1">
      <div className="flex min-w-0 items-center gap-1.5">
        <span className="shrink-0 rounded bg-slate-800 px-1.5 py-0.5 text-[9px] leading-none text-slate-400">
          {LEVEL_TYPE_LABEL[lv.type] ?? lv.type}
        </span>
        <span className="truncate text-[11px] text-slate-400">{lv.label}</span>
        {lv.strength != null && (
          <span className="shrink-0 text-[9px] text-slate-600">{STRENGTH_LABEL[lv.strength] ?? ''}</span>
        )}
      </div>
      <div className="shrink-0 text-right">
        <span className={`font-mono text-[12px] ${SIDE_VALUE_CLS[lv.side] ?? 'text-slate-300'}`}>
          {fmtPrice(lv.value)}
        </span>
        {dist != null && (
          <span className={`ml-2 font-mono text-[10px] ${Number(dist) >= 0 ? 'text-rose-400/70' : 'text-emerald-400/70'}`}>
            {Number(dist) >= 0 ? '+' : ''}{dist}%
          </span>
        )}
      </div>
    </div>
  )
}

const SIDE_PREVIEW = 5

function LevelsSection({ symbol, quoteClose }: { symbol: string; quoteClose: number | null }) {
  const [expanded, setExpanded] = useState(false)
  const lvQ = useQuery({
    queryKey: ['stock-levels', symbol],
    queryFn: () => levelsApi.get(symbol),
    staleTime: 600_000,
  })
  const d = lvQ.data
  const cur = d?.close ?? quoteClose
  const flat: PriceLevel[] = d ? Object.values(d.levels).flat() : []
  const resistances = flat
    .filter(l => l.side === 'resistance')
    .sort((a, b) => a.value - b.value) // 由近及远（低→高）
  const supports = flat
    .filter(l => l.side === 'support')
    .sort((a, b) => b.value - a.value) // 由近及远（高→低）
  const neutrals = flat.filter(l => l.side === 'neutral')
  const asOf = d?.dates?.length ? d.dates[d.dates.length - 1] : null
  const show = (arr: PriceLevel[]) => (expanded ? arr : arr.slice(0, SIDE_PREVIEW))

  return (
    <SectionCard title={`关键价位 ${asOf ? `· 截至 ${asOf}` : ''}`}>
      {lvQ.isPending && <p className="py-1 text-[11px] text-slate-500">计算中…</p>}
      {lvQ.isError && (
        <p className="rounded-lg bg-slate-800/40 px-3 py-2 text-[11px] text-slate-500">
          关键价位加载失败：{errText(lvQ.error)}
        </p>
      )}
      {lvQ.isSuccess && flat.length === 0 && (
        <p className="rounded-lg bg-slate-800/40 px-3 py-2 text-[11px] text-slate-500">
          {d?.summary || '暂无数据'}（该标的尚未同步日 K，拉取后自动点亮）
        </p>
      )}
      {flat.length > 0 && (
        <>
          {neutrals.length > 0 && (
            <div className="mb-1.5 flex flex-wrap items-baseline gap-x-2 rounded-lg bg-slate-800/30 px-2 py-1">
              {neutrals.map(lv => (
                <span key={`${lv.type}-${lv.value}`} className="text-[11px] text-slate-400">
                  {lv.label} <span className="font-mono text-slate-200">{fmtPrice(lv.value)}</span>
                  {cur != null && cur !== 0 && (
                    <span className="ml-1 font-mono text-[10px] text-slate-500">
                      {lv.value >= cur ? '+' : ''}{(((lv.value - cur) / cur) * 100).toFixed(1)}%
                    </span>
                  )}
                </span>
              ))}
            </div>
          )}
          {resistances.length > 0 && (
            <div className="border-t border-slate-800/60 pt-1.5">
              <p className="mb-0.5 text-[10px] tracking-wider text-rose-400/80">上方压力 · 由近及远 {resistances.length} 条</p>
              {show(resistances).map(lv => <LevelRow key={`${lv.type}-${lv.value}`} lv={lv} cur={cur} />)}
            </div>
          )}
          {supports.length > 0 && (
            <div className="border-t border-slate-800/60 pt-1.5">
              <p className="mb-0.5 text-[10px] tracking-wider text-emerald-400/80">下方支撑 · 由近及远 {supports.length} 条</p>
              {show(supports).map(lv => <LevelRow key={`${lv.type}-${lv.value}`} lv={lv} cur={cur} />)}
            </div>
          )}
          {(resistances.length > SIDE_PREVIEW || supports.length > SIDE_PREVIEW) && (
            <button
              type="button"
              onClick={() => setExpanded(v => !v)}
              className="mt-1.5 w-full rounded-lg border border-slate-700 py-1 text-[10px] text-slate-500 active:bg-slate-800/60"
            >
              {expanded ? '收起' : `展开全部 ${resistances.length + supports.length + neutrals.length} 条`}
            </button>
          )}
          {d?.summary && (
            <details className="mt-1.5">
              <summary className="cursor-pointer text-[10px] text-slate-600">口径摘要</summary>
              <p className="mt-1 text-[10px] leading-relaxed text-slate-500">{d.summary}</p>
            </details>
          )}
        </>
      )}
    </SectionCard>
  )
}

function DetailBody({ d }: { d: StockDetail }) {
  const q = d.quote
  const ind = d.indicators
  const concepts = [...(d.concepts ?? [])].sort(
    (a, b) => (b.change_pct ?? -999) - (a.change_pct ?? -999),
  )
  return (
    <div className="space-y-3">
      {/* 快照卡 */}
      <section className="rounded-xl border border-slate-800 bg-slate-900/60 p-3">
        <div className="flex items-baseline justify-between">
          <div>
            <div className="text-sm font-medium text-slate-100">{d.name}</div>
            <div className="font-mono text-[10px] text-slate-500">{d.symbol}</div>
          </div>
          <div className="text-right">
            <div className={`font-mono text-2xl font-semibold ${pctTone(q?.change_pct)}`}>
              {fmtPrice(q?.close)}
            </div>
            <div className={`font-mono text-[11px] ${pctTone(q?.change_pct)}`}>
              {fmtPct(q?.change_pct)}
            </div>
          </div>
        </div>
        <div className="mt-2.5 border-t border-slate-800/60 pt-2.5">
          <Grid
            items={[
              ['今开', fmtPrice(q?.open)],
              ['最高', fmtPrice(q?.high)],
              ['最低', fmtPrice(q?.low)],
              ['成交量', fmtVolume(q?.volume)],
              ['成交额', fmtAmountYi(q?.amount)],
              ['换手率', q?.turnover_rate == null ? '—' : `${fmtPct(q.turnover_rate)}`],
              ['昨收', fmtPrice(q?.prev_close)],
              ['交易日期', q?.trade_date ?? '—', 'font-mono text-[10px] text-slate-400'],
            ]}
          />
        </div>
      </section>

      {/* K 线（日/60分/15分）——与详情同页（用户反馈 2026-09-13：合并去掉二层跳转） */}
      <SectionCard title="K 线">
        <KlinePanel symbol={d.symbol} />
      </SectionCard>

      {/* 技术指标 */}
      <SectionCard title="技术指标">
        <Grid
          items={[
            ['MA5', fmtPrice(ind?.ma5)],
            ['MA10', fmtPrice(ind?.ma10)],
            ['MA20', fmtPrice(ind?.ma20)],
            ['MA30', fmtPrice(ind?.ma30)],
            ['MA60', fmtPrice(ind?.ma60)],
            ['量比(5d)', fmtPrice(ind?.vol_ratio_5d)],
          ]}
        />
        <div className="mt-2 flex flex-wrap gap-1.5 text-[11px]">
          {(ind?.limit_up_streak ?? 0) > 0 && (
            <span className="rounded bg-red-500/15 px-1.5 py-0.5 text-red-400">
              连板 {ind?.limit_up_streak}
            </span>
          )}
          {(ind?.limit_down_streak ?? 0) > 0 && (
            <span className="rounded bg-emerald-500/15 px-1.5 py-0.5 text-emerald-400">
              连跌 {ind?.limit_down_streak}
            </span>
          )}
        </div>
      </SectionCard>

      {/* 关键价位（mobile-levels 票）：压力/支撑/枢轴/密集区，纯本地计算 */}
      <LevelsSection symbol={d.symbol} quoteClose={q?.close ?? null} />

      {/* AI 个股分析（M62）：/api/stock-analysis/analyze 流式卡——120 日关键价位
          + 摘要解读；未配 AI / 无日K = 后端 fail-closed 文案原样透出。
          M73 研报历史（投资科学「股票投研」页吸收件）：生成完可存（as_of/symbol/
          content——footer 拿得到卡内流状态），本 symbol 报告折叠列表（tap 展开
          全文 + 删除）；vendor reports 三端点移动形态，与 M64 复盘历史同构。 */}
      <SectionCard title="AI 个股分析">
        <AiAnalyzeCard
          path="/api/stock-analysis/analyze"
          body={{ symbol: d.symbol }}
          focusPlaceholder="可选：关注点（如 破位风险、加仓时机）"
          footer={(state) => (
            <StockReportHistory
              symbol={d.symbol}
              saveContent={state.content && !state.streaming && !state.err ? state.content : null}
              saveAsOf={state.meta?.as_of ?? null}
            />
          )}
        />
      </SectionCard>

      {/* 所属概念热度（含题材相位：≥3 加速 / >0 升温 / ≤0 退潮） */}
      <SectionCard
        title={
          d.market_position?.primary_theme
            ? `所属概念热度 · 主题材「${d.market_position.primary_theme.name}」${
                PHASE_LABEL[d.market_position.primary_theme.phase] ?? ''
              }`
            : '所属概念热度'
        }
      >
        {concepts.length === 0 ? (
          <p className="py-1 text-[11px] text-slate-500">无概念标签数据</p>
        ) : (
          <div className="space-y-1">
            {concepts.slice(0, 10).map(c => (
              <div key={c.name} className="flex items-center gap-2 text-xs">
                <span className="truncate text-slate-200">{c.name}</span>
                {c.phase != null && c.phase !== 'unknown' && (
                  <span className={`shrink-0 rounded px-1 py-px text-[9px] ${PHASE_CLS[c.phase] ?? ''}`}>
                    {PHASE_LABEL[c.phase] ?? c.phase}
                  </span>
                )}
                <span
                  className={`ml-auto shrink-0 font-mono ${pctTone(c.change_pct)}`}
                >
                  {fmtPct(c.change_pct)}
                </span>
              </div>
            ))}
          </div>
        )}
      </SectionCard>

      {/* [M21-P4] AI 决策信号（M18 四价触达评估面的移动呈现；死模块转活） */}
      <DecisionSignalsSection symbol={d.symbol} />

      {/* 估值（fuyao 估值快照五项；null/负数如实——亏损 PE 为负正常） */}
      {d.valuation?.available ? (
        <SectionCard title="估值">
          <Grid
            items={[
              ['PE(TTM)', fmtPrice(d.valuation.pe_ttm)],
              ['PE(MRQ)', fmtPrice(d.valuation.pe_mrq)],
              ['PB', fmtPrice(d.valuation.pb_mrq)],
              ['PS(TTM)', fmtPrice(d.valuation.ps_ttm)],
              ['PC(TTM)', fmtPrice(d.valuation.pcf_ttm)],
            ]}
          />
        </SectionCard>
      ) : null}

      {/* [M112] 财务摘要（/financials/metrics 恒单期一行；上游值为百分数数值） */}
      <FinancialSummarySection symbol={d.symbol} />

      {/* [M116] 财务趋势（利润表 8 期累计 → 单季还原；基期缺失不推算） */}
      <FinancialTrendSection symbol={d.symbol} />

      {/* [M117] 资产负债（时点余额） + 现金流（年初至今累计）——口径分别标注 */}
      <BalanceCashSection symbol={d.symbol} />

      {/* 分红送股（fuyao 复权因子事件流；除权日降序前 8 条） */}
      {d.dividends?.available ? (
        <SectionCard title="分红送股">
          {(d.dividends.events ?? []).length === 0 ? (
            <p className="py-1 text-[11px] text-slate-500">无分红送股记录</p>
          ) : (
            <div className="space-y-1">
              {(d.dividends.events ?? []).map((ev, i) => (
                <div
                  key={`${ev.ex_date ?? i}-${i}`}
                  className="flex items-center gap-2 text-xs"
                >
                  <span className="shrink-0 font-mono text-[11px] text-slate-500">
                    {ev.ex_date ?? '—'}
                  </span>
                  <span className="ml-auto flex shrink-0 gap-2 font-mono text-slate-300">
                    {ev.dividend_per_share != null && (
                      <span>派 {ev.dividend_per_share.toFixed(2)} 元</span>
                    )}
                    {ev.per_share_bonus != null && (
                      <span>送 {ev.per_share_bonus} 股</span>
                    )}
                  </span>
                </div>
              ))}
            </div>
          )}
        </SectionCard>
      ) : null}

      {/* 资金流向（东财 push2his；主力净额=超大单+大单，负=净流出） */}
      {d.fund_flow?.available ? (
        <SectionCard
          title={`资金流向 · ${d.fund_flow.trade_date ?? ''}`}
        >
          <div className="flex items-baseline justify-between">
            <span className="text-[11px] text-slate-500">主力净额</span>
            <span
              className={`font-mono text-lg font-semibold ${
                (d.fund_flow.main_net ?? 0) > 0
                  ? 'text-red-400'
                  : (d.fund_flow.main_net ?? 0) < 0
                    ? 'text-emerald-400'
                    : 'text-slate-300'
              }`}
            >
              {fmtAmountYi(d.fund_flow.main_net)}
            </span>
          </div>
          <div className="mt-1 grid grid-cols-2 gap-x-3 gap-y-0.5 text-[10px]">
            <div className="flex justify-between">
              <span className="text-slate-500">超大单</span>
              <span className="font-mono text-slate-300">{fmtAmountYi(d.fund_flow.super_large_net)}</span>
            </div>
            <div className="flex justify-between">
              <span className="text-slate-500">大单</span>
              <span className="font-mono text-slate-300">{fmtAmountYi(d.fund_flow.large_net)}</span>
            </div>
            <div className="flex justify-between">
              <span className="text-slate-500">中单</span>
              <span className="font-mono text-slate-300">{fmtAmountYi(d.fund_flow.medium_net)}</span>
            </div>
            <div className="flex justify-between">
              <span className="text-slate-500">小单</span>
              <span className="font-mono text-slate-300">{fmtAmountYi(d.fund_flow.small_net)}</span>
            </div>
          </div>
          <div className="mt-1 flex justify-between border-t border-slate-800/60 pt-1 text-[10px]">
            <span className="text-slate-500">5 日主力合计</span>
            <span className="font-mono text-slate-300">{fmtAmountYi(d.fund_flow.main_net_5d)}</span>
          </div>
        </SectionCard>
      ) : null}

      {/* 机构持仓（东财十大流通股东中的机构，最新报告期） */}
      {d.institution?.available ? (
        <SectionCard
          title={`机构持仓（${d.institution.report_date ?? ''} 报告期）`}
        >
          <div className="mb-1.5 flex justify-between text-[10px] text-slate-500">
            <span>机构 {d.institution.count ?? '—'} 家 · 合计占流通</span>
            <span className="font-mono text-slate-300">
              {d.institution.free_ratio_sum != null ? `${d.institution.free_ratio_sum.toFixed(2)}%` : '—'}
            </span>
          </div>
          <div className="space-y-0.5">
            {(d.institution.holders ?? []).slice(0, 8).map(h => (
              <div key={h.name} className="flex items-center gap-2 text-[11px]">
                <span className={`shrink-0 rounded px-1 text-[9px] ${
                  h.org_type === '基金' ? 'bg-sky-500/15 text-sky-400' : 'bg-slate-800 text-slate-400'
                }`}>
                  {h.org_type}
                </span>
                <span className="truncate text-slate-300">{h.name}</span>
                <span className="ml-auto shrink-0 font-mono text-slate-400">
                  {h.free_ratio_pct != null ? `${h.free_ratio_pct.toFixed(2)}%` : '—'}
                </span>
              </div>
            ))}
          </div>
        </SectionCard>
      ) : null}

      {/* 最新资讯（东财个股公告 top 8） */}
      {d.news?.available ? (
        <SectionCard title="最新资讯（公告）">
          <div className="space-y-1.5">
            {(d.news.items ?? []).map((n, i) => (
              <div key={`${n.art_code ?? i}`} className="text-[11px] leading-relaxed">
                <div className="text-slate-300">{n.title}</div>
                <div className="font-mono text-[9px] text-slate-600">{n.notice_date ?? ''}</div>
              </div>
            ))}
          </div>
        </SectionCard>
      ) : null}

      {/* 降级注记（数据源失败时如实标注，不补零） */}
      <SectionCard title="更多数据">
        <div className="space-y-3">
          {d.fund_flow?.available ? (
            <div>
              <div className="mb-1 text-[11px] font-medium text-slate-400">
                资金流向 <span className="font-normal text-slate-600">· {d.fund_flow.trade_date ?? '—'} · 近 {d.fund_flow.days ?? '—'} 日</span>
              </div>
              <Grid items={[
                ['主力净额', fmtAmountYi(d.fund_flow.main_net), pctTone(d.fund_flow.main_net)],
                ['5日主力', fmtAmountYi(d.fund_flow.main_net_5d), pctTone(d.fund_flow.main_net_5d)],
                ['净占比', d.fund_flow.main_net_ratio == null ? '—' : `${d.fund_flow.main_net_ratio.toFixed(2)}%`, pctTone(d.fund_flow.main_net_ratio)],
                ['超大单', fmtAmountYi(d.fund_flow.super_large_net), pctTone(d.fund_flow.super_large_net)],
                ['大单', fmtAmountYi(d.fund_flow.large_net), pctTone(d.fund_flow.large_net)],
                ['小单', fmtAmountYi(d.fund_flow.small_net), pctTone(d.fund_flow.small_net)],
              ]} />
            </div>
          ) : (
            <Pending note={`资金流向：${d.fund_flow?.note ?? '暂未接通'}`} />
          )}
          {d.institution?.available ? (
            <div>
              <div className="mb-1 text-[11px] font-medium text-slate-400">
                机构持仓 <span className="font-normal text-slate-600">· {d.institution.report_date ?? '—'} · {d.institution.count ?? 0} 家 · 合计 {d.institution.free_ratio_sum == null ? '—' : `${d.institution.free_ratio_sum.toFixed(2)}%`}</span>
              </div>
              <div className="space-y-1">
                {(d.institution.holders ?? []).slice(0, 8).map((h, i) => (
                  <div key={`${h.name}-${i}`} className="flex items-center gap-2 text-[11px]">
                    <span className="min-w-0 flex-1 truncate text-slate-300">{h.name}</span>
                    <span className="shrink-0 text-[10px] text-slate-600">{h.org_type || '—'}</span>
                    <span className="w-14 shrink-0 text-right font-mono text-slate-200">
                      {h.free_ratio_pct == null ? '—' : `${h.free_ratio_pct.toFixed(2)}%`}
                    </span>
                    <span className="w-14 shrink-0 text-right font-mono text-slate-500">
                      {h.hold_value == null ? '—' : fmtAmountYi(h.hold_value)}
                    </span>
                  </div>
                ))}
              </div>
            </div>
          ) : (
            <Pending note={`机构持仓：${d.institution?.note ?? '暂未接通'}`} />
          )}
          {d.news?.available ? (
            <div>
              <div className="mb-1 text-[11px] font-medium text-slate-400">最新公告</div>
              <div className="space-y-1">
                {(d.news.items ?? []).map((n, i) => (
                  <div key={`${n.art_code}-${i}`} className="flex items-start gap-2 text-[11px]">
                    <span className="shrink-0 font-mono text-[10px] text-slate-600">
                      {n.notice_date ?? '—'}
                    </span>
                    <span className="min-w-0 flex-1 text-slate-300">{n.title}</span>
                  </div>
                ))}
              </div>
            </div>
          ) : (
            <Pending note={`最新资讯：${d.news?.note ?? '暂未接通'}`} />
          )}
          {d.finance?.available ? (
            <div className="space-y-1.5">
              <div className="text-[10px] text-slate-500">
                报告期 {d.finance.report} · 定期披露口径 · 数值为上游原始口径（保留两位小数，未做单位换算）
              </div>
              {(d.finance.groups ?? []).map(g => (
                <div key={g.key}>
                  <div className="mt-1 text-[10px] text-slate-400">{g.label}</div>
                  <div className="grid grid-cols-2 gap-x-3 gap-y-0.5">
                    {g.items.slice(0, 5).map(i => (
                      <div key={i.label} className="flex justify-between gap-1 text-[10px]">
                        <span className="truncate text-slate-500">{i.label}</span>
                        {/* 上游 value 是字符串且小数位不定（1.95948900）——收敛两位，
                            单位不做换算（上游指标表无单位列，猜 % 即编造） */}
                        <span className="font-mono text-slate-300">{fmtIndicatorValue(i.value)}</span>
                      </div>
                    ))}
                  </div>
                </div>
              ))}
              {d.finance.income && (
                <div className="grid grid-cols-2 gap-x-3 gap-y-0.5 pt-1">
                  <div className="flex justify-between gap-1 text-[10px]">
                    <span className="text-slate-500">营业收入</span>
                    <span className="font-mono text-slate-300">
                      {fmtAmountYi(d.finance.income.operating_income)}
                    </span>
                  </div>
                  <div className="flex justify-between gap-1 text-[10px]">
                    <span className="text-slate-500">归母净利</span>
                    <span className="font-mono text-slate-300">
                      {fmtAmountYi(d.finance.income.parent_holder_net_profit)}
                    </span>
                  </div>
                  <div className="flex justify-between gap-1 text-[10px]">
                    <span className="text-slate-500">基本EPS</span>
                    <span className="font-mono text-slate-300">
                      {fmtPrice(d.finance.income.basic_eps)}
                    </span>
                  </div>
                </div>
              )}
              {/* AI 财务解读（M63）：仅本地财务数据在位时出现——不引导未同步用户
                  撞「暂无财务数据」空态（financials/analyze 不回源）。
                  M89：挂财务解读历史（FINANCIAL kind，与个股研报/复盘历史同构）。 */}
              <div className="border-t border-slate-800/60 pt-2">
                <AiAnalyzeCard
                  path="/api/financials/analyze"
                  body={{ symbol: d.symbol }}
                  focusPlaceholder="可选：关注点（如 盈利质量、现金流）"
                  footer={state => (
                    <FinancialReportHistory
                      symbol={d.symbol}
                      name={d.name}
                      saveContent={state.content && !state.streaming && !state.err ? state.content : null}
                      saveSummary={state.meta?.summary ?? null}
                    />
                  )}
                />
              </div>
            </div>
          ) : (
            <Pending note={`财务：${d.finance?.note ?? '暂未接通'}`} />
          )}
        </div>
      </SectionCard>
    </div>
  )
}

export default function StockDetailPage() {
  const [params] = useSearchParams()
  const symbol = params.get('symbol') ?? ''
  const detailQ = useQuery({
    queryKey: ['stock-detail', symbol],
    queryFn: () => stockDetailApi.detail(symbol),
    enabled: symbol !== '',
    refetchInterval: 60_000,
  })
  // 加入自选 toggle（mobile-detail-actions 票）：桌面详情弹窗 ★ 的移动形态——
  // 详情页头部直接可加/可移除，去掉「回自选再搜索」的绕路
  const queryClient = useQueryClient()
  const inListQ = useQuery({
    queryKey: [...watchQK.entries, symbol],
    queryFn: async () => {
      const body = await watchApi.list()
      return body.symbols.some(e => e.symbol === symbol)
    },
    enabled: symbol !== '',
  })
  const toggleMut = useMutation({
    mutationFn: async (remove: boolean) =>
      remove ? watchApi.remove(symbol) : watchApi.add(symbol),
    onSuccess: (_d, remove) => {
      void queryClient.invalidateQueries({ queryKey: watchQK.all })
      Toast.show({ content: remove ? '已移出自选' : '已加入自选', duration: 1500 })
    },
    onError: e => Toast.show({ content: e instanceof Error ? e.message : '操作失败', duration: 2000 }),
  })

  // 快捷价格监控（mobile-detail-actions 票）：桌面「加监控」打开完整编辑器，
  // 移动取最小可用——方向（涨过/跌破）+ 阈值价 → save 全量规则（price 型 /
  // scope=symbols / close 阈值 / cooldown 1h）。条件编辑仍归桌面；MONITOR-006
  // 白名单校验 fail-closed 由后端兜底。
  const [monOpen, setMonOpen] = useState(false)
  const [monDir, setMonDir] = useState<'up' | 'down'>('up')
  const [monPrice, setMonPrice] = useState('')
  const [monPending, setMonPending] = useState(false)
  const monName = (detailQ.data?.name ?? symbol)
  const submitMonitor = async () => {
    const value = Number(monPrice)
    if (!Number.isFinite(value) || value <= 0) {
      Toast.show({ content: '请输入有效的价格阈值', duration: 1800 })
      return
    }
    setMonPending(true)
    try {
      await request<{ ok: boolean }>('/monitor-rules', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          name: `${monName} ${monDir === 'up' ? '涨过' : '跌破'} ${value}`,
          type: 'price',
          scope: 'symbols',
          symbols: [symbol],
          direction: monDir,
          conditions: [{ field: 'close', op: monDir === 'up' ? '>' : '<', value }],
          severity: 'info',
          cooldown_seconds: 3600,
          enabled: true,
        }),
      })
      Toast.show({ content: '监控已创建 · 命中即推送提醒', duration: 2000 })
      setMonOpen(false)
    } catch (e) {
      Toast.show({ content: e instanceof Error ? e.message : '创建失败', duration: 2500 })
    } finally {
      setMonPending(false)
    }
  }

  return (
    <div className="space-y-3">
      <div className="flex items-center justify-between">
        <Link to="/watch" className="flex items-center gap-1 text-xs text-sky-400">
          <ChevronLeft className="h-4 w-4" /> 返回自选
        </Link>
        {symbol !== '' && (
          <>
          <button
            type="button"
            aria-label={inListQ.data ? `移出自选 ${symbol}` : `加入自选 ${symbol}`}
            disabled={toggleMut.isPending}
            onClick={() => toggleMut.mutate(inListQ.data === true)}
            className={`flex items-center gap-1 rounded-lg border px-2.5 py-1.5 text-xs active:bg-slate-800 disabled:opacity-50 ${
              inListQ.data
                ? 'border-amber-500/40 bg-amber-500/15 text-amber-300'
                : 'border-slate-700 bg-slate-900/70 text-slate-300'
            }`}
          >
            <Star size={14} fill={inListQ.data ? 'currentColor' : 'none'} />
            {inListQ.data ? '已加自选' : '加入自选'}
          </button>
          <button
            type="button"
            aria-label={`加监控 ${symbol}`}
            onClick={() => setMonOpen(true)}
            className="flex items-center gap-1 rounded-lg border border-amber-500/40 bg-amber-500/10 px-2.5 py-1.5 text-xs text-amber-300 active:bg-amber-500/20"
          >
            <RadioTower size={14} /> 加监控
          </button>
          </>
        )}
      </div>
      {!symbol ? (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
          <TriangleAlert className="mr-1 inline h-3.5 w-3.5" />
          缺少 symbol 参数
        </div>
      ) : detailQ.isPending ? (
        <div className="flex justify-center py-14">
          <SpinLoading color="default" />
        </div>
      ) : detailQ.isError ? (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
          <TriangleAlert className="mr-1 inline h-3.5 w-3.5" />
          加载失败：{errText(detailQ.error)}
          <button
            onClick={() => detailQ.refetch()}
            className="mt-2 flex items-center gap-1 text-sky-400"
          >
            <Loader2 className="h-3.5 w-3.5" /> 重试
          </button>
        </div>
      ) : !detailQ.data.available ? (
        <div className="rounded-xl border border-amber-500/30 bg-amber-500/10 p-3 text-xs text-amber-300">
          {detailQ.data.note ?? '暂无数据'}
        </div>
      ) : (
        <DetailBody d={detailQ.data} />
      )}

      {/* 快捷价格监控表单 */}
      <Popup
        visible={monOpen}
        onMaskClick={() => !monPending && setMonOpen(false)}
        bodyStyle={{ background: '#0f172a', borderTopLeftRadius: 12, borderTopRightRadius: 12, padding: 16 }}
      >
        <div className="space-y-3 text-xs text-slate-300">
          <h2 className="text-sm font-semibold text-slate-100">快捷价格监控 · {monName}</h2>
          <p className="text-[11px] text-slate-500">收盘价 {monDir === 'up' ? '涨过' : '跌破'}阈值即推送提醒（冷却 1 小时）。</p>
          <div className="flex gap-2">
            <button
              type="button"
              onClick={() => setMonDir('up')}
              className={`flex-1 rounded-lg border px-3 py-2 ${monDir === 'up' ? 'border-rose-500/50 bg-rose-500/15 text-rose-300' : 'border-slate-700 bg-slate-900/60 text-slate-400'}`}
            >
              涨过 ↑
            </button>
            <button
              type="button"
              onClick={() => setMonDir('down')}
              className={`flex-1 rounded-lg border px-3 py-2 ${monDir === 'down' ? 'border-emerald-500/50 bg-emerald-500/15 text-emerald-300' : 'border-slate-700 bg-slate-900/60 text-slate-400'}`}
            >
              跌破 ↓
            </button>
          </div>
          <input
            inputMode="decimal"
            value={monPrice}
            onChange={e => setMonPrice(e.target.value)}
            placeholder="价格阈值，如 1300"
            className="w-full rounded-lg border border-slate-800 bg-slate-900/70 px-3 py-2 font-mono text-sm text-slate-100 outline-none focus:border-sky-500/60"
          />
          <div className="flex gap-2">
            <Button block color="primary" loading={monPending} onClick={() => void submitMonitor()}>
              创建监控
            </Button>
            <Button block fill="outline" color="default" disabled={monPending} onClick={() => setMonOpen(false)}>
              取消
            </Button>
          </div>
        </div>
      </Popup>
    </div>
  )
}

// [M21-P4] AI 决策信号段（M18 四价触达评估面的移动呈现）：系统级信号按标的
// 过滤 + 全局四价触达统计一行。现部署个股 AI 报告上游稀疏 → signals 恒空，
// 空态如实（数据流一到自动激活）。统计纯呈现不回流（荐股红线，M18 同纪律）。
const ACTION_TONE: Record<string, string> = {
  buy: 'bg-red-500/15 text-red-400',
  sell: 'bg-emerald-500/15 text-emerald-400',
  watch: 'bg-slate-800 text-slate-400',
}

/** [M25-P3] 四价触达明细行：从最宽视野回退取第一个有 four_price 的块。 */
function TouchRow({ signal }: { signal: DecisionSignal }) {
  const block = [signal.eval_10d, signal.eval_5d, signal.eval_3d, signal.eval_1d]
    .map(e => e?.four_price)
    .find(Boolean)
  if (block == null) return null
  const TOUCH_LABEL: Record<string, string> = {
    stop_then_target: '止损先触',
    target_then_stop: '目标先触',
    same_day: '同日双触',
    stop: '仅触止损',
    target1: '仅触目标1',
    target2: '仅触目标2',
  }
  return (
    <div className="mt-1 flex flex-wrap gap-x-2 gap-y-0.5 text-[10px]">
      <span className={block.entry_touched ? 'text-sky-400' : 'text-slate-600'}>
        {block.entry_touched ? '介入价已触' : '介入价未触'}
      </span>
      {block.stop_hit && <span className="text-emerald-400">止损触 D{block.stop_day}</span>}
      {block.target1_hit && <span className="text-red-400">目标1 D{block.target1_day}</span>}
      {block.target2_hit && <span className="text-red-400">目标2 D{block.target2_day}</span>}
      {block.first_touch != null && (
        <span className="text-slate-500">· {TOUCH_LABEL[block.first_touch] ?? block.first_touch}</span>
      )}
    </div>
  )
}

// ── [M117] 资产负债 & 现金流 ──
// 两个口径必须分开写清：资产负债表是**时点余额**（期末），现金流量表是
// **年初至今累计**（与利润表同族）。混排成一条时间线会让读者以为可比。
// 大额单位亿元、两位小数；现金流带 +/− 符号但**不做好坏着色**——投资净额
// 为正可能只是收回投资，单看一个数没有方向，着色就是替用户下判断。
function BalanceCashSection({ symbol }: { symbol: string }) {
  const bsQ = useQuery({
    queryKey: ['financial-balance', symbol],
    queryFn: () => financialTablesApi.balanceSheet(symbol),
    staleTime: 10 * 60_000,
  })
  const cfQ = useQuery({
    queryKey: ['financial-cashflow', symbol],
    queryFn: () => financialTablesApi.cashFlow(symbol),
    staleTime: 10 * 60_000,
  })
  const bs = (bsQ.data?.data ?? [])[0]
  const cf = (cfQ.data?.data ?? [])[0]
  if (bsQ.isPending && cfQ.isPending) return null
  if (!bs && !cf) return null
  const yi = (v: number | string | null | undefined) => {
    const n = typeof v === 'string' ? Number(v) : v
    return n == null || !Number.isFinite(n) ? null : toYi(n)
  }
  const big = (v: number | string | null | undefined) => {
    const n = yi(v)
    return n == null ? '—' : `${n.toFixed(1)} 亿`
  }
  const signed = (v: number | string | null | undefined) => {
    const n = typeof v === 'string' ? Number(v) : v
    return n == null || !Number.isFinite(n) ? '—' : fmtSignedYi(n)
  }
  return (
    <>
      {bs && (
        <SectionCard title={`资产负债 · ${bs.period_end ?? '—'}（期末余额）`}>
          <Grid
            items={[
              ['总资产', big(bs.total_assets)],
              ['总负债', big(bs.total_liabilities)],
              ['所有者权益', big(bs.total_equity)],
              ['货币资金', big(bs.cash_and_equivalents)],
              ['应收账款', big(bs.accounts_receivable)],
              ['流动资产', big(bs.total_current_assets)],
            ]}
          />
          <p className="mt-1.5 text-[10px] text-slate-600">
            非流动资产 {big(bs.total_non_current_assets)} · 时点值（该期末余额），
            与利润表的累计口径不同，不可当作「本期流量」比较。
          </p>
        </SectionCard>
      )}
      {cf && (
        <SectionCard title={`现金流 · 截至 ${cf.period_end ?? '—'}（年初至今累计）`}>
          <Grid
            items={[
              ['经营净额', signed(cf.net_operating_cash_flow)],
              ['投资净额', signed(cf.net_investing_cash_flow)],
              ['筹资净额', signed(cf.net_financing_cash_flow)],
              ['现金净增加', signed(cf.net_cash_change)],
              // 资本开支是**支出**（pay_fixed_assets_etc_cash 本源为付出金额），
              // 加 "+" 会被读成流入 → 只给幅度不给符号
              ['资本开支', big(cf.capex)],
            ]}
          />
          <p className="mt-1.5 text-[10px] text-slate-600">
            累计口径（年初至今），非单季；正负号是现金流方向，不代表经营好坏。
          </p>
        </SectionCard>
      )}
    </>
  )
}

// ── [M116] 财务趋势：利润表最近 8 个单季（累计差分还原）──
// 只呈现单季营收/净利两条柱状；缺基期的期次显示「—」而不是 0（差分不成立
// 就不是 0 收入）。金额单位亿元（元/1e8 两位小数）；eps 不在此处重复
// （财务摘要卡已有最新期）。
const TREND_W = 326
const TREND_H = 88

function FinancialTrendSection({ symbol }: { symbol: string }) {
  const q = useQuery({
    queryKey: ['financial-income', symbol],
    queryFn: () => financialIncomeApi.bySymbol(symbol),
    staleTime: 10 * 60_000,
  })
  const quarters0 = latestQuarters(q.data?.data, 8)
  // 只画至少有一个可还原值的季次：首季缺基期（如 24Q4 需要 24Q3 累计）时
  // 两根柱都无值——留空槽会被读成「该季营收为 0」，直接跳过更诚实（脚注说明）
  const quarters = quarters0.filter(x => x.quarterRevenue != null || x.quarterNetIncome != null)
  const withData = quarters.filter(x => x.quarterRevenue != null)
  if (q.isPending) return null
  if (q.isError || quarters.length === 0) return null
  const revVals = withData.map(x => toYi(x.quarterRevenue) ?? 0)
  const niVals = withData.map(x => toYi(x.quarterNetIncome) ?? 0)
  const max = Math.max(...revVals, ...niVals, 1)
  const barW = Math.max(6, Math.min(18, (TREND_W - 8) / Math.max(quarters.length, 1) / 3))
  const slot = TREND_W / Math.max(quarters.length, 1)
  const latest = quarters[quarters.length - 1]
  return (
    <SectionCard title={`财务趋势 · 单季还原（近 ${quarters.length} 季）`}>
      <svg viewBox={`0 0 ${TREND_W} ${TREND_H}`} className="h-[88px] w-full" role="img"
        aria-label="单季营收与归母净利柱状图">
        {quarters.map((pt, i) => {
          const x = i * slot + slot / 2
          const rv = toYi(pt.quarterRevenue)
          const nv = toYi(pt.quarterNetIncome)
          const rh = rv == null ? 0 : Math.max(1, (rv / max) * (TREND_H - 18))
          const nh = nv == null ? 0 : Math.max(1, (nv / max) * (TREND_H - 18))
          return (
            <g key={pt.label}>
              {rv != null && (
                <rect x={x - barW - 0.5} y={TREND_H - 12 - rh} width={barW} height={rh}
                  fill="#e11d48" opacity="0.85" rx="1" />
              )}
              {nv != null && (
                <rect x={x + 0.5} y={TREND_H - 12 - nh} width={barW} height={nh}
                  fill="#38bdf8" opacity="0.85" rx="1" />
              )}
              <text x={x} y={TREND_H - 2} textAnchor="middle" fontSize="7" fill="#64748b">
                {pt.label.replace(String(pt.fiscalYear), String(pt.fiscalYear).slice(2))}
              </text>
            </g>
          )
        })}
      </svg>
      <div className="mt-1 flex items-center gap-3 text-[10px] text-slate-500">
        <span className="flex items-center gap-1">
          <span className="inline-block h-2 w-2 rounded-sm bg-rose-600" /> 单季营收
        </span>
        <span className="flex items-center gap-1">
          <span className="inline-block h-2 w-2 rounded-sm bg-sky-400" /> 单季归母净利
        </span>
        <span className="ml-auto font-mono">
          最新 {latest.label} · 营收 {fmtYi(toYi(latest.quarterRevenue))} · 净利 {fmtYi(toYi(latest.quarterNetIncome))}
        </span>
      </div>
      <p className="mt-1 text-[9px] leading-relaxed text-slate-600">
        由累计报表同财年内差分还原（Q2=半年−Q1，Q3=三季−半年，Q4=年报−三季）；
        缺基期的季次（无法差分）不画柱也不补 0。利润表为年初至今累计口径，直接排
        累计值会呈现虚假的季度骤降。
      </p>
    </SectionCard>
  )
}

function fmtYi(v: number | null): string {
  return v == null ? '—' : `${v.toFixed(1)} 亿`
}

// ── [M112] 财务摘要（/financials/metrics，恒单期 = 最新披露期一行）──
// 上游指标值为百分数数值（89.5552 = 89.56%，fuyao 因子注册表 desc "(%)" 为证；
// 测试夹具 sale_gross_margin 89.5552 同证），EPS/BPS 为元、存货周转为次。
// 同比用涨跌语义色（红涨绿跌）；水平类指标（ROE/毛利/负债率…）中性呈现——
// 单期一个数没有「好坏方向」，着色会冒充判断。缺键/缺行如实「—」/空态。
function FinancialSummarySection({ symbol }: { symbol: string }) {
  const q = useQuery({
    queryKey: ['financial-metrics', symbol],
    queryFn: () => financialMetricsApi.metrics(symbol),
    staleTime: 10 * 60_000,
  })
  const row = (q.data?.data ?? []).find(r => r.symbol === symbol)
  if (q.isPending) return null
  if (q.isError || row == null) {
    return (
      <SectionCard title="财务摘要">
        <p className="py-1 text-[11px] text-slate-500">
          {q.isError ? errText(q.error) : '暂无财务指标（未同步或非覆盖标的）'}
        </p>
      </SectionCard>
    )
  }
  const pct = (v: number | null | undefined) => (v == null ? '—' : `${v.toFixed(1)}%`)
  const yuan = (v: number | null | undefined) => (v == null ? '—' : `${v.toFixed(2)} 元`)
  return (
    <SectionCard title="财务摘要">
      <Grid
        items={[
          ['营收同比', fmtPct(row.revenue_yoy, 1), pctTone(row.revenue_yoy)],
          ['净利同比', fmtPct(row.net_income_yoy, 1), pctTone(row.net_income_yoy)],
          ['ROE', pct(row.roe)],
          ['ROA', pct(row.roa)],
          ['毛利率', pct(row.gross_margin)],
          ['净利率', pct(row.net_margin)],
          ['资产负债率', pct(row.debt_to_asset_ratio)],
          ['现金流/营收', pct(row.operating_cash_to_revenue)],
          ['EPS(基本)', yuan(row.eps_basic)],
        ]}
      />
      <p className="mt-1.5 text-[10px] text-slate-600">
        每股净资产 {yuan(row.bps)} · 存货周转{' '}
        {row.inventory_turnover == null ? '—' : `${row.inventory_turnover.toFixed(2)} 次`}
        {row.period_end ? ` · 报告期 ${row.period_end}` : ''}
        {row.announce_date ? `（披露 ${row.announce_date}）` : ''}
      </p>
    </SectionCard>
  )
}

function DecisionSignalsSection({ symbol }: { symbol: string }) {
  const q = useQuery({
    queryKey: ['decision-signals', symbol],
    queryFn: () => decisionApi.list(200),
    staleTime: 60_000,
  })
  const mine = (q.data?.signals ?? []).filter(s => s.symbol === symbol)
  const fp = q.data?.stats?.four_price as
    | {
        sample: number
        target1_touch_rate: number | null
        stop_touch_rate: number | null
        stop_first_ratio: number | null
      }
    | undefined
  return (
    <SectionCard title="AI 决策信号">
      {q.isPending ? (
        <p className="py-1 text-[11px] text-slate-500">加载中…</p>
      ) : mine.length === 0 ? (
        <p className="py-1 text-[11px] leading-relaxed text-slate-500">
          暂无该标的决策信号（AI 个股分析报告产出后自动出现）
        </p>
      ) : (
        <div className="space-y-2">
          {mine.slice(0, 5).map(s => (
            <div key={s.id} className="rounded-lg border border-slate-800 p-2 text-xs">
              <div className="flex items-center gap-2">
                <span className={`rounded px-1.5 py-0.5 text-[10px] ${ACTION_TONE[s.action] ?? ACTION_TONE.watch}`}>
                  {s.action}
                </span>
                <span className="font-mono text-[11px] text-slate-500">{s.trade_date}</span>
                <span className="ml-auto font-mono text-slate-300">
                  {s.score != null ? `${s.score}分` : '—'}
                </span>
              </div>
              <div className="mt-1 flex flex-wrap gap-x-2.5 gap-y-0.5 text-[10px] text-slate-500">
                <span>置信 {s.confidence ?? '—'}</span>
                {s.scale != null && <span>带 {s.scale}</span>}
                {s.stop_price != null && <span className="font-mono">止损 {fmtPrice(s.stop_price)}</span>}
                {s.target_price_1 != null && <span className="font-mono">目标 {fmtPrice(s.target_price_1)}</span>}
                <span className={s.eval_status === 'done' ? 'text-emerald-500/80' : 'text-slate-600'}>
                  {s.eval_status}
                </span>
              </div>
              {/* [M25-P3] 四价触达明细：AI 给的价位最后到底有没有到——这是
                  信号面唯一可核的事实。多视野里取最大窗口（10d > 5d > 3d > 1d），
                  触达只会越扫越多，窗口越宽越完整。 */}
              <TouchRow signal={s} />
            </div>
          ))}
          {fp != null && fp.sample > 0 && (
            <p className="border-t border-slate-800 pt-1.5 text-[10px] leading-relaxed text-slate-600">
              全局四价触达（纯计数，不构成任何建议）：样本 {fp.sample}
              {fp.target1_touch_rate != null && ` · 目标1 触达 ${(fp.target1_touch_rate * 100).toFixed(1)}%`}
              {fp.stop_touch_rate != null && ` · 止损触达 ${(fp.stop_touch_rate * 100).toFixed(1)}%`}
              {fp.stop_first_ratio != null && ` · 止损先行 ${(fp.stop_first_ratio * 100).toFixed(1)}%`}
            </p>
          )}
        </div>
      )}
    </SectionCard>
  )
}
