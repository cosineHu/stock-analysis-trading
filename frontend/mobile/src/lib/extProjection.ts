// 扩展列投影通用解析（M145：M144 `alertExt` 的泛化，后端 ExtColumns 显示轨镜像）。
//
// 后端显示轨把扩展表值附在行上，键形 `{configId}__{fieldName}`（双下划线；单下
// 划线属 config id 自身或字段名内部的合法字符，故只有 `__` 是分隔）。请求侧
// spec 是 `configId.fieldName`（逗号分隔）——两侧形态在此互转，纯函数（node
// --test 可直测）。

/** 显示投影键拆分结果（`configId__fieldName` → 两段）。 */
export interface DisplayKey {
  configId: string
  field: string
}

/** 一条投影（渲染单位）。 */
export interface ExtProjection {
  /** 原始输出键（`configId__fieldName`） */
  key: string
  /** 展示标签（`configId · fieldName`） */
  label: string
  /** 展示值（数值最多 4 位小数；字符串原样） */
  value: string
}

/**
 * 拆分显示投影键：只认 `__`，两段皆非空。非该形态（含单下划线、契约键）→ null。
 */
export function parseDisplayKey(key: string): DisplayKey | null {
  const sep = key.indexOf('__')
  if (sep <= 0 || sep + 2 >= key.length) return null
  return { configId: key.slice(0, sep), field: key.slice(sep + 2) }
}

/**
 * 请求 spec（`configId.fieldName`，逗号分隔）→ 期望的显示键列表（`configId__fieldName`）。
 *
 * 解析失败段静默跳过（后端对坏 spec 是 400，但选择器允许半成品输入；空段与缺
 * 点号的段直接忽略，不发请求）。保序去重。
 */
export function specKeys(extColumns: string): string[] {
  const out: string[] = []
  for (const raw of extColumns.split(',')) {
    const spec = raw.trim()
    const dot = spec.indexOf('.')
    if (dot <= 0 || dot === spec.length - 1) continue
    const key = `${spec.slice(0, dot)}__${spec.slice(dot + 1)}`
    if (!out.includes(key)) out.push(key)
  }
  return out
}

/**
 * 按契约键集挑出投影条目（告警等「键集不完全可知」的行）：
 * 只认 `__` 形态且不在契约键集里的键；缺值（null/undefined/空串）不产出。
 */
export function extProjections(
  record: Record<string, unknown>,
  contractKeys: ReadonlySet<string>,
): ExtProjection[] {
  const out: ExtProjection[] = []
  for (const [key, raw] of Object.entries(record)) {
    if (contractKeys.has(key)) continue
    const parts = parseDisplayKey(key)
    if (!parts) continue
    if (raw === null || raw === undefined || raw === '') continue
    out.push({
      key,
      label: `${parts.configId} · ${parts.field}`,
      value: formatExtValue(raw),
    })
  }
  return out
}

/**
 * 按显式键列表取投影（自选/选股这类「请求什么就取什么」的行）：
 * 键序 = 请求序；缺值不产出（键存在但 null 也不产出——缺数据不显示空标签）。
 */
export function extProjectionsForKeys(
  record: Record<string, unknown>,
  keys: readonly string[],
): ExtProjection[] {
  const out: ExtProjection[] = []
  for (const key of keys) {
    const parts = parseDisplayKey(key)
    if (!parts) continue
    const raw = record[key]
    if (raw === null || raw === undefined || raw === '') continue
    out.push({
      key,
      label: `${parts.configId} · ${parts.field}`,
      value: formatExtValue(raw),
    })
  }
  return out
}

/** 值格式化：数值最多 4 位小数（与后端 round4 同口径），其余 String 直出。 */
export function formatExtValue(raw: unknown): string {
  if (typeof raw === 'number') {
    return Number.isFinite(raw) ? String(Math.round(raw * 10000) / 10000) : '—'
  }
  return String(raw)
}
