// 市场体检 SVG 几何（M67）——市场页情绪雷达/温度仪表盘共用的纯函数层
// （无 DOM 依赖，node:test 直测）。几何语义镜像桌面 vendor EmotionRadar
//（external/tick-stock-panel widgets.tsx：起点 -90°、0-100 夹取、三档网格、
// 标签半径 maxR+27）；scoreTone 镜像 vendor scoreColor 的 A 股红强绿弱分档。

export interface RadarDim {
  key: string
  label: string
  value: number
}

export interface RadarPoint {
  key: string
  label: string
  /** 数据顶点（夹取后） */
  x: number
  y: number
  /** 标签锚点 */
  lx: number
  ly: number
  /** 网格辐条端点 */
  gx: number
  gy: number
}

export interface RadarGeometry {
  points: RadarPoint[]
  /** 三档网格多边形 points 串（1 / 0.66 / 0.33，vendor 同款） */
  gridPolygons: string[]
  /** 数据多边形 points 串 */
  polygon: string
}

const SIZE = 240
const MAX_R = 78
const LABEL_R = MAX_R + 27

/**
 * 六维雷达几何。dims 空 → null（不渲染不造形）；value 夹取 [0,100]
 *（vendor 同款 Math.max/min），负值/超界如实压边不炸。
 */
export function radarGeometry(dims: readonly RadarDim[]): RadarGeometry | null {
  if (!dims.length) return null
  const cx = SIZE / 2
  const cy = SIZE / 2
  const points = dims.map((r, i) => {
    const angle = -Math.PI / 2 + (i * 2 * Math.PI) / dims.length
    const radius = (MAX_R * Math.max(0, Math.min(100, r.value))) / 100
    return {
      key: r.key,
      label: r.label,
      x: cx + Math.cos(angle) * radius,
      y: cy + Math.sin(angle) * radius,
      lx: cx + Math.cos(angle) * LABEL_R,
      ly: cy + Math.sin(angle) * LABEL_R,
      gx: cx + Math.cos(angle) * MAX_R,
      gy: cy + Math.sin(angle) * MAX_R,
    }
  })
  const gridPolygons = [1, 0.66, 0.33].map(level =>
    dims
      .map((_, i) => {
        const angle = -Math.PI / 2 + (i * 2 * Math.PI) / dims.length
        const r = MAX_R * level
        return `${cx + Math.cos(angle) * r},${cy + Math.sin(angle) * r}`
      })
      .join(' '),
  )
  return { points, gridPolygons, polygon: points.map(p => `${p.x},${p.y}`).join(' ') }
}

/** 雷达画布尺寸/中心/半径（组件与单测共用常量）。 */
export const RADAR_VIEW = { size: SIZE, cx: SIZE / 2, cy: SIZE / 2, maxR: MAX_R, labelR: LABEL_R }

/**
 * 半圆温度仪表弧（0-100 → 左端经顶到右端的 180° 弧，SVG y 向下坐标系）。
 * 返回 path d 串；score 缺料/夹取后 0 弧长 <0.5° 返回 ''（零弧不渲染）。
 * full=true 画满 180° 背景轨道弧。
 */
export function gaugeArc(score: number | null | undefined, r: number, cx: number, cy: number, full = false): string {
  const v = full ? 100 : Math.max(0, Math.min(100, score ?? 0))
  if (!Number.isFinite(v)) return ''
  // 屏幕坐标：θ 从 180°（左）降到 0°（右），y = cy - r·sinθ（y 向下取负正弦）
  const startAngle = 180
  const endAngle = 180 - (v / 100) * 180
  const px = (deg: number) => cx + r * Math.cos((deg * Math.PI) / 180)
  const py = (deg: number) => cy - r * Math.sin((deg * Math.PI) / 180)
  const x1 = px(startAngle)
  const y1 = py(startAngle)
  const x2 = px(endAngle)
  const y2 = py(endAngle)
  const span = startAngle - endAngle
  if (span < 0.5) return ''
  // 左→顶→右在屏幕上是顺时针（y 向下）→ sweep=1；≤180° → large-arc=0
  return `M ${x1.toFixed(2)} ${y1.toFixed(2)} A ${r} ${r} 0 0 1 ${x2.toFixed(2)} ${y2.toFixed(2)}`
}

/**
 * 情绪分档色（镜像 vendor scoreColor：A股惯例 强势=红 弱势=绿）。
 * 缺料 → 中性灰。100 分档边界：70 红 / 55 橙 / 45 琥珀 / 30 青柠 / 其余绿。
 */
export function scoreTone(score: number | null | undefined): string {
  if (score == null || !Number.isFinite(score)) return '#64748b'
  if (score >= 70) return '#F04438'
  if (score >= 55) return '#FB923C'
  if (score >= 45) return '#F59E0B'
  if (score >= 30) return '#84CC16'
  return '#12B76A'
}
