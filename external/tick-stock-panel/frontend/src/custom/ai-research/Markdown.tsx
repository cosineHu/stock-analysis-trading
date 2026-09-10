import { Fragment, type ReactNode } from 'react'

/**
 * 迷你 Markdown 渲染（research 插槽自包含，避免向 vendored 树引依赖）：
 * 覆盖研究助手回复的实际子集——# 标题 / **加粗** / *斜体* / `行内代码` /
 * GFM 表格（| 分隔 + --- 表头分隔行）/ 有序无序列表 / ``` 围栏代码 / --- 分隔线 /
 * 段落。解析为 React 元素直构（无 dangerouslySetInnerHTML，无 HTML 注入面）；
 * 流式增量容忍（未闭合块按既有行降级渲染）。
 */

type Block =
  | { t: 'h'; level: number; text: string }
  | { t: 'p'; text: string }
  | { t: 'table'; head: string[]; rows: string[][] }
  | { t: 'list'; ordered: boolean; items: string[] }
  | { t: 'code'; text: string }
  | { t: 'hr' }

const LIST_RE = /^\s*(?:[-*]|\d+[.)])\s+/

function splitRow(line: string): string[] {
  let s = line.trim()
  if (s.startsWith('|')) s = s.slice(1)
  if (s.endsWith('|')) s = s.slice(0, -1)
  return s.split('|').map((c) => c.trim())
}

function isSepRow(line: string): boolean {
  const s = line.trim()
  if (!s.includes('|')) return false
  const cells = splitRow(s)
  return cells.length > 0 && cells.every((c) => /^:?-{3,}:?$/.test(c))
}

