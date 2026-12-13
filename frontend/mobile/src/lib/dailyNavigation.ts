export interface DailyLocation {
  page: number
  reportId: string | null
}

/** Parse the shareable daily-list page and optional report selection from a search string. */
export function parseDailyLocation(search: string): DailyLocation {
  const params = new URLSearchParams(search)
  const rawPage = params.get('page') ?? ''
  const requestedPage = /^\d+$/.test(rawPage) ? Number(rawPage) : 0
  const reportId = params.get('report')?.trim() || null
  return {
    page: Number.isSafeInteger(requestedPage) && requestedPage > 0 ? requestedPage - 1 : 0,
    reportId,
  }
}

/** Return a search string with daily state updated without discarding unrelated parameters. */
export function updateDailyLocation(
  search: string,
  location: DailyLocation,
): string {
  const params = new URLSearchParams(search)
  if (location.page > 0) params.set('page', String(Math.floor(location.page) + 1))
  else params.delete('page')
  if (location.reportId) params.set('report', location.reportId)
  else params.delete('report')
  const query = params.toString()
  return query ? `?${query}` : ''
}
