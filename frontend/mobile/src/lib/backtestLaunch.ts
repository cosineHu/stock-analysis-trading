// 回测发起参数装配（M153）：价格口径（qfq/hfq）与策略化仓位（policy 档内置
// vol_target/drawdown + 表单域钳制）的纯函数面——BacktestPage 发起卡消费。
//
// 纪律：缺省值不发送（qfq/equal 是后端缺省，URL 保持与旧链接同形）；参数钳制
// 与后端 BuiltinPositionPolicies 表单域一致（window 5–60、max_drawdown 5–50、
// floor_scale 0–1），非数值输入整个键省略（后端按缺省兜底，不发垃圾）。

export type PriceBasis = 'qfq' | 'hfq'
export type PositionSizing = 'equal' | 'score_weight' | 'policy'
export type PolicyId = 'vol_target' | 'drawdown'

/** 策略化仓位表单原始输入（字符串 = 输入框原样，解析在装配时做） */
export interface PolicyInputs {
  window: string
  maxDrawdown: string
  floorScale: string
}

export interface LaunchOptions {
  priceBasis: PriceBasis
  positionSizing: PositionSizing
  positionPolicy: PolicyId | null
  policyInputs: PolicyInputs
}

export const DEFAULT_POLICY_INPUTS: PolicyInputs = {
  window: '',
  maxDrawdown: '',
  floorScale: '',
}

/** 数值输入解析：空白/非有限 → null；否则钳制到 [min, max] */
export function clampNum(raw: string, min: number, max: number): number | null {
  const n = Number(raw)
  if (raw.trim() === '' || !Number.isFinite(n)) return null
  return Math.min(max, Math.max(min, n))
}

/**
 * 策略参数 JSON（position_policy_params 值）；无可发参数 → undefined（不发键，
 * 后端取模板缺省）。vol_target 只认 window；drawdown 只认 max_drawdown/
 * floor_scale——多余键不发（后端按 id 取参，发了也无语义）。
 */
export function policyParamJson(policy: PolicyId, inputs: PolicyInputs): string | undefined {
  if (policy === 'vol_target') {
    const window = clampNum(inputs.window, 5, 60)
    if (window == null) return undefined
    return JSON.stringify({ window: Math.round(window) })
  }
  const body: Record<string, number> = {}
  const maxDrawdown = clampNum(inputs.maxDrawdown, 5, 50)
  const floorScale = clampNum(inputs.floorScale, 0, 1)
  if (maxDrawdown != null) body.max_drawdown = Math.round(maxDrawdown * 100) / 100
  if (floorScale != null) body.floor_scale = Math.round(floorScale * 100) / 100
  return Object.keys(body).length > 0 ? JSON.stringify(body) : undefined
}

/** 发起 Query 装配（缺省不发：qfq/equal 与旧链接同形；policy 组合缺 id 防御不发） */
export function appendLaunchOptions(qs: URLSearchParams, o: LaunchOptions): void {
  if (o.priceBasis === 'hfq') qs.set('price_basis', 'hfq')
  if (o.positionSizing === 'policy') {
    if (!o.positionPolicy) return
    qs.set('position_sizing', 'policy')
    qs.set('position_policy', o.positionPolicy)
    const params = policyParamJson(o.positionPolicy, o.policyInputs)
    if (params) qs.set('position_policy_params', params)
  } else if (o.positionSizing !== 'equal') {
    qs.set('position_sizing', o.positionSizing)
  }
}
