// 告警扩展列投影键解析（M144，后端 M143 AlertExe.attachExtColumns 的移动端镜像）。
//
// 后端输出键形 `{configId}__{fieldName}`（双下划线，与自选/天梯同形；单下划线
// 属 config id 自身或字段名内部的合法字符，故只认双下划线为分隔）。本模块把
// 告警事件里这些「非契约键」挑出来渲染成标签，纯函数（node --test 可直测）。
import type { AlertEvent } from '../api/monitor'

/** 契约键集（AlertEvent 的已知字段）——其余含 `__` 的键即扩展投影。 */
const CONTRACT_KEYS = new Set([
  'ts',
  'rule_id',
  'rule_name',
  'source',
  'type',
  'symbol',
  'name',
  'message',
  'price',
  'change_pct',
  'signals',
  'severity',
])

export interface ExtProjection {
  /** 原始输出键（`configId__fieldName`） */
  key: string
  /** 展示标签（`configId · fieldName`；configId 段保持原样，字段名可含中文） */
  label: string
  /** 展示值（数值原样、字符串原样；null/undefined 不产出条目） */
  value: string
}

/**
 * 从告警事件中提取扩展投影条目（键序 = 后端投影序；缺值不产出）。
 *
 * 只认 `__` 且不在契约键集里的键——契约键本身永不含 `__`，故不会误吞。
 */
export function extProjections(alert: AlertEvent): ExtProjection[] {
  const out: ExtProjection[] = []
  for (const [key, raw] of Object.entries(alert)) {
    if (CONTRACT_KEYS.has(key)) continue
    const sep = key.indexOf('__')
    if (sep <= 0 || sep + 2 >= key.length) continue
    if (raw === null || raw === undefined || raw === '') continue
    const configId = key.slice(0, sep)
    const field = key.slice(sep + 2)
    out.push({ key, label: `${configId} · ${field}`, value: formatExtValue(raw) })
  }
  return out
}

/** 值格式化：数值最多 4 位小数（与后端 round4 同口径），其余 String 直出。 */
function formatExtValue(raw: unknown): string {
  if (typeof raw === 'number') {
    return Number.isFinite(raw) ? String(Math.round(raw * 10000) / 10000) : '—'
  }
  return String(raw)
}
