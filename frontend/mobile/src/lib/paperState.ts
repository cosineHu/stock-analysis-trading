/** PaperPage 的纯状态/表单逻辑，避免把“暂无数据”和请求失败混为一谈。 */

export type PaperCollectionPhase = 'loading' | 'error' | 'stale-error' | 'empty' | 'ready'

export interface PaperCollectionState {
  phase: PaperCollectionPhase
  /** 失败重试时仍可展示的旧数据。 */
  hasData: boolean
  /** 已有数据时的后台刷新，不应覆盖当前内容。 */
  refreshing: boolean
}

export function paperCollectionState<T>(input: {
  data?: readonly T[]
  isPending: boolean
  isError: boolean
  isFetching: boolean
}): PaperCollectionState {
  const hasData = input.data !== undefined
  const hasItems = (input.data?.length ?? 0) > 0

  if (input.isPending && !hasData) {
    return { phase: 'loading', hasData: false, refreshing: false }
  }
  if (input.isError) {
    return {
      phase: hasData ? 'stale-error' : 'error',
      hasData,
      refreshing: false,
    }
  }
  if (!hasItems) {
    return { phase: 'empty', hasData, refreshing: input.isFetching && hasData }
  }
  return { phase: 'ready', hasData: true, refreshing: input.isFetching }
}

export function paperErrorMessage(error: unknown, fallback = '加载失败'): string {
  if (error instanceof Error && error.message.trim()) return error.message
  return fallback
}

export type PaperOrderDraft = { symbol: string; qty: string }

/** 下单前校验：不通过时调用方不得触发网络请求。 */
export function validatePaperOrderDraft(draft: PaperOrderDraft): string | null {
  if (!draft.symbol.trim()) return '请输入股票代码'
  const qty = Number(draft.qty)
  if (!Number.isSafeInteger(qty) || qty <= 0) return '数量必须是大于 0 的安全整数'
  return null
}
