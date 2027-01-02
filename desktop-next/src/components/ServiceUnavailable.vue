<script setup>
import { Button, SymbolIcon } from '../ui'
import { useDesktop } from '../composables/desktop'
import { t } from '../i18n'
defineProps({ name: String })
const { page } = useDesktop()
</script>
<template>
  <div class="empty-state service-empty">
    <SymbolIcon Symbol="Repair" FontSize="36" />
    <h2>{{ t('common.unavailable') }}</h2>
    <p>{{ t('common.pluginMissing', { name }) }}</p>
    <Button @Click="page = 'plugins'">{{ t('common.openPlugins') }}</Button>
  </div>
</template>
