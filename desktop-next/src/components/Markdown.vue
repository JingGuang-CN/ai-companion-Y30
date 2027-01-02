<script>
import { defineComponent, h } from 'vue'
import { markdownTree } from '../markdown-tree.mjs'
export default defineComponent({
  props: { content: { type: String, default: '' } },
  setup(props) {
    function render(node) {
      if ('text' in node) return node.text
      return h(node.tag, node.props, node.children.map(render))
    }
    return () =>
      h(
        'div',
        {
          class: 'md',
          onClick(event) {
            const anchor = event.target.closest('a')
            if (!anchor) return
            event.preventDefault()
            const url = anchor.getAttribute('href')
            if (/^https?:\/\//i.test(url || '')) window.y30?.openExternal(url)?.catch(() => {})
          },
        },
        markdownTree(props.content).children.map(render),
      )
  },
})
</script>