function parse(src: string): Block[] {
  const lines = src.replace(/\r\n?/g, '\n').split('\n')
  const blocks: Block[] = []
  let i = 0
  while (i < lines.length) {
    const line = lines[i]
    if (!line.trim()) {
      i++
      continue
    }
    const fence = /^\s*```/.exec(line)
    if (fence) {
      const body: string[] = []
      i++
      while (i < lines.length && !/^\s*```/.test(lines[i])) {
        body.push(lines[i])
        i++
      }
      i++ // 跳过收尾 ```（未闭合则到文末）
      blocks.push({ t: 'code', text: body.join('\n') })
      continue
    }
    const h = /^(#{1,6})\s+(.*)$/.exec(line)
    if (h) {
      blocks.push({ t: 'h', level: h[1].length, text: h[2] })
      i++
      continue
    }
    if (/^\s*(?:-{3,}|\*{3,}|_{3,})\s*$/.test(line)) {
      blocks.push({ t: 'hr' })
      i++
      continue
    }
    if (line.includes('|') && i + 1 < lines.length && isSepRow(lines[i + 1])) {
      const head = splitRow(line)
      i += 2
      const rows: string[][] = []
      while (i < lines.length && lines[i].trim() && lines[i].includes('|')) {
        rows.push(splitRow(lines[i]))
        i++
      }
      blocks.push({ t: 'table', head, rows })
      continue
    }
    if (LIST_RE.test(line)) {
      const ordered = /^\s*\d/.test(line)
      const items: string[] = []
      while (i < lines.length && LIST_RE.test(lines[i])) {
        items.push(lines[i].replace(/^\s*(?:[-*]|\d+[.)])\s+/, ''))
        i++
        // 缩进续行并入当前条目
        while (
          i < lines.length &&
          lines[i].trim() &&
          !LIST_RE.test(lines[i]) &&
          /^\s{2,}/.test(lines[i])
        ) {
          items[items.length - 1] += ' ' + lines[i].trim()
          i++
        }
      }
      blocks.push({ t: 'list', ordered, items })
      continue
    }
    // 段落：聚合到空行或下一个块起始
    const para = [line]
    i++
    while (
      i < lines.length &&
      lines[i].trim() &&
      !LIST_RE.test(lines[i]) &&
      !/^(#{1,6})\s/.test(lines[i]) &&
      !/^\s*```/.test(lines[i]) &&
      !(
        lines[i].includes('|') &&
        i + 1 < lines.length &&
        isSepRow(lines[i + 1])
      )
    ) {
      para.push(lines[i])
      i++
    }
    blocks.push({ t: 'p', text: para.join('\n') })
  }
  return blocks
}

/** 行内解析：**加粗** / `行内代码` / *斜体*（加粗内允许嵌套行内代码）。 */
function inline(text: string, keyPrefix: string): ReactNode[] {
  const nodes: ReactNode[] = []
  const re = /\*\*([^*]+)\*\*|`([^`]+)`|\*([^*\n]+)\*/g
  let last = 0
  let m: RegExpExecArray | null
  let k = 0
  while ((m = re.exec(text))) {
    if (m.index > last) nodes.push(text.slice(last, m.index))
    const key = `${keyPrefix}-${k++}`
    if (m[1] !== undefined) {
      nodes.push(
        <strong key={key} className="font-semibold">
          {inline(m[1], key)}
        </strong>,
      )
    } else if (m[2] !== undefined) {
      nodes.push(
        <code
          key={key}
          className="rounded border border-border/40 bg-surface/80 px-1 py-px font-mono text-[0.85em]"
        >
          {m[2]}
        </code>,
      )
    } else if (m[3] !== undefined) {
      nodes.push(<em key={key}>{m[3]}</em>)
    }
    last = re.lastIndex
  }
  if (last < text.length) nodes.push(text.slice(last))
  return nodes
}

function renderBlock(block: Block, key: string): ReactNode {
  switch (block.t) {
    case 'h': {
      const cls =
        block.level <= 2
          ? 'text-base font-semibold'
          : block.level === 3
            ? 'text-sm font-semibold'
            : 'text-sm font-medium'
      return (
        <div key={key} className={`mt-2.5 mb-1 first:mt-0 ${cls}`}>
          {inline(block.text, key)}
        </div>
      )
    }
    case 'p':
      return (
        <div key={key} className="my-1 first:mt-0 last:mb-0">
          {block.text.split('\n').map((line, idx, arr) => (
            <Fragment key={idx}>
              {inline(line, `${key}-${idx}`)}
              {idx < arr.length - 1 ? <br /> : null}
            </Fragment>
          ))}
        </div>
      )
    case 'table':
      return (
        <div key={key} className="my-1.5 overflow-x-auto">
          <table className="w-full border-collapse text-xs leading-relaxed">
            <thead>
              <tr className="border-b border-border/60 text-muted">
                {block.head.map((cell, ci) => (
                  <th key={ci} className="px-2 py-1 text-left font-medium whitespace-nowrap">
                    {inline(cell, `${key}-h${ci}`)}
                  </th>
                ))}
              </tr>
            </thead>
            <tbody>
              {block.rows.map((row, ri) => (
                <tr key={ri} className="border-b border-border/30 last:border-b-0">
                  {row.map((cell, ci) => (
                    <td key={ci} className="px-2 py-1 align-top">
                      {inline(cell, `${key}-r${ri}c${ci}`)}
                    </td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )
    case 'list': {
      const items = block.items.map((item, idx) => (
        <li key={idx}>{inline(item, `${key}-li${idx}`)}</li>
      ))
      return block.ordered ? (
        <ol key={key} className="my-1 list-decimal space-y-0.5 pl-5 first:mt-0 last:mb-0">
          {items}
        </ol>
      ) : (
        <ul key={key} className="my-1 list-disc space-y-0.5 pl-5 first:mt-0 last:mb-0">
          {items}
        </ul>
      )
    }
    case 'code':
      return (
        <pre
          key={key}
          className="my-1.5 overflow-x-auto rounded-md border border-border/40 bg-surface/80 p-2 font-mono text-[11px] leading-relaxed"
        >
          {block.text}
        </pre>
      )
    case 'hr':
      return <hr key={key} className="my-2 border-border/40" />
  }
}

export default function Markdown({ text, className }: { text: string; className?: string }) {
  const blocks = parse(text)
  return (
    <div className={`space-y-0.5 ${className ?? ''}`}>
      {blocks.map((b, idx) => renderBlock(b, `mb${idx}`))}
    </div>
  )
}
