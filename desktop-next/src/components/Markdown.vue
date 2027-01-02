<script>
import { computed, defineComponent, h } from 'vue'
import { markdownTree } from '../markdown-tree.mjs'
export default defineComponent({
  props: { content: { type: String, default: '' } },
  setup(props) {
    const tree = computed(() => markdownTree(props.content))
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
            if (/^https?:\/\//i.test(url || ''))
              window.yoruprism?.openExternal(url)?.catch(() => {})
          },
        },
        tree.value.children.map(render),
      )
  },
})
</script>
