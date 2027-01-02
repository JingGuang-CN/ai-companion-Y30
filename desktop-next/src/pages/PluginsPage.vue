<script setup>
import { ref } from 'vue'
import { SettingsCard, ToggleSwitch } from '../ui'
import { useDesktop } from '../composables/desktop'
import { t } from '../i18n'
const { plugins, toggle } = useDesktop()
const pendingIds = ref(new Set())
const stateLabel = (plugin) =>
  !plugin.wanted
    ? 'common.disabled'
    : ['plugins.waiting', 'plugins.starting', 'plugins.running', 'plugins.failed'][plugin.state] ||
      'plugins.waiting'
async function change(plugin, enabled) {
  if (pendingIds.value.has(plugin.id)) return
  pendingIds.value.add(plugin.id)
  try {
    await toggle(plugin.id, enabled)
  } finally {
    pendingIds.value.delete(plugin.id)
  }
}
</script>
<template>
  <div class="page-content">
    <p class="section-note">{{ t('plugins.description') }}</p>
    <div class="plugin-list">
      <SettingsCard
        v-for="plugin in plugins"
        :key="plugin.id"
        class="plugin-card"
        :class="{ disabled: !plugin.wanted }"
        :data-plugin="plugin.id"
        :Header="plugin.name.replace('@yoruprism/', '')"
        :Description="'v' + plugin.version"
        HeaderIcon="&#xE74C;"
        ><span class="badge" :class="plugin.state === 2 ? 'on' : plugin.wanted ? 'warn' : ''">{{
          t(stateLabel(plugin))
        }}</span
        ><ToggleSwitch
          :IsOn="plugin.wanted"
          :IsEnabled="!pendingIds.has(plugin.id)"
          :OnContent="t('common.enabled')"
          :OffContent="t('common.disabled')"
          :aria-label="t('plugins.toggle', { name: plugin.id })"
          @update:IsOn="change(plugin, $event)"
      /></SettingsCard>
    </div>
  </div>
</template>
