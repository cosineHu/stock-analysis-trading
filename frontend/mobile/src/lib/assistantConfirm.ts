// 助手确认卡的纯映射（node --test 可测；AssistantPage 只做状态挂载）。
//
// 为什么单独成模块：`api/assistant.ts` 引 `./client`（依赖 fetch/localStorage），
// 在 node:test 下无法加载。M99 的 version.ts 已踩过同一个坑。这里只放
// 「事件 → 卡片」的纯逻辑，UI 与网络都不进来。

/** 助手 NDJSON 事件里与确认相关的两种（其余类型本模块不关心）。 */
export interface ConfirmEventLike {
  type: string
  call_id?: string
  name?: string
  label?: string
  risk?: string
  reached?: number
}

export interface ConfirmCard {
  callId: string
  name: string
  label: string
  risk: string
  /**
   * 卡片来源：`action` = 写操作确认（加入自选/建策略/同步数据），
   * `rounds` = 轮次检查点（已跑满一个周期，问「继续还是停」）。
   * 两者走同一决策端点（后端按 call_id 找 PendingActions 条目），
   * 但按钮语义与文案不同——「批准执行」对轮次卡是错的说法。
   */
  kind: 'action' | 'rounds'
}

/**
 * 把一条 NDJSON 事件映射成确认卡；非确认事件返回 null。
 *
 * <p>轮次检查点这一支曾经缺失：后端 `AssistantChatExe.runLoop` 每跑满
 * `roundCheckpoint` 轮就发 `rounds_confirm` 并阻塞等待决策（120s 超时后
 * 按「停」处理）。移动端不认这个事件时，用户看不到任何卡片，只能干等
 * 超时——长任务永远停在中途，且不知道发生了什么。
 */
export function confirmCardOf(ev: ConfirmEventLike): ConfirmCard | null {
  if (!ev || !ev.call_id) return null

  if (ev.type === 'action_confirm') {
    return {
      callId: ev.call_id,
      name: ev.name ?? '',
      label: ev.label ?? '',
      risk: ev.risk ?? '',
      kind: 'action',
    }
  }

  if (ev.type === 'rounds_confirm') {
    const reached = typeof ev.reached === 'number' ? ev.reached : null
    return {
      callId: ev.call_id,
      name: 'rounds_confirm',
      label: reached == null ? '工具调用轮次已达检查点' : `已连续 ${reached} 轮工具调用`,
      risk: '继续将再跑一个周期，消耗更多时间与 token；停止则保留已生成内容。',
      kind: 'rounds',
    }
  }

  return null
}

/** 卡片按钮文案（`rounds` 与 `action` 语义不同，别混用「批准执行」）。 */
export function confirmButtons(card: ConfirmCard): { approve: string; deny: string } {
  return card.kind === 'rounds'
    ? { approve: '继续', deny: '停止' }
    : { approve: '批准执行', deny: '拒绝' }
}

/** 决策成功后的提示语。 */
export function confirmToast(card: ConfirmCard, approve: boolean): string {
  if (card.kind === 'rounds') return approve ? '已继续，运行中…' : '已停止'
  return approve ? '已批准，执行中…' : '已拒绝'
}
