<script setup>
import { computed, ref, watch } from 'vue'
import { Button, ComboBox, InfoBar, PasswordBox, TextBox } from '../ui'
import { useDesktop } from '../composables/desktop'
import { t } from '../i18n'
import ServiceUnavailable from '../components/ServiceUnavailable.vue'
const { status, updateLlm, perform } = useDesktop()
const llm = computed(() => status.value?.llm)
const apiFormats = ['chat-completions', 'responses']
const formatIndex = ref(0)
const baseUrl = ref(''),
  model = ref(''),
  apiKey = ref(''),
  saving = ref(false),
  testing = ref(false)
const notice = ref(''),
  testResult = ref(null)
watch(
  () => JSON.stringify([llm.value?.baseUrl, llm.value?.model, llm.value?.apiFormat]),
  () => {
    baseUrl.value = llm.value?.baseUrl || ''
    model.value = llm.value?.model || ''
    formatIndex.value = Math.max(0, apiFormats.indexOf(llm.value?.apiFormat))
  },
  { immediate: true },
)
async function saveConfig() {
  if (saving.value) return
  saving.value = true
  notice.value = ''
  testResult.value = null
  const patch = {
    baseUrl: baseUrl.value.trim(),
    model: model.value.trim(),
    apiFormat: apiFormats[formatIndex.value],
  }
  if (apiKey.value.trim()) patch.apiKey = apiKey.value.trim()
  const response = await updateLlm(patch)
  saving.value = false
  if (response?.ok) {
    apiKey.value = ''
    notice.value = 'common.saved'
  }
}
async function testConnection() {
  testing.value = true
  testResult.value = await perform(() => window.yoruprism.llmTest())
  testing.value = false
}
async function clearKey() {
  if ((await updateLlm({ apiKey: '' }))?.ok) {
    apiKey.value = ''
    notice.value = 'api.cleared'
    testResult.value = null
  }
}
</script>
<template>
  <ServiceUnavailable v-if="!llm" name="llm-deepseek" />
  <div v-else class="page-content narrow-content">
    <form class="card form-card" @submit.prevent="saveConfig">
      <div class="card-heading">
        <div>
          <h2>{{ t('api.config') }}</h2>
          <p>{{ t('api.description') }}</p>
        </div>
        <span class="badge accent">{{ llm.model }}</span>
      </div>
      <div class="field">
        <label>{{ t('api.format') }}</label>
        <ComboBox
          :ItemsSource="['Chat Completions', 'Responses']"
          :SelectedIndex="formatIndex"
          @SelectionChanged="(sender) => (formatIndex = sender.SelectedIndex)"
          :aria-label="t('api.format')"
          data-field="api-format"
        />
      </div>
      <p class="field-note">{{ t('api.urlHint') }}</p>
      <TextBox
        v-model:Text="baseUrl"
        class="field"
        data-field="api-base"
        :Header="t('api.url')"
        :PlaceholderText="llm.defaults?.baseUrl"
        :IsSpellCheckEnabled="false"
      />
      <TextBox
        v-model:Text="model"
        class="field"
        data-field="api-model"
        :Header="t('api.model')"
        :PlaceholderText="llm.defaults?.model"
        :IsSpellCheckEnabled="false"
      />
      <PasswordBox
        v-model:Password="apiKey"
        class="field"
        data-field="api-key"
        :Header="t('api.key')"
        :PlaceholderText="llm.hasKey ? t('api.keyHint', { hint: llm.keyHint }) : 'sk-…'"
      />
      <p class="field-note">{{ t('api.storage') }}</p>
      <div class="card-foot">
        <Button
          type="submit"
          data-action="api-save"
          Style="AccentButtonStyle"
          :IsEnabled="!saving"
          >{{ t(saving ? 'common.saving' : 'common.save') }}</Button><Button
          data-action="api-test"
          @Click="testConnection"
          :IsEnabled="!testing"
          >{{ t(testing ? 'api.testing' : 'api.test') }}</Button
        ><Button
          v-if="llm.hasKey && llm.keySource === 'saved'"
          data-action="api-clear"
          @Click="clearKey"
          >{{ t('api.clear') }}</Button
        ><span v-if="notice" class="success-note">{{ t(notice) }}</span>
      </div>
      <InfoBar
        v-if="testResult"
        class="test-result"
        :Severity="testResult.ok ? 'Success' : 'Error'"
        :IsOpen="true"
        :IsClosable="false"
        :Message="
          testResult.ok
            ? t('api.success', {
                model: testResult.model,
                ms: testResult.latencyMs,
                reply: testResult.reply || '',
              })
            : t('api.failure', { error: testResult.error, ms: testResult.latencyMs })
        "
      />
    </form>
  </div>
</template>
