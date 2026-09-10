// PWA 图标占位生成（票 01）：纯 Node（zlib + 手写 PNG chunk），无额外依赖。
// 产物：public/pwa-192x192.png、public/pwa-512x512.png —— 深蓝底 + 简易 K 线图形。
// 重跑：node scripts/generate-pwa-icons.mjs
import { deflateSync } from 'node:zlib'
import { writeFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, join } from 'node:path'

const BG = [11, 18, 32] // #0b1220（manifest background_color 同色）
const FG = [45, 212, 191] // #2dd4bf（teal，K 线图形）

const CRC_TABLE = new Int32Array(256)
for (let n = 0; n < 256; n++) {
  let c = n
  for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
  CRC_TABLE[n] = c
}

function crc32(buf) {
  let c = 0xffffffff
  for (const b of buf) c = CRC_TABLE[(c ^ b) & 0xff] ^ (c >>> 8)
  return (c ^ 0xffffffff) >>> 0
}

function chunk(type, data) {
  const len = Buffer.alloc(4)
  len.writeUInt32BE(data.length)
  const body = Buffer.concat([Buffer.from(type, 'ascii'), data])
  const crc = Buffer.alloc(4)
  crc.writeUInt32BE(crc32(body))
  return Buffer.concat([len, body, crc])
}

function renderPng(size) {
  const px = Buffer.alloc(size * size * 4)
  const put = (x, y, [r, g, b]) => {
    const i = (y * size + x) * 4
    px[i] = r
    px[i + 1] = g
    px[i + 2] = b
    px[i + 3] = 0xff
  }
  const inRect = (x, y, rx, ry, rw, rh) =>
    x >= rx && x < rx + rw && y >= ry && y < ry + rh

  const unit = size / 48 // 48 单位逻辑画布
  for (let y = 0; y < size; y++) {
    for (let x = 0; x < size; x++) {
      // 简易 K 线：影线（竖条）+ 实体（横宽块），居中偏上
      const wick = { x: 22.5 * unit, y: 10 * unit, w: 3 * unit, h: 28 * unit }
      const body = { x: 14 * unit, y: 17 * unit, w: 20 * unit, h: 12 * unit }
      const hit =
        inRect(x, y, wick.x, wick.y, wick.w, wick.h) ||
        inRect(x, y, body.x, body.y, body.w, body.h)
      put(x, y, hit ? FG : BG)
    }
  }

  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(size, 0)
  ihdr.writeUInt32BE(size, 4)
  ihdr[8] = 8 // bit depth
  ihdr[9] = 6 // color type RGBA
  const raw = Buffer.alloc(size * (size * 4 + 1))
  for (let y = 0; y < size; y++) {
    raw[y * (size * 4 + 1)] = 0 // filter: none
    px.copy(raw, y * (size * 4 + 1) + 1, y * size * 4, (y + 1) * size * 4)
  }
  return Buffer.concat([
    Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]),
    chunk('IHDR', ihdr),
    chunk('IDAT', deflateSync(raw, { level: 9 })),
    chunk('IEND', Buffer.alloc(0)),
  ])
}

const here = dirname(fileURLToPath(import.meta.url))
const outDir = join(here, '..', 'public')
for (const size of [192, 512]) {
  const file = join(outDir, `pwa-${size}x${size}.png`)
  writeFileSync(file, renderPng(size))
  console.log('written', file)
}
