// M99 版本协商纯函数测试（node --experimental-strip-types --test）。
// 锁两件：语义版本逐段比较的边界（段数不等/非数字段/前缀 'v'），以及
// 「min 缺省 0.0.0 = 不强制」这条契约——它决定后端不配置时永不弹升级框。

import { test } from 'node:test'
import assert from 'node:assert/strict'
import { compareVersion, needsUpgrade } from '../src/lib/version.ts'

test('compareVersion：逐段数值比较', () => {
  assert.equal(compareVersion('1.2.3', '1.2.3'), 0)
  assert.equal(compareVersion('1.2.3', '1.2.4'), -1)
  assert.equal(compareVersion('1.2.4', '1.2.3'), 1)
  assert.equal(compareVersion('2.0.0', '1.9.9'), 1)
  assert.equal(compareVersion('1.10.0', '1.9.0'), 1, '10 > 9 按数值不按字典序')
})

test('compareVersion：段数不等按 0 补齐', () => {
  assert.equal(compareVersion('1.2', '1.2.0'), 0)
  assert.equal(compareVersion('1', '1.0.1'), -1)
  assert.equal(compareVersion('1.2.3.4', '1.2.3'), 1)
})

test('compareVersion：非数字段按 0（不抛）', () => {
  // 'v1' 段 parseInt 得 NaN → 0，所以 'v1.2.3' < '1.2.3'。这是**已知且可接受**
  // 的边界：本仓版本号是纯 x.y.z（package.json / APP_VERSION 都是），不会带 'v'。
  // 断言真实行为而非「理想行为」——写成相等会是假绿。
  assert.equal(compareVersion('v1.2.3', '1.2.3'), -1)
  assert.equal(compareVersion('abc', '0.0.0'), 0)
  assert.equal(compareVersion('', '0.0.0'), 0)
})

test('needsUpgrade：低于 min 才 true', () => {
  assert.equal(needsUpgrade('1.0.0', '1.1.0'), true)
  assert.equal(needsUpgrade('1.1.0', '1.1.0'), false)
  assert.equal(needsUpgrade('1.2.0', '1.1.0'), false)
})

test('needsUpgrade：min 缺省 0.0.0 永不升级', () => {
  // 后端 app.app-version.min 未配置时回 "0.0.0"——此时任何版本都放行。
  // 这条契约决定「不配置就永不弹升级框」，改坏了会让所有原生壳启动即被拦。
  assert.equal(needsUpgrade('0.0.0', '0.0.0'), false)
  assert.equal(needsUpgrade('1.0.0', '0.0.0'), false)
  assert.equal(needsUpgrade('0.0.0', ''), false)
})
