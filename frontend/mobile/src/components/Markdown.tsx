import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'

// AI 产出 markdown 渲染（用户反馈修复：助手回答的 **粗体**/|表格|/列表此前以
// 纯文本裸渲染——m37 截图实证）。react-markdown + remark-gfm（表格/删除线/
// 任务列表），样式走 tailwind 任意变体选择器（DailyPage content_html 同款
// 模式，无 typography 插件依赖）。流式增量可渲染（未闭合标记保形降级）。

export default function Markdown({ children }: { children: string }) {
  return (
    <div className="break-words text-[13px] leading-relaxed text-slate-200 [&_a]:text-sky-400 [&_blockquote]:border-l-2 [&_blockquote]:border-slate-600 [&_blockquote]:pl-2 [&_blockquote]:text-slate-400 [&_code]:rounded [&_code]:bg-slate-800 [&_code]:px-1 [&_code]:py-0.5 [&_code]:text-[11px] [&_h1]:mt-2 [&_h1]:mb-1 [&_h1]:text-[15px] [&_h1]:font-semibold [&_h1]:text-slate-100 [&_h2]:mt-2 [&_h2]:mb-1 [&_h2]:text-[14px] [&_h2]:font-semibold [&_h2]:text-slate-100 [&_h3]:mt-1.5 [&_h3]:mb-1 [&_h3]:text-[13px] [&_h3]:font-medium [&_h3]:text-slate-100 [&_hr]:my-2 [&_hr]:border-slate-800 [&_li]:ml-4 [&_ol]:my-1 [&_ol]:list-decimal [&_p]:my-1 [&_strong]:font-semibold [&_strong]:text-slate-100 [&_table]:my-1.5 [&_table]:w-full [&_table]:text-[11px] [&_td]:border-b [&_td]:border-slate-800 [&_td]:px-1 [&_td]:py-1 [&_th]:border-b [&_th]:border-slate-700 [&_th]:px-1 [&_th]:py-1 [&_th]:text-left [&_th]:font-medium [&_th]:text-slate-400 [&_ul]:my-1 [&_ul]:list-disc">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        components={{
          // antd-mobile Bubble 内 pre 会双滚——代码块保形内联即可
          pre: ({ children }) => <div className="overflow-x-auto">{children}</div>,
        }}
      >
        {children}
      </ReactMarkdown>
    </div>
  )
}
