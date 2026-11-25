// ext_ 评估列合成（M141，后端 app/market/executor/ExtColumns 的移动端镜像）：
// `ext_{config_id}_{field}`，非 [字母数字_] → _ 的 Unicode 消毒（\p{L}\p{N} 口径
// ——中文字段名保留，与后端 UNICODE_CHARACTER_CLASS 同形，两端不可漂移）。
// 纯函数（node --test 可直测）；api/extdata.ts 供给选项装配。
export function extColumnName(configId: string, field: string): string {
  const sanitize = (raw: string) => raw.replace(/[^\p{L}\p{N}_]/gu, '_')
  return `ext_${sanitize(configId)}_${sanitize(field)}`
}
