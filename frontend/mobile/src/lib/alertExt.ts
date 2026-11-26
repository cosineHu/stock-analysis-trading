// 告警扩展列投影键解析（M144，后端 M143 AlertExe.attachExtColumns 的移动端镜像）。
//
// 后端输出键形 `{configId}__{fieldName}`（双下划线，与自选/天梯同形；单下划线
// 属 config id 自身或字段名内部的合法字符，故只认双下划线为分隔）。解析与格式化
// 已泛化到 `lib/extProjection`（M145，自选同用），本模块只保留告警侧的契约键集。
import type { AlertEvent } from '../api/monitor'
import { extProjections as projectionsOf } from './extProjection.ts'
import type { ExtProjection } from './extProjection.ts'

export type { ExtProjection }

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

/**
 * 从告警事件中提取扩展投影条目（键序 = 后端投影序；缺值不产出）。
 *
 * 只认 `__` 且不在契约键集里的键——契约键本身永不含 `__`，故不会误吞。
 */
export function extProjections(alert: AlertEvent): ExtProjection[] {
  return projectionsOf(alert as Record<string, unknown>, CONTRACT_KEYS)
}
