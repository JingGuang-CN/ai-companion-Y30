// 对话气泡的 Markdown 渲染：react-markdown + GFM（表格 / 删除线 / 任务列表），
// 默认转义原始 HTML 不执行；链接点击交给系统浏览器打开，不把 Electron 窗口带走。
import React from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'

export default function Markdown({ content }) {
  return (
    <div className="md">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        components={{
          a: ({ node, href, children, ...rest }) => (
            <a
              {...rest}
              href={href}
              title={href}
              onClick={(e) => {
                e.preventDefault()
                if (href) window.y30?.openExternal?.(href)
              }}
            >
              {children}
            </a>
          ),
        }}
      >
        {String(content ?? '')}
      </ReactMarkdown>
    </div>
  )
}
