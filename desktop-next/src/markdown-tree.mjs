import { unified } from 'unified'
import remarkParse from 'remark-parse'
import remarkGfm from 'remark-gfm'
import remarkRehype from 'remark-rehype'

const processor = unified().use(remarkParse).use(remarkGfm).use(remarkRehype)
// 只将 Markdown 语法树转换成元素，不启用原始 HTML，也不执行消息中的事件属性。
const tags = new Set(
  'p br hr h1 h2 h3 h4 h5 h6 strong em del blockquote pre code ul ol li table thead tbody tr th td a img input'.split(
    ' ',
  ),
)
export function safeUrl(value) {
  const url = String(value || '').trim()
  return /^https?:\/\//i.test(url) ? url : undefined
}
export function markdownTree(content) {
  function clean(node) {
    if (node.type === 'text') return { text: node.value }
    if (node.type !== 'root' && (node.type !== 'element' || !tags.has(node.tagName))) return null
    const props = {}
    const original = node.properties || {}
    if (node.tagName === 'a') {
      props.href = safeUrl(original.href)
      props.title = original.title
    }
    if (node.tagName === 'img') {
      props.src = safeUrl(original.src)
      props.alt = original.alt || ''
      props.loading = 'lazy'
    }
    if (node.tagName === 'code' && original.className)
      props.class = original.className.filter((c) => /^language-[\w-]+$/.test(c)).join(' ')
    if (node.tagName === 'ol' && original.start) props.start = Number(original.start)
    if (node.tagName === 'input')
      Object.assign(props, { type: 'checkbox', disabled: true, checked: !!original.checked })
    if (node.tagName === 'th' || node.tagName === 'td')
      if (['left', 'center', 'right'].includes(original.align))
        props.style = { textAlign: original.align }
    return {
      tag: node.tagName || 'div',
      props,
      children: (node.children || []).map(clean).filter(Boolean),
    }
  }
  return clean(processor.runSync(processor.parse(String(content ?? ''))))
}
