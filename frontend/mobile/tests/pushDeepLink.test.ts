// M103 推送深链跨端一致性测试（node --experimental-strip-types --test）。
//
// 背景：后端 PushDispatch.mobilePathFor 是深链的**权威映射**，M97 起把它写进
// 推送体的 `path` 字段。但移动端 SW 当时仍在用自己的 deepLink(eventType) 表
// 重算，两边漂移过：ABNORMAL 后端 /m/abnormal vs SW /m/alerts；BACKTEST_DONE
// 后端 /m/lab vs SW /m/track。结果是 M97 的后端改动在移动端等于没生效。
//
// 本测试直接读 Java 源码与 push-sw.js 两份文件做比对——不需要启动 JVM，
// 也不会因为「改了其中一边」而静默放过。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

const here = dirname(fileURLToPath(import.meta.url))
// tests/ → frontend/mobile → frontend → 仓库根
const repoRoot = resolve(here, '../../..')

/** 从 Java 源码抽 `case EVENT -> "path";` 映射。 */
function javaPathMap(): Record<string, string> {
  const src = readFileSync(
    resolve(repoRoot,
      'backend/stock-analysis-trading-app/src/main/java/com/cosine/stock/app/notify/gateway/PushDispatch.java'),
    'utf8',
  )
  const start = src.indexOf('static String mobilePathFor')
  assert.ok(start >= 0, 'PushDispatch.mobilePathFor 必须存在')
  const body = src.slice(start)
  const map: Record<string, string> = {}
  // 单值：case MONITOR_HIT -> "/m/alerts";
  for (const m of body.matchAll(/case\s+([A-Z_]+)\s*->\s*"([^"]+)"/g)) {
    map[m[1]] = m[2]
  }
  // 多值：case SYSTEM, TEST -> "/m/";
  for (const m of body.matchAll(/case\s+((?:[A-Z_]+\s*,\s*)+[A-Z_]+)\s*->\s*"([^"]+)"/g)) {
    for (const name of m[1].split(',').map(s => s.trim())) {
      map[name] = m[2]
    }
  }
  return map
}

/** 从 push-sw.js 抽 deepLink 的 case → path 映射。 */
function swPathMap(): Record<string, string> {
  const src = readFileSync(resolve(repoRoot, 'frontend/mobile/public/push-sw.js'), 'utf8')
  const start = src.indexOf('function deepLink')
  assert.ok(start >= 0, 'push-sw.js 的 deepLink 必须存在')
  // 函数体按花括号配平取全（不能用 indexOf('\n}')——第一个 case 的 switch
  // 内层闭合会提前截断）
  let depth = 0
  let end = start
  for (let i = src.indexOf('{', start); i < src.length; i++) {
    if (src[i] === '{') depth++
    else if (src[i] === '}') {
      depth--
      if (depth === 0) { end = i; break }
    }
  }
  const body = src.slice(start, end)
  const map: Record<string, string> = {}
  // 逐个 case 块解析（case 可能连续多个标签共用一个 return）
  const blocks = body.split(/\bcase\s+/).slice(1)
  for (const block of blocks) {
    // JS 写的是 case 'MONITOR_HIT':（带引号），Java 是 case MONITOR_HIT ->（无引号）
    const name = block.match(/^'?([A-Z_]+)'?/)?.[1]
    const ret = block.match(/return\s+'([^']+)'/)
    if (name && ret) map[name] = ret[1]
  }
  // default 分支 = 后端 SYSTEM/TEST 的对应物（两表语义对齐：未列举即首页）
  const dflt = body.match(/default:\s*return\s+'([^']+)'/)
  if (dflt) map.__default = dflt[1]
  return map
}

test('推送深链：SW 兜底表与后端 mobilePathFor 完全一致', () => {
  const java = javaPathMap()
  const sw = swPathMap()
  assert.ok(Object.keys(java).length >= 5, `Java 映射条目过少：${JSON.stringify(java)}`)

  for (const [event, path] of Object.entries(java)) {
    if (event === 'SYSTEM' || event === 'TEST') {
      // 后端显式列了 SYSTEM/TEST → "/m/"；SW 用 default 表达同一语义
      assert.equal(sw.__default, path,
        `${event} 深链不一致：后端 ${path} vs SW default ${sw.__default ?? '（缺失）'}`)
      continue
    }
    assert.equal(sw[event], path,
      `${event} 深链不一致：后端 ${path} vs SW ${sw[event] ?? '（缺失）'}`)
  }
})

test('推送深链：SW 不引入后端没有的事件类型（防两边各写各的）', () => {
  const java = javaPathMap()
  const sw = swPathMap()
  for (const event of Object.keys(sw)) {
    if (event === '__default') continue
    assert.ok(event in java, `SW 有 ${event} 而后端没有——两表已漂移`)
  }
})

test('推送深链：所有落地路径都在 /m/ 下（站内）', () => {
  for (const [event, path] of Object.entries(javaPathMap())) {
    assert.ok(path.startsWith('/m/'), `${event} → ${path} 不在 /m/ 下`)
  }
  for (const [event, path] of Object.entries(swPathMap())) {
    assert.ok(path.startsWith('/m/'), `${event} → ${path} 不在 /m/ 下`)
  }
})

test('push-sw.js 优先消费后端 path（pickPath 存在且校验前缀）', () => {
  const src = readFileSync(resolve(repoRoot, 'frontend/mobile/public/push-sw.js'), 'utf8')
  assert.ok(src.includes('function pickPath'), 'pickPath 必须存在')
  assert.match(src, /pickPath\(data,\s*eventType\)/,
    'push 事件里必须调 pickPath（否则又退回只看 eventType）')
  // 前缀校验：只接受 /m/ 开头的站内路径
  assert.match(src, /data\.path\.indexOf\('\/m\/'\)\s*===\s*0/,
    'path 必须校验 /m/ 前缀（防被改成外链跳走）')
})
