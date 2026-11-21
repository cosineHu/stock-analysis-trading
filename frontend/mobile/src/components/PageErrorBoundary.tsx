import { Component, type ErrorInfo, type ReactNode } from 'react'
import { Link } from 'react-router-dom'
import { RotateCcw, TriangleAlert } from 'lucide-react'

interface Props {
  children: ReactNode
}

interface State {
  error: Error | null
}

/**
 * 页面级错误边界（M47，市面 App 标配补齐）：任一页面渲染抛错时给「重试 /
 * 返回市场 / 技术详情」三出口，而不是整页白屏只能杀 App 重开。
 *
 * <p>设计取舍：边界包在**每个页面**（App.tsx 的 el()）而非壳外层——单页
 * 崩溃时 TabBar 仍在，用户可切走；且 error 状态随页面卸载自然消失。
 * 重试通过清空 error 让 children 重新挂载（对渲染期错误有效）；模块 import
 * 失败（lazy chunk 404）React 会缓存 rejected promise，重试不会重新下载
 * ——这种场景给「返回市场」出口如实兜底。
 *
 * <p>边界只捕获渲染/生命周期错误；事件处理器内的异常须由调用方自行 catch
 * （本仓 API 层已统一抛 ApiError 并由页面 Toast 呈现，不依赖此边界）。
 */
export default class PageErrorBoundary extends Component<Props, State> {
  state: State = { error: null }

  static getDerivedStateFromError(error: Error): State {
    return { error }
  }

  componentDidCatch(error: Error, info: ErrorInfo): void {
    // 诊断留痕（不吞错）：后续可接上报通道；componentStack 定位到具体子组件
    console.error('[mobile] page render error:', error, info.componentStack)
  }

  private retry = (): void => {
    this.setState({ error: null })
  }

  render(): ReactNode {
    const { error } = this.state
    if (error === null) return this.props.children
    return (
      <div className="mx-3 my-6 rounded-xl border border-rose-500/30 bg-rose-500/10 p-4">
        <div className="flex items-center gap-2 text-rose-400">
          <TriangleAlert className="h-4 w-4 shrink-0" />
          <p className="text-sm font-medium">页面加载失败</p>
        </div>
        <p className="mt-2 break-words text-xs text-rose-300/80">
          {error.message || '未知渲染错误'}
        </p>
        <details className="mt-2 text-[10px] text-slate-500">
          <summary className="cursor-pointer">技术详情（供反馈用）</summary>
          <pre className="mt-1 max-h-32 overflow-auto whitespace-pre-wrap break-all">
            {(error.stack ?? '').split('\n').slice(0, 8).join('\n')}
          </pre>
        </details>
        <div className="mt-3 flex gap-2">
          <button
            type="button"
            onClick={this.retry}
            className="flex items-center gap-1 rounded-lg border border-rose-500/40 px-3 py-1.5 text-xs text-rose-300 active:bg-rose-500/15"
          >
            <RotateCcw className="h-3 w-3" /> 重试
          </button>
          <Link
            to="/"
            className="rounded-lg border border-slate-700 px-3 py-1.5 text-xs text-slate-400 active:bg-slate-800"
          >
            返回市场
          </Link>
        </div>
      </div>
    )
  }
}
