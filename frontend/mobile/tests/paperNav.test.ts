// 模拟盘净值曲线纯逻辑的 node:test 锁定（M112）。
// 每条对应一个「看起来对但其实在编数」的坑：
//  - 乱序行直接画 → 曲线是折返的假形态（jsonl 追加 + 回放修复可能乱序）；
//  - 基准缺点拿 nav 补 → 冒充 000300.SH 真值（后端明说缺席就不给键）；
//  - 两线各缩放 → 指数几千点把账户线压成直线，图形撒谎；
//  - 单点硬画线 → 「一条竖线」被读成走势。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { toNavPoints, navPaths } from '../src/lib/paperNav.ts'

test('toNavPoints 乱序行按日期升序重排', () => {
  const pts = toNavPoints([
    { date: '2026-11-21', nav: 102 },
    { date: '2026-11-20', nav: 101 },
    { date: '2026-11-19', nav: 100 },
  ])
  assert.deepEqual(pts.map(p => p.date), ['2026-11-19', '2026-11-20', '2026-11-21'])
  // 重定基：首点=100，其后按序 101→101, 102→102
  assert.equal(pts[0].navIdx, 100)
  assert.equal(pts[2].navIdx, 102)
})

test('toNavPoints 丢弃 nav 非有限数的行（半行/损坏行不整批拒）', () => {
  const pts = toNavPoints([
    { date: '2026-11-19', nav: 100 },
    { date: '2026-11-20', nav: Number.NaN },
    { date: '2026-11-21', nav: 101 },
  ])
  assert.equal(pts.length, 2)
  assert.equal(pts[1].date, '2026-11-21')
})

test('toNavPoints 基准以自身首有效值为基点，缺点保持 null', () => {
  const pts = toNavPoints([
    { date: '2026-11-19', nav: 100 },                    // 无基准键（真实缺席）
    { date: '2026-11-20', nav: 101, benchmark_close: 4000 },
    { date: '2026-11-21', nav: 102, benchmark_close: 4040 }, // 4040/4000=101
  ])
  assert.equal(pts[0].benchIdx, null, '首日无基准键 → null，不得拿 nav 冒充')
  assert.equal(pts[1].benchIdx, 100)
  assert.equal(pts[2].benchIdx, 101)
})

test('toNavPoints 全序列无基准 → benchIdx 全 null', () => {
  const pts = toNavPoints([
    { date: '2026-11-19', nav: 100 },
    { date: '2026-11-20', nav: 101 },
  ])
  assert.ok(pts.every(p => p.benchIdx == null))
})

test('navPaths 不足 2 点 → 双线皆 null（单点不成线）', () => {
  const one = toNavPoints([{ date: '2026-11-19', nav: 100 }])
  const paths = navPaths(one, 300, 120)
  assert.equal(paths.main, null)
  assert.equal(paths.bench, null)
})

test('navPaths 主线两点成线且 y 在界内；基准一点不成线', () => {
  const pts = toNavPoints([
    { date: '2026-11-19', nav: 100, benchmark_close: 4000 },
    { date: '2026-11-20', nav: 101 },
  ])
  const paths = navPaths(pts, 300, 120, 6)
  assert.match(paths.main ?? '', /^M0\.0,/)
  assert.equal(paths.bench, null, '基准仅 1 个有效点 → null')
})

test('navPaths 值域联合缩放（基准比账户高时账户线不顶格）', () => {
  const pts = toNavPoints([
    { date: '2026-11-19', nav: 100, benchmark_close: 4000 },
    { date: '2026-11-20', nav: 100.5, benchmark_close: 4400 }, // 基准 +10
  ])
  const paths = navPaths(pts, 300, 120, 6)
  assert.ok(paths.main != null && paths.bench != null)
  // 基准终点 y 应明显小于账户终点 y（更高 → 更小的 y 值）
  const yOf = (path: string) => Number(path.split('L')[1].split(',')[1])
  assert.ok(yOf(paths.bench) < yOf(paths.main), '基准终点更高，y 必须更小（同值域联合缩放）')
})

test('navPaths 完全走平 → 仍产出有限坐标（不 NaN）', () => {
  const pts = toNavPoints([
    { date: '2026-11-19', nav: 100 },
    { date: '2026-11-20', nav: 100 },
  ])
  const paths = navPaths(pts, 300, 120)
  assert.ok(paths.main != null && !paths.main.includes('NaN'))
})
