<script setup>
import { nextTick, ref } from 'vue'
import { ContentDialog } from '../ui'
import { t } from '../i18n'
const dialog = ref(null)
const title = ref('')
const message = ref('')
async function ask(text, heading = t('common.confirmTitle')) {
  title.value = heading
  message.value = text
  await nextTick()
  return (await dialog.value.ShowAsync()) === 'Primary'
}
defineExpose({ ask })
</script>
<template>
  <ContentDialog
    ref="dialog"
    :Title="title"
    :PrimaryButtonText="t('common.confirm')"
    :CloseButtonText="t('common.cancel')"
    DefaultButton="Close"
  >
    <p>{{ message }}</p>
  </ContentDialog>
</template>
