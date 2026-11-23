// 语义版本比较（M99 版本协商的纯函数半边）。
//
// 独立于 api/appVersion.ts 的原因：那个文件 import 了 ./client（依赖 fetch/DOM），
// 无法被 `node --experimental-strip-types --test` 直测。纯函数抽出来才能锁边界
// （段数不等/非数字段/min 缺省 0.0.0 契约）——本仓移动端测试面一贯是纯函数。
//
// 比较用逐段数值（x.y.z 每段 parseInt），不做预发布后缀解析——本仓版本号是
// 单调的 x.y.z（package.json / APP_VERSION），够用且不会因 'v' 前缀之类翻车。

/** 语义版本比较：a<b 返 -1，相等 0，a>b 返 1。非数字段按 0 处理（不抛）。 */
export function compareVersion(a: string, b: string): number {
  const pa = String(a).split('.').map(s => Number.parseInt(s, 10) || 0)
  const pb = String(b).split('.').map(s => Number.parseInt(s, 10) || 0)
  const n = Math.max(pa.length, pb.length)
  for (let i = 0; i < n; i++) {
    const x = pa[i] ?? 0
    const y = pb[i] ?? 0
    if (x !== y) return x < y ? -1 : 1
  }
  return 0
}

/** 当前版本是否需要升级（低于 min → true）。min 为空/0.0.0 → 永不 true。 */
export function needsUpgrade(current: string, min: string): boolean {
  if (!min || min === '0.0.0') return false
  return compareVersion(current, min) < 0
}
