/** Parse reminder lead days without treating a valid zero as missing. */
export function parseLeadDays(value: string): number | null {
  if (!value.trim()) return 1
  const days = Number(value)
  return Number.isSafeInteger(days) && days >= 0 ? days : null
}
