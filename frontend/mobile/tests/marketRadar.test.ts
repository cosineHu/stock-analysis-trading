import test from 'node:test'
import assert from 'node:assert/strict'

import { gaugeArc, radarGeometry, scoreTone, RADAR_VIEW } from '../src/lib/marketRadar.ts'

// M67 市场体检几何——镜像 vendor EmotionRadar（起点 -90°、0-100 夹取、三档网格、
// 标签半径 maxR+27）+ 半圆温度仪表弧 + scoreColor 分档。锁几何不变量。

const { cx, cy, maxR, labelR } = RADAR_VIEW

test('雷达：首维顶点在正上方（-90° 起点，vendor 同款）', () => {
  const g = radarGeometry([
    { key: 'index', label: '指数', value: 100 },
    { key: 'profit', label: '赚钱', value: 0 },
    { key: 'money', label: '量能', value: 50 },
    { key: 'speculation', label: '投机', value: 50 },
    { key: 'resilience', label: '抗跌', value: 50 },
    { key: 'mainline', label: '主线', value: 50 },
  ])
  assert.ok(g)
  const first = g.points[0]
  assert.equal(first.x, cx) // cos(-90°)=0
  assert.equal(first.y, cy - maxR) // 顶点
  // 数据多边形 6 顶点
  assert.equal(g.polygon.split(' ').length, 6)
  // 三档网格（1/0.66/0.33）
  assert.equal(g.gridPolygons.length, 3)
})

test('雷达：value 夹取 [0,100]（负值压到中心、超界压到外圈）', () => {
  const g = radarGeometry([
    { key: 'a', label: 'A', value: -20 },
    { key: 'b', label: 'B', value: 180 },
    { key: 'c', label: 'C', value: 50 },
    { key: 'd', label: 'D', value: 50 },
  ])
  assert.ok(g)
  const [a, b] = g.points
  // -20 → 0 → 顶点在中心
  assert.ok(Math.hypot(a.x - cx, a.y - cy) < 1e-9)
  // 180 → 100 → 顶点在最大半径
  assert.ok(Math.abs(Math.hypot(b.x - cx, b.y - cy) - maxR) < 1e-9)
})

test('雷达：标签半径 = maxR + 27（vendor 同款）', () => {
  const g = radarGeometry([
    { key: 'x', label: 'X', value: 80 },
    { key: 'y', label: 'Y', value: 20 },
  ])
  assert.ok(g)
  for (const p of g.points) {
    assert.ok(Math.abs(Math.hypot(p.lx - cx, p.ly - cy) - labelR) < 1e-9)
    assert.ok(Math.abs(Math.hypot(p.gx - cx, p.gy - cy) - maxR) < 1e-9)
  }
})

test('雷达：空数组 → null（不渲染不造形）', () => {
  assert.equal(radarGeometry([]), null)
})

test('仪表弧：满分 = 左端到右端的完整半圆', () => {
  const r = 46
  const d = gaugeArc(100, r, cx, cy)
  // 起点 = 左端 (cx-r, cy)，终点 = 右端 (cx+r, cy)
  assert.ok(d.startsWith(`M ${(cx - r).toFixed(2)} ${cy.toFixed(2)}`))
  assert.ok(d.endsWith(`${(cx + r).toFixed(2)} ${cy.toFixed(2)}`))
  assert.ok(d.includes('A 46 46 0 0 1 '))
})

test('仪表弧：半分 = 顶部收弧；零分/缺料 = 空串不渲染', () => {
  const r = 46
  const d50 = gaugeArc(50, r, cx, cy)
  assert.ok(d50.includes('A 46 46 0 0 1 '))
  // 50 分终点 = 顶点 (cx, cy-r)
  assert.ok(d50.endsWith(`${cx.toFixed(2)} ${(cy - r).toFixed(2)}`))
  assert.equal(gaugeArc(0, r, cx, cy), '')
  assert.equal(gaugeArc(null, r, cx, cy), '')
  assert.equal(gaugeArc(undefined, r, cx, cy), '')
  assert.equal(gaugeArc(Number.NaN, r, cx, cy), '')
})

test('仪表弧：full=true 恒画满 180°（背景轨道）', () => {
  const d = gaugeArc(5, 46, cx, cy, true)
  assert.ok(d.endsWith(`${(cx + 46).toFixed(2)} ${cy.toFixed(2)}`))
})

test('仪表弧：超界分数夹取（150 → 满弧，-10 → 空串）', () => {
  const d = gaugeArc(150, 46, cx, cy)
  assert.ok(d.endsWith(`${(cx + 46).toFixed(2)} ${cy.toFixed(2)}`))
  assert.equal(gaugeArc(-10, 46, cx, cy), '')
})

test('scoreTone：vendor scoreColor 五档边界（红强绿弱）+ 缺料灰', () => {
  assert.equal(scoreTone(70), '#F04438')
  assert.equal(scoreTone(55), '#FB923C')
  assert.equal(scoreTone(45), '#F59E0B')
  assert.equal(scoreTone(30), '#84CC16')
  assert.equal(scoreTone(29), '#12B76A')
  assert.equal(scoreTone(100), '#F04438')
  assert.equal(scoreTone(null), '#64748b')
  assert.equal(scoreTone(undefined), '#64748b')
})
