import { Component, type ErrorInfo, type ReactNode } from 'react'

interface Props {
  extensionId: string
  children: ReactNode
  compact?: boolean
}

interface State {
  failed: boolean
}

export class ExtensionBoundary extends Component<Props, State> {
  state: State = { failed: false }

  static getDerivedStateFromError(): State {
    return { failed: true }
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error(`扩展 ${this.props.extensionId} 渲染失败`, error, info)
  }

  render() {
    if (!this.state.failed) return this.props.children
    if (this.props.compact) return null
    // 重试（用户反馈 2026-09-13：瞬态失败——后端/前端不可达窗口期的 chunk 加载或
    // 渲染抛错——原来钉死在本态，无恢复路径）：重置错误态重挂载子树
    return (
      <div className="rounded border border-danger/30 bg-danger/5 px-3 py-2 text-xs text-danger">
        扩展 {this.props.extensionId} 暂时不可用
        <button
          type="button"
          onClick={() => this.setState({ failed: false })}
          className="ml-2 rounded border border-danger/40 px-1.5 py-0.5 text-[10px] text-danger hover:bg-danger/10 transition-colors"
        >
          重试
        </button>
      </div>
    )
  }
}
