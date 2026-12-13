export interface ScreenerConditionDraft {
  field: string
  op: string
  value: string
}

export interface ScreenerConditionField {
  field: string
  label: string
  ratio: boolean
}

export interface ScreenerConditionIssue {
  index: number
  label: string
  reason: 'invalid-number' | 'invalid-field' | 'invalid-operator'
}

export interface ScreenerConditionValidation {
  conditions: string[]
  issues: ScreenerConditionIssue[]
  firstFilledIndex: number
}

const OPERATORS = new Set(['>=', '<=', '>', '<'])

/** 空值条件跳过；已填写的非法项返回可定位错误；0 是有效阈值。 */
export function validateScreenerConditions(
  drafts: ScreenerConditionDraft[],
  fields: ScreenerConditionField[],
): ScreenerConditionValidation {
  const conditions: string[] = []
  const issues: ScreenerConditionIssue[] = []
  let firstFilledIndex = -1

  drafts.forEach((draft, index) => {
    if (draft.value.trim() === '') return
    if (firstFilledIndex < 0) firstFilledIndex = index

    const field = fields.find(candidate => candidate.field === draft.field)
    if (!field) {
      issues.push({ index, label: `条件 ${index + 1}`, reason: 'invalid-field' })
      return
    }
    if (!OPERATORS.has(draft.op)) {
      issues.push({ index, label: field.label, reason: 'invalid-operator' })
      return
    }

    const number = Number(draft.value)
    if (!Number.isFinite(number)) {
      issues.push({ index, label: field.label, reason: 'invalid-number' })
      return
    }
    conditions.push(`${draft.field} ${draft.op} ${field.ratio ? number / 100 : number}`)
  })

  return { conditions, issues, firstFilledIndex }
}
