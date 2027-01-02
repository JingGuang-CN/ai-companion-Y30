<script setup>
import { computed, ref, watch } from 'vue'
import { Button, ComboBox, InfoBar, SettingsCard, Slider, TextBox, ToggleSwitch } from '../ui'
import { useDesktop } from '../composables/desktop'
import { formatNumber, t } from '../i18n'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import ServiceUnavailable from '../components/ServiceUnavailable.vue'
const { status, call } = useDesktop()
const memory = computed(() => status.value?.memory)
const items = ref([]),
  results = ref(null),
  query = ref(''),
  content = ref(''),
  type = ref(0),
  importance = ref(0.7)
const searching = ref(false),
  writing = ref(false),
  note = ref(null),
  confirm = ref(null)
const types = ['memory.fact', 'memory.preference', 'memory.event']
const states = ['memory.active', 'memory.dormant', 'memory.over']
const sources = [
  'memory.sourceChat',
  'memory.sourceNotice',
  'memory.sourceCall',
  'memory.sourceSeed',
  'memory.sourceManual',
]
const typeLabels = computed(() => types.map((key) => t(key)))
const decimal = (value) => formatNumber(Number(value || 0), { maximumFractionDigits: 3 })
let loadVersion = 0
async function load() {
  const version = ++loadVersion
  if (!memory.value) {
    items.value = []
    return
  }
  const response = await call('memory', 'listAll')
  if (version === loadVersion && response?.ok) items.value = response.result || []
}
watch(() => JSON.stringify([!!memory.value, memory.value?.stats?.total]), load, { immediate: true })
async function search() {
  if (!query.value.trim() || searching.value) return
  searching.value = true
  const response = await call('memory', 'probe', [query.value.trim(), 5])
  if (response?.ok) results.value = response.result || []
  searching.value = false
}
async function write() {
  if (!content.value.trim() || writing.value) return
  writing.value = true
  const response = await call('memory', 'write', [
    {
      content: content.value.trim(),
      type: Number(type.value),
      importance: Number(importance.value),
    },
  ])
  if (response?.ok && response.result?.id > 0) {
    content.value = ''
    note.value = { key: 'memory.written' }
    await load()
  } else if (response) note.value = { key: 'memory.writeFail' }
  writing.value = false
}
async function remove(id) {
  const response = await call('memory', 'delete', [id])
  if (response?.ok) {
    results.value = results.value?.filter((item) => item.id !== id) ?? null
    await load()
  }
}
async function maintain() {
  const response = await call('memory', 'maintain')
  if (response?.ok) {
    note.value = { key: 'memory.maintained', values: response.result }
    await load()
  }
}
async function clear() {
  if (!(await confirm.value.ask(t('memory.clearConfirm')))) return
  const response = await call('memory', 'clearAll')
  if (response?.ok) {
    results.value = null
    note.value = { key: 'memory.cleared', values: { count: response.result } }
    await load()
  }
}
</script>
<template>
  <ServiceUnavailable v-if="!memory" name="vector-memory" />
  <div v-else class="page-content">
    <InfoBar
      v-if="memory.error"
      Severity="Warning"
      :Title="t('memory.modelError')"
      :Message="memory.error"
      :IsOpen="true"
      :IsClosable="false"
    />
    <InfoBar
      v-else-if="!memory.ready"
      Severity="Informational"
      :Message="t('common.loading')"
      :IsOpen="true"
      :IsClosable="false"
    />
    <div class="stat-grid">
      <div
        v-for="[key, label] in [
          ['total', 'common.total'],
          ['active', 'memory.active'],
          ['dormant', 'memory.dormant'],
          ['over', 'memory.over'],
        ]"
        :key="key"
        class="stat-card"
      >
        <strong>{{ formatNumber(memory.stats?.[key] || 0) }}</strong><span>{{
          key === 'total' ? t(label, { count: memory.stats?.total || 0 }) : t(label)
        }}</span>
      </div>
    </div>
    <SettingsCard
      :Header="t('memory.enable')"
      :Description="t('memory.enableDesc')"
      HeaderIcon="&#xE8F1;"
      ><ToggleSwitch
        :IsOn="memory.enabled"
        :OnContent="t('common.enabled')"
        :OffContent="t('common.disabled')"
        :aria-label="t('memory.enable')"
        @update:IsOn="call('memory', 'updateSettings', [{ enabled: $event }])"
    /></SettingsCard>
    <SettingsCard
      :Header="t('memory.extract')"
      :Description="t('memory.extractDesc')"
      HeaderIcon="&#xE8A5;"
      ><ToggleSwitch
        :IsOn="memory.autoExtract"
        :OnContent="t('common.enabled')"
        :OffContent="t('common.disabled')"
        :aria-label="t('memory.extract')"
        @update:IsOn="call('memory', 'updateSettings', [{ autoExtract: $event }])"
    /></SettingsCard>
    <p v-if="note" class="success-note" role="status">{{ t(note.key, note.values) }}</p>
    <div class="two-column">
      <section class="card">
        <div class="card-heading">
          <h2>{{ t('memory.search') }}</h2>
        </div>
        <form class="inline-form memory-search" @submit.prevent="search">
          <TextBox
            v-model:Text="query"
            :PlaceholderText="t('memory.query')"
            v-bind="{ 'AutomationProperties.Name': t('memory.query') }"
            data-field="memory-query"
          /><Button
            type="submit"
            Style="AccentButtonStyle"
            :IsEnabled="!searching && !!query.trim()"
            >{{ t(searching ? 'common.searching' : 'common.search') }}</Button
          >
        </form>
        <p class="field-note">{{ t('memory.searchHint') }}</p>
        <div v-if="results !== null" class="memory-results">
          <p v-if="!results.length" class="muted">{{ t('common.noResults') }}</p>
          <article v-for="item in results" :key="item.id" class="memory-result">
            <p>{{ item.content }}</p>
            <div class="badges">
              <span class="badge" :class="item.injectable ? 'on' : ''">{{
                t(item.injectable ? 'memory.injectable' : 'memory.below')
              }}</span><span v-if="item.literal" class="badge">{{ t('memory.lexical') }}</span>
            </div>
            <small>{{
              t('memory.sim', { sim: decimal(item.sim), score: decimal(item.score) })
            }}</small>
          </article>
        </div>
      </section>
      <form class="card form-card" @submit.prevent="write">
        <div class="card-heading">
          <h2>{{ t('memory.write') }}</h2>
        </div>
        <TextBox
          v-model:Text="content"
          :AcceptsReturn="true"
          TextWrapping="Wrap"
          MinHeight="88"
          :PlaceholderText="t('memory.content')"
          v-bind="{ 'AutomationProperties.Name': t('memory.content') }"
          data-field="memory-content"
        />
        <div class="field">
          <label>{{ t('memory.type') }}</label><ComboBox
            :ItemsSource="typeLabels"
            v-model:SelectedIndex="type"
            :aria-label="t('memory.type')"
          />
        </div>
        <div class="field">
          <label
            >{{ t('memory.importance') }} <b>{{ decimal(importance) }}</b></label
          ><Slider
            v-model:Value="importance"
            :Minimum="0.05"
            :Maximum="1"
            :StepFrequency="0.05"
            :aria-label="t('memory.importance')"
          />
        </div>
        <div class="card-foot">
          <Button
            type="submit"
            data-action="memory-write"
            Style="AccentButtonStyle"
            :IsEnabled="!!content.trim() && !writing && memory.ready"
            >{{ t(writing ? 'common.saving' : 'memory.writeAction') }}</Button
          >
        </div>
      </form>
    </div>
    <section class="card">
      <div class="card-heading">
        <h2>{{ t('memory.list') }}</h2>
        <div class="actions">
          <Button data-action="memory-maintain" @Click="maintain">{{
            t('memory.maintain')
          }}</Button><Button
            data-action="memory-clear"
            :IsEnabled="!!items.length"
            @Click="clear"
            >{{ t('common.clear') }}</Button
          >
        </div>
      </div>
      <div v-if="!items.length" class="empty-inline">{{ t('common.empty') }}</div>
      <article v-for="item in items" :key="item.id" class="memory-item" :data-memory="item.id">
        <div>
          <div class="badges">
            <span class="badge" :class="item.state === 0 ? 'on' : ''">{{
              t(states[item.state] || states[0])
            }}</span><span class="badge">{{ t(types[item.type] || types[0]) }}</span>
          </div>
          <p>{{ item.content }}</p>
          <small class="muted">{{
            t('memory.meta', {
              weight: decimal(item.imp),
              hits: item.hitCount || 0,
              source: t(sources[item.source] || sources[0]),
            })
          }}</small>
        </div>
        <Button :aria-label="t('common.delete')" @Click="remove(item.id)">{{
          t('common.delete')
        }}</Button>
      </article>
    </section>
    <ConfirmDialog ref="confirm" />
  </div>
</template>
