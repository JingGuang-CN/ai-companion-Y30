<script setup>
import { t } from '../i18n'
const details = [
  ['about.shell', 'Electron'],
  ['about.runtime', 'Node.js + Cordis 4'],
  ['about.frontend', 'Vue 3 + Vite'],
  ['about.library', 'WinUI on Web'],
  ['about.local', null],
]
</script>
<template>
  <div class="page-content narrow-content">
    <section class="about-hero">
      <span class="brand-mark large">Y</span>
      <div>
        <span class="eyebrow">YoruPrism COMPANION · 0.0.1</span>
        <h2>{{ t('about.heading') }}</h2>
        <p>{{ t('about.description') }}</p>
      </div>
    </section>
    <section class="card">
      <dl class="details">
        <template v-for="[label, value] in details" :key="label"
          ><dt>{{ t(label) }}</dt>
          <dd>{{ value || t('about.localValue') }}</dd></template
        >
      </dl>
    </section>
    <p class="field-note">{{ t('about.license') }}</p>
  </div>
</template>
