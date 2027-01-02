<script setup>
import { computed, ref, watch } from 'vue'
import { Button, ComboBox, InfoBar, SettingsCard, Slider, TextBox, ToggleSwitch } from '../ui'
import { useDesktop } from '../composables/desktop'
import { formatDuration, formatNumber, locale, t } from '../i18n'
import { translate } from '../i18n/messages.mjs'
import ConfirmDialog from '../components/ConfirmDialog.vue'
import ServiceUnavailable from '../components/ServiceUnavailable.vue'
const { status, call, playAudio, stopAudio } = useDesktop()
const tts = computed(() => status.value?.tts)
const engines = computed(() => tts.value?.engines || [])
const selectedId = ref(''),
  draft = ref(null),
  saving = ref(false),
  speaking = ref(false),
  modelActing = ref(false)
const previewText = ref(t('voice.defaultPreview')),
  lastSpeech = ref(null),
  note = ref(null),
  confirm = ref(null)
const selected = computed(() => engines.value.find((engine) => engine.id === selectedId.value))
const selectedIndex = computed({
  get: () => engines.value.findIndex((engine) => engine.id === selectedId.value),
  set: (index) => {
    selectedId.value = engines.value[index]?.id || ''
  },
})
const languages = computed(() => tts.value?.languages || ['Chinese', 'English', 'Japanese'])
const languageLabels = computed(() =>
  languages.value.map((language) => t('voice.language.' + language)),
)
watch(locale, (next, previous) => {
  if (previewText.value === translate(previous, 'voice.defaultPreview'))
    previewText.value = t('voice.defaultPreview')
})
const languageIndex = computed({
  get: () => languages.value.indexOf(draft.value?.language),
  set: (index) => {
    if (draft.value) draft.value.language = languages.value[index]
  },
})
const busy = computed(() => !!tts.value?.model?.busy || modelActing.value)
const canSpeak = computed(
  () =>
    !!tts.value?.enabled &&
    tts.value?.model?.state === 'loaded' &&
    tts.value?.defaults?.loadedMatches &&
    !busy.value,
)
const fields = ['name', 'character', 'modelDir', 'refAudioPath', 'refAudioText']
watch(
  engines,
  () => {
    if (!selected.value) selectedId.value = tts.value?.activeEngine || engines.value[0]?.id || ''
  },
  { immediate: true },
)
watch(
  () => JSON.stringify(selected.value),
  () => {
    const engine = selected.value
    draft.value = engine
      ? Object.fromEntries([...fields, 'language'].map((key) => [key, engine[key] || '']))
      : null
  },
  { immediate: true },
)
const updateTtsSettings = (patch) => call('tts', 'updateSettings', [patch])
async function modelAction(method) {
  if (busy.value) return
  modelActing.value = true
  note.value = ''
  stopAudio()
  lastSpeech.value = null
  await call('tts', method)
  modelActing.value = false
}
async function saveEngine() {
  if (!selected.value || saving.value) return
  saving.value = true
  const result = await call('tts', 'upsertEngine', [{ id: selectedId.value, ...draft.value }])
  if (result?.ok) note.value = { key: 'common.saved' }
  saving.value = false
}
async function addEngine() {
  const usedIds = new Set(engines.value.map((engine) => engine.id))
  let suffix = engines.value.length + 1
  while (usedIds.has('engine-' + suffix)) suffix++
  const baseEngine =
    engines.value.find((engine) => engine.id === tts.value.activeEngine) || engines.value[0]
  const id = 'engine-' + suffix
  const result = await call('tts', 'upsertEngine', [
    { ...baseEngine, id, name: t('voice.newEngine', { n: suffix }) },
  ])
  if (result?.ok) selectedId.value = id
}
async function removeEngine() {
  if (
    !selected.value ||
    !(await confirm.value.ask(t('voice.removeConfirm', { name: selected.value.name })))
  )
    return
  await call('tts', 'removeEngine', [selectedId.value])
}
async function preview() {
  if (!canSpeak.value || speaking.value || !previewText.value.trim()) return
  speaking.value = true
  lastSpeech.value = null
  const result = await call('tts', 'speak', [previewText.value.trim(), { cache: true }])
  if (result?.result?.audio) {
    lastSpeech.value = result.result
    await playAudio(result.result.audio)
  }
  speaking.value = false
}
async function clearAudio() {
  if (!(await confirm.value.ask(t('voice.clearConfirm')))) return
  stopAudio()
  const result = await call('tts', 'clearAudio')
  if (result?.ok)
    note.value = {
      key: 'voice.cleared',
      values: { removed: result.result?.removed || 0, failed: result.result?.failed || 0 },
    }
}
</script>
<template>
  <ServiceUnavailable v-if="!tts" name="tts" />
  <div v-else class="page-content">
    <section class="card">
      <div class="card-heading">
        <div>
          <h2>{{ t('voice.worker') }}</h2>
          <p>{{ t('voice.workerDesc') }}</p>
        </div>
        <div class="badges">
          <span class="badge" :class="tts.python?.state === 'ready' ? 'on' : 'warn'"
            >Python · {{ t('voice.' + (tts.python?.state || 'idle')) }}</span
          ><span class="badge" :class="tts.model?.state === 'loaded' ? 'on' : ''"
            >{{ t('voice.model') }} · {{ t('voice.' + (tts.model?.state || 'unloaded')) }}</span
          >
        </div>
      </div>
      <InfoBar
        v-if="tts.model?.error || tts.python?.error"
        Severity="Warning"
        :Message="tts.model?.error || tts.python?.error"
        :IsOpen="true"
        :IsClosable="false"
      />
      <div class="card-foot">
        <Button
          Style="AccentButtonStyle"
          data-tts="start-tts"
          :IsEnabled="!busy && tts.model?.state !== 'loaded'"
          @Click="modelAction('startModel')"
          >{{ t('voice.start') }}</Button><Button
          data-tts="close-tts"
          :IsEnabled="!busy && tts.model?.state !== 'unloaded'"
          @Click="modelAction('stopModel')"
          >{{ t('voice.stop') }}</Button
        ><span class="field-note">{{ t('voice.restarted') }}</span>
      </div>
    </section>
    <SettingsCard
      :Header="t('voice.enable')"
      :Description="t('voice.enableDesc')"
      HeaderIcon="&#xE767;"
      ><ToggleSwitch
        :IsOn="tts.enabled"
        :OnContent="t('common.enabled')"
        :OffContent="t('common.disabled')"
        :aria-label="t('voice.enable')"
        data-tts="enabled"
        @update:IsOn="updateTtsSettings({ enabled: $event })"
    /></SettingsCard>
    <SettingsCard
      :Header="t('voice.autoplay')"
      :Description="t('voice.autoplayDesc')"
      HeaderIcon="&#xE768;"
      ><ToggleSwitch
        :IsOn="tts.autoPlay"
        :OnContent="t('common.enabled')"
        :OffContent="t('common.disabled')"
        :aria-label="t('voice.autoplay')"
        data-tts="autoplay"
        @update:IsOn="updateTtsSettings({ autoPlay: $event })"
    /></SettingsCard>
    <div class="two-column">
      <section class="card">
        <div class="card-heading">
          <h2>{{ t('voice.probability') }}</h2>
          <span class="badge">{{ formatNumber(tts.voiceProb, { style: 'percent' }) }}</span>
        </div>
        <Slider
          :Value="tts.voiceProb"
          :Minimum="0"
          :Maximum="1"
          :StepFrequency="0.05"
          :aria-label="t('voice.probability')"
          @update:Value="updateTtsSettings({ voiceProb: $event })"
        />
      </section>
      <section class="card">
        <div class="card-heading">
          <h2>{{ t('voice.rate') }}</h2>
          <span class="badge">{{ formatNumber(tts.playbackRate) }}×</span>
        </div>
        <Slider
          :Value="tts.playbackRate"
          :Minimum="0.5"
          :Maximum="2"
          :StepFrequency="0.1"
          :aria-label="t('voice.rate')"
          @update:Value="updateTtsSettings({ playbackRate: $event })"
        />
      </section>
    </div>
    <p v-if="note" class="success-note" role="status">{{ t(note.key, note.values) }}</p>
    <section class="card">
      <div class="card-heading">
        <h2>{{ t('voice.engines') }}</h2>
        <div class="actions">
          <Button data-tts="add-engine" @Click="addEngine">{{
            t('voice.addEngine')
          }}</Button><Button
            data-tts="remove-engine"
            :IsEnabled="engines.length > 1"
            @Click="removeEngine"
            >{{ t('voice.removeEngine') }}</Button
          >
        </div>
      </div>
      <ComboBox
        :ItemsSource="engines.map((engine) => engine.name)"
        v-model:SelectedIndex="selectedIndex"
        :aria-label="t('voice.engines')"
        data-tts="engine-select"
      />
      <form v-if="draft" class="engine-form" @submit.prevent="saveEngine">
        <div class="form-grid">
          <TextBox
            v-for="key in fields"
            :key="key"
            v-model:Text="draft[key]"
            :data-tts="key"
            :Header="t('voice.' + key)"
            :IsSpellCheckEnabled="false"
          />
          <div class="field">
            <label>{{ t('voice.language') }}</label><ComboBox
              :ItemsSource="languageLabels"
              v-model:SelectedIndex="languageIndex"
              :aria-label="t('voice.language')"
            />
          </div>
        </div>
        <div class="card-foot">
          <Button
            type="submit"
            Style="AccentButtonStyle"
            data-tts="save-engine"
            :IsEnabled="!saving"
            >{{ t(saving ? 'common.saving' : 'common.save') }}</Button><span
            v-if="selectedId === tts.activeEngine"
            class="badge accent"
            >{{ t('common.active') }}</span
          ><Button
            v-else
            data-tts="activate-engine"
            @Click="call('tts', 'setActiveEngine', [selectedId])"
            >{{ t('voice.activate') }}</Button
          >
        </div>
      </form>
    </section>
    <section class="card">
      <div class="card-heading">
        <h2>{{ t('voice.preview') }}</h2>
        <span class="badge">{{
          t('voice.files', {
            count: tts.stats?.files || 0,
            size: formatNumber((tts.stats?.bytes || 0) / 1024, { maximumFractionDigits: 0 }),
          })
        }}</span>
      </div>
      <form class="inline-form" @submit.prevent="preview">
        <TextBox
          v-model:Text="previewText"
          data-tts="preview-input"
          :PlaceholderText="t('voice.previewPlaceholder')"
          v-bind="{ 'AutomationProperties.Name': t('voice.preview') }"
        /><Button
          type="submit"
          Style="AccentButtonStyle"
          data-tts="preview-btn"
          :IsEnabled="canSpeak && !speaking && !!previewText.trim()"
          >{{ t(speaking ? 'voice.speaking' : 'voice.speak') }}</Button
        >
      </form>
      <p v-if="lastSpeech" class="field-note" data-tts="preview-result">
        {{
          t('voice.generated', {
            format: lastSpeech.container?.toUpperCase(),
            rate: lastSpeech.sampleRate,
            duration: formatDuration(lastSpeech.durationMs),
          })
        }}
      </p>
      <div class="card-foot">
        <Button data-tts="clear-audio" :IsEnabled="!!tts.stats?.files" @Click="clearAudio">{{
          t('common.clear')
        }}</Button>
      </div>
    </section>
    <ConfirmDialog ref="confirm" />
  </div>
</template>
