// 空态占位页（票 01）：由 M9 后续票填实的共享占位组件。
export default function PlaceholderPage({
  title,
  description = '占位页 · 由 M9 后续票实现',
}: {
  title: string
  description?: string
}) {
  return (
    <div className="rounded-xl border border-slate-800 bg-slate-900/60 p-6 text-center">
      <p className="text-sm font-medium text-slate-300">{title}</p>
      <p className="mt-1 text-xs text-slate-500">{description}</p>
    </div>
  )
}
