// 扩展列投影选择器 + 投影标签行（M144 告警首用，M145 抽为共享组件）。
//
// 后端的扩展列投影面是两段式：请求侧 `configId.fieldName`（逗号分隔）→ 行上键
// `configId__fieldName`。本组件只负责采集请求 spec 与渲染既有投影条目；取数与
// 容错各页自理（告警 = 契约键排除法，自选 = 显式键列表）。

import { useEffect, useState } from 'react'
import { Button } from 'antd-mobile'
import { evaluationColumnOptions } from '../api/extdata'
import type { ExtProjection } from '../lib/extProjection'

const inputCls =
  'w-full rounded-lg border border-slate-700 bg-slate-800/60 px-2 py-1.5 text-[12px] text-slate-200'

/** 投影标签行：`configId · fieldName value` 紧凑标签（无条目时不渲染）。 */
export function ExtChips({ items }: { items: ExtProjection[] }) {
  if (items.length === 0) return null
  return (
    <div className="mt-1 flex flex-wrap gap-1">
      {items.map(item => (
        <span
          key={item.key}
          className="rounded border border-slate-700/70 bg-slate-800/40 px-1.5 py-0.5 text-[10px] text-slate-400"
        >
          {item.label}
          <span className="ml-1 text-slate-200">{item.value}</span>
        </span>
      ))}
    </div>
  )
}

/**
 * 扩展列投影选择器：折叠式输入 `configId.fieldName`（逗号分隔多个）。
 *
 * 惰性——默认收起不占屏幕；展开后从扩展表清单拉可选时序表字段填充提示，
 * 拉取失败静默（手输仍可用，主路径不阻断，与选股条件构建器同策略）。
 */
export function ExtColumnsPicker({ value, onChange, hint }: {
  value: string
  onChange: (v: string) => void
  /** 说明文案（各页投影面语义不同：告警=取最新分区；自选=按 as_of 截面） */
  hint?: string
}) {
  const [open, setOpen] = useState(false)
  const [draft, setDraft] = useState(value)
  const [options, setOptions] = useState<string[]>([])

  useEffect(() => {
    if (!open || options.length > 0) return
    void evaluationColumnOptions()
      .then(opts => setOptions(opts.map(o => o.field)))
      .catch(() => setOptions([]))
  }, [open, options.length])

  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/40">
      <button
        type="button"
        onClick={() => setOpen(v => !v)}
        className="flex w-full items-center justify-between px-3 py-2 text-left text-[11px] text-slate-400"
      >
        <span>
          扩展列投影
          {value.trim() ? <span className="ml-1 text-emerald-400">已启用</span> : null}
        </span>
        <span className="text-slate-600">{open ? '收起' : '展开'}</span>
      </button>
      {open && (
        <div className="space-y-2 border-t border-slate-800 px-3 py-2">
          <p className="text-[10px] leading-relaxed text-slate-500">
            输入 <code className="text-slate-400">表id.字段名</code>（逗号分隔多个）。
            {hint ?? '取最新分区，缺数据不显示。'}
          </p>
          <input
            value={draft}
            onChange={e => setDraft(e.target.value)}
            placeholder="concept_snap.所属概念"
            className={inputCls}
          />
          {options.length > 0 && (
            <div className="flex flex-wrap gap-1">
              {options.slice(0, 12).map(opt => (
                <button
                  key={opt}
                  type="button"
                  onClick={() => {
                    const sep = opt.indexOf('__')
                    const spec = sep > 0 ? `${opt.slice(0, sep)}.${opt.slice(sep + 2)}` : opt
                    setDraft(prev => (prev.trim() ? `${prev.trim()},${spec}` : spec))
                  }}
                  className="rounded border border-slate-700 px-1.5 py-0.5 text-[10px] text-slate-400 active:bg-slate-800"
                >
                  {opt}
                </button>
              ))}
            </div>
          )}
          <div className="flex gap-2">
            <Button size="mini" color="primary" onClick={() => onChange(draft.trim())}>
              应用
            </Button>
            <Button
              size="mini"
              onClick={() => {
                setDraft('')
                onChange('')
              }}
            >
              清除
            </Button>
          </div>
        </div>
      )}
    </div>
  )
}
