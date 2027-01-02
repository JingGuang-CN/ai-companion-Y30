<script setup>
import { computed } from 'vue'
import { Button } from '../ui'
import { useDesktop } from '../composables/desktop'
const props = defineProps({ target: { type: String, required: true } })
const { status, perform } = useDesktop()
const nodes = computed(() => status.value?.slots?.[props.target] || [])
const runAction = (node) =>
  perform(() =>
    window.yoruprism.uiAction({ action: node.action, id: node.id, target: props.target }),
  )
</script>

<template>
  <div v-if="nodes.length" class="ui-slot" :data-target="target">
    <template v-for="node in nodes" :key="node.id">
      <Button v-if="node.type === 'button'" :data-node="node.id" @Click="runAction(node)">{{
        node.text
      }}</Button>
      <span
        v-else-if="node.type === 'badge' || node.type === 'text'"
        :data-node="node.id"
        :class="node.type === 'badge' ? ['badge', node.tone] : 'slot-text'"
        >{{ node.text }}</span
      >
    </template>
  </div>
</template>
