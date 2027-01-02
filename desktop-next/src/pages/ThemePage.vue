<script setup>
import { computed } from 'vue'
import { Button, SettingsCard, ToggleSwitch } from '../ui'
import { useDesktop } from '../composables/desktop'
import { locale, t } from '../i18n'
const { status, mode, setMode, call, pickBackground } = useDesktop()
const appearance = computed(() => status.value?.appearance)
const colorFields = [
  ['bg', 'theme.bg'],
  ['card', 'theme.card'],
  ['text', 'theme.text'],
  ['textSecondary', 'theme.secondary'],
]
</script>
<template>
  <div class="page-content narrow-content">
    <SettingsCard
      data-field="mode"
      :Header="t('theme.mode')"
      :Description="t('theme.modeDesc')"
      HeaderIcon="&#xE708;"
      ><ToggleSwitch
        :IsOn="mode === 'dark'"
        :OnContent="t('theme.dark')"
        :OffContent="t('theme.light')"
        :aria-label="t('theme.mode')"
        @update:IsOn="setMode($event ? 'dark' : 'light')"
    /></SettingsCard>
    <SettingsCard
      :Header="t('theme.language')"
      :Description="t('theme.languageDesc')"
      HeaderIcon="&#xE774;"
      ><div class="segmented" data-field="language">
        <Button
          data-action="locale-zh"
          :Style="locale === 'zh-CN' ? 'AccentButtonStyle' : ''"
          @Click="locale = 'zh-CN'"
          >简体中文</Button
        ><Button
          data-action="locale-en"
          :Style="locale === 'en-US' ? 'AccentButtonStyle' : ''"
          @Click="locale = 'en-US'"
          >English</Button
        >
      </div></SettingsCard
    >
    <template v-if="appearance">
      <section class="card">
        <div class="card-heading">
          <h2>{{ t('theme.accent') }}</h2>
          <code>{{ appearance.accent }}</code>
        </div>
        <div class="swatches">
          <button
            v-for="color in ['#009faa', '#0067c0', '#7160d0', '#b24b77', '#cc6b38', '#558a42']"
            :key="color"
            :style="{ background: color }"
            :aria-label="color"
            :aria-pressed="appearance.accent === color"
            @click="call('appearance', 'setAccent', [color])"
          ></button
          ><label class="custom-color"
            ><input
              type="color"
              data-color="accent"
              :aria-label="t('theme.accent')"
              :value="appearance.accent"
              @change="call('appearance', 'setAccent', [$event.target.value])"
          /></label>
        </div>
      </section>
      <section class="card">
        <div class="card-heading">
          <h2>{{ t('theme.palette') }}</h2>
          <span class="badge">{{ t(mode === 'dark' ? 'theme.dark' : 'theme.light') }}</span>
        </div>
        <div v-for="[key, label] in colorFields" :key="key" class="color-row">
          <label :for="'color-' + key">{{ t(label) }}</label><code>{{ appearance[mode][key] }}</code
          ><input
            :id="'color-' + key"
            :aria-label="t(label)"
            type="color"
            :data-color="key"
            :value="appearance[mode][key]"
            @change="call('appearance', 'setColor', [mode, key, $event.target.value])"
          />
        </div>
        <div class="card-foot">
          <Button @Click="call('appearance', 'resetColors')">{{ t('common.reset') }}</Button>
        </div>
      </section>
      <section class="card">
        <div class="card-heading">
          <h2>{{ t('theme.background') }}</h2>
        </div>
        <div
          class="bg-preview"
          :style="
            appearance.backgroundUrl
              ? { backgroundImage: 'url(' + JSON.stringify(appearance.backgroundUrl) + ')' }
              : {}
          "
        >
          <span v-if="!appearance.backgroundUrl">{{ t('theme.noImage') }}</span>
        </div>
        <p class="field-note">{{ t('theme.imageHint') }}</p>
        <div class="card-foot">
          <Button Style="AccentButtonStyle" @Click="pickBackground">{{
            t(appearance.background ? 'theme.change' : 'theme.choose')
          }}</Button><Button
            v-if="appearance.background"
            @Click="call('appearance', 'clearBackground')"
            >{{ t('theme.remove') }}</Button
          >
        </div>
      </section>
    </template>
  </div>
</template>
