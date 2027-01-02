<script setup>
import { computed, ref, watch } from 'vue'
import { Button, TextBox } from '../ui'
import { useDesktop } from '../composables/desktop'
import { locale, t } from '../i18n'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import ServiceUnavailable from '../components/ServiceUnavailable.vue'
const { status, call } = useDesktop()
const info = computed(() => status.value?.prompts)
const items = ref([]),
  drafts = ref({}),
  busyKey = ref(''),
  note = ref(''),
  confirm = ref(null)
const groups = computed(() => [...new Set(items.value.map((item) => item.group))])
const groupNames = {
  主助手: 'prompts.groupAgent',
  记忆: 'prompts.groupMemory',
  工具: 'prompts.groupTools',
  语音: 'prompts.groupVoice',
}
function title(item) {
  return locale.value === 'en-US'
    ? t('promptTitle.' + item.key) === 'promptTitle.' + item.key
      ? item.title
      : t('promptTitle.' + item.key)
    : item.title
}
function description(item) {
  const key = 'promptNote.' + item.key
  return locale.value === 'en-US' && t(key) !== key ? t(key) : item.note
}
function groupTitle(group) {
  return groupNames[group] ? t(groupNames[group]) : group
}
const draftOf = (item) => drafts.value[item.key] ?? item.text
let loadingVersion = 0
async function load() {
  const version = ++loadingVersion
  if (!info.value) {
    items.value = []
    return
  }
  const res = await call('prompts', 'list')
  if (res?.ok && version === loadingVersion) items.value = res.result || []
}
watch(
  () =>
    JSON.stringify([!!info.value, info.value?.total, info.value?.customized, info.value?.readonly]),
  load,
  { immediate: true },
)
async function mutate(method, args, key) {
  if (busyKey.value) return
  busyKey.value = key
  note.value = ''
  const res = await call('prompts', method, args)
  if (res?.ok) {
    if (method === 'resetAll') drafts.value = {}
    else delete drafts.value[key]
    note.value = method === 'set' ? 'common.saved' : 'common.resetDone'
    await load()
  }
  busyKey.value = ''
}
async function resetAll() {
  if (await confirm.value.ask(t('prompts.resetConfirm'))) await mutate('resetAll', [], '*')
}
</script>
<template>
  <ServiceUnavailable v-if="!info" name="prompts" />
  <div v-else class="page-content">
    <div class="section-toolbar">
      <p>{{ t('prompts.description') }}</p>
      <Button
        data-action="prompts-reset-all"
        :IsEnabled="!!info.customized && !busyKey"
        @Click="resetAll"
        >{{ t('common.resetAll') }}</Button
      >
    </div>
    <div class="badges section-badges">
      <span class="badge">{{ t('common.total', { count: info.total }) }}</span><span
        class="badge accent"
        >{{ t('common.customized') }} {{ info.customized }}</span
      ><span class="badge">{{ t('common.readonly') }} {{ info.readonly }}</span>
    </div>
    <p v-if="note" class="success-note" role="status">{{ t(note) }}</p>
    <section v-for="group in groups" :key="group" class="prompt-group">
      <h2 class="section-title">{{ groupTitle(group) }}</h2>
      <article
        v-for="item in items.filter((entry) => entry.group === group)"
        :key="item.key"
        class="card prompt-card"
        :data-prompt="item.key"
      >
        <div class="card-heading">
          <div>
            <h3>{{ title(item) }}</h3>
            <code class="prompt-key">{{ item.key }}</code>
          </div>
          <div class="badges">
            <span class="badge" :class="item.readonly ? 'accent' : ''">{{
              t(item.readonly ? 'common.readonly' : 'common.builtin')
            }}</span><span v-if="item.customized" class="badge warn">{{
              t('common.customized')
            }}</span>
          </div>
        </div>
        <p v-if="description(item)" class="field-note">{{ description(item) }}</p>
        <p v-if="item.vars?.length" class="field-note">
          {{ t('prompts.variables') }}
          <code v-for="variable in item.vars" :key="variable"
            ><span v-text="'{' + '{' + variable + '}' + '}'"></span>
          </code>
        </p>
        <TextBox
          class="prompt-text"
          :Text="draftOf(item)"
          :IsReadOnly="item.readonly"
          :AcceptsReturn="true"
          TextWrapping="Wrap"
          :IsSpellCheckEnabled="false"
          :ShowDeleteButton="false"
          :MinHeight="120"
          :MaxHeight="340"
          v-bind="{ 'AutomationProperties.Name': title(item) }"
          @update:Text="drafts[item.key] = $event"
        />
        <div class="card-foot">
          <template v-if="!item.readonly"
            ><Button
              data-action="prompt-save"
              Style="AccentButtonStyle"
              :IsEnabled="draftOf(item) !== item.text && !busyKey"
              @Click="mutate('set', [item.key, draftOf(item)], item.key)"
              >{{ t(busyKey === item.key ? 'common.saving' : 'common.save') }}</Button
            ><Button
              :IsEnabled="item.customized && !busyKey"
              @Click="mutate('reset', [item.key], item.key)"
              >{{ t('common.reset') }}</Button
            ></template
          ><span class="field-note">{{ t('common.chars', { count: draftOf(item).length }) }}</span>
        </div>
      </article>
    </section>
    <ConfirmDialog ref="confirm" />
  </div>
</template>
