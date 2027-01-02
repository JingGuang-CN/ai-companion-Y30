import React from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'

const remarkPlugins = [remarkGfm]
const components = {
  a: ({ node, href, children, ...rest }) => (
    <a {...rest} href={href} title={href} onClick={(event) => {
      event.preventDefault()
      if (href) window.y30?.openExternal?.(href)
    }}>
      {children}
    </a>
  ),
}

// Keep parser configuration stable when unrelated host state changes.
export default React.memo(function Markdown({ content }) {
  return (
    <div className="md">
      <ReactMarkdown remarkPlugins={remarkPlugins} components={components}>
        {String(content ?? '')}
      </ReactMarkdown>
    </div>
  )
})
