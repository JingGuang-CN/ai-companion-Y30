<script setup>
import { nextTick, ref, watch } from 'vue'
import { Button, FontIcon, ProgressRing, TextBox } from '../ui'
import { useDesktop } from '../composables/desktop'
import { formatDuration, formatTime, t } from '../i18n'
import Markdown from '../components/Markdown.vue'
import PluginSlot from '../components/PluginSlot.vue'
const { status, messages, sending, error, send, speakText, playAudio, stopAudio, playingFile } =
  useDesktop()
const input = ref('')
const scroller = ref(null)
const composer = ref(null)
async function submit() {
  const text = input.value.trim()
  if (!text || sending.value) return
  error.value = ''
  input.value = ''
  const ok = await send(text)
  if (!ok && !input.value) input.value = text
  composer.value?.$el?.querySelector('textarea')?.focus()
}
function onKey(event) {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) {
    event.preventDefault()
    submit()
  }
}
watch(
  () => [messages.value.length, sending.value],
  async () => {
    await nextTick()
    scroller.value?.scrollTo({ top: scroller.value.scrollHeight, behavior: 'smooth' })
  },
  { immediate: true },
)
</script>

<template>
  <section class="chat-page">
    <div
      ref="scroller"
      class="chat-scroll"
      role="log"
      aria-live="polite"
      :aria-label="t('nav.chat')"
    >
      <div v-if="!messages.length" class="chat-welcome">
        <div class="companion-orb"><span>Y</span><i></i></div>
        <span class="eyebrow">{{ t('chat.eyebrow') }}</span>
        <h2>{{ t('chat.hello') }}</h2>
        <p>{{ t('chat.welcome') }}</p>
        <div class="suggestions">
          <Button
            v-for="key in ['chat.suggestion1', 'chat.suggestion2', 'chat.suggestion3']"
            :key="key"
            @Click="input = t(key)"
            ><span class="button-content"
              >{{ t(key) }} <span aria-hidden="true">↗</span></span
            ></Button
          >
        </div>
        <div class="privacy-note"><FontIcon Glyph="&#xE72E;" /> {{ t('chat.local') }}</div>
      </div>
      <div v-else class="messages">
        <article
          v-for="(msg, index) in messages"
          :key="index"
          class="message"
          :class="msg.role === 'user' ? 'mine' : 'assistant'"
        >
          <div class="avatar">{{ msg.role === 'user' ? t('chat.you').slice(0, 1) : 'Y' }}</div>
          <div class="message-main">
            <div class="message-label">
              {{ msg.role === 'user' ? t('chat.you') : 'YoruPrism' }}
              <time v-if="msg.at">{{ formatTime(msg.at) }}</time>
            </div>
            <div v-for="(step, stepIndex) in msg.steps || []" :key="stepIndex" class="tool-step">
              <span class="badge">{{ t('chat.tool') }}</span><code>{{ step.tool }}</code
              ><span>{{ step.args?.cmd ?? JSON.stringify(step.args || {}) }}</span>
            </div>
            <div v-if="msg.content" class="bubble"><Markdown :content="msg.content" /></div>
            <Button
              v-if="msg.role !== 'user' && msg.content"
              Style="SubtleButtonStyle"
              class="read-btn"
              data-read-btn
              @Click="speakText(msg.content)"
              ><span class="button-content"
                ><FontIcon Glyph="&#xE767;" /> {{ t('chat.read') }}</span
              ></Button
            >
            <div
              v-if="msg.voice?.audio"
              class="voice-bubble"
              data-voice-bubble
              :data-audio="msg.voice.audio"
            >
              <Button
                data-voice-play
                :aria-label="t(playingFile === msg.voice.audio ? 'chat.stop' : 'chat.play')"
                @Click="playingFile === msg.voice.audio ? stopAudio() : playAudio(msg.voice.audio)"
                ><FontIcon :Glyph="playingFile === msg.voice.audio ? '\uE71A' : '\uE768'"
              /></Button>
              <div>
                <div class="voice-bars" aria-hidden="true">
                  <i v-for="n in 15" :key="n" :style="{ height: 8 + ((n * 7) % 18) + 'px' }"></i>
                </div>
                <div class="voice-meta">
                  <span class="voice-dur">{{ formatDuration(msg.voice.durationMs) }}</span><span
                    >{{ msg.voice.container?.toUpperCase() }} · {{ msg.voice.sampleRate }} Hz</span
                  ><span v-if="msg.voice.cached">{{ t('chat.cache') }}</span>
                </div>
                <p v-if="msg.voice.spoken" class="voice-text">{{ msg.voice.spoken }}</p>
              </div>
            </div>
          </div>
        </article>
        <div v-if="sending" class="thinking">
          <ProgressRing :IsActive="true" Width="18" Height="18" /><span>{{
            t('chat.sending')
          }}</span>
        </div>
      </div>
    </div>
    <div class="composer-area">
      <form class="composer" @submit.prevent="submit" @keydown="onKey">
        <TextBox
          ref="composer"
          v-model:Text="input"
          :AcceptsReturn="true"
          TextWrapping="Wrap"
          :ShowDeleteButton="false"
          :PlaceholderText="t('chat.placeholder')"
          v-bind="{ 'AutomationProperties.Name': t('chat.placeholder') }"
          :IsSpellCheckEnabled="false"
          :IsEnabled="!!status"
          MinHeight="52"
          MaxHeight="160"
        />
        <PluginSlot target="chat.composer.actions" />
        <Button
          Style="AccentButtonStyle"
          type="submit"
          data-action="send"
          :IsEnabled="!!input.trim() && !sending && !!status"
          :aria-label="t('chat.send')"
          ><FontIcon Glyph="&#xE724;"
        /></Button>
      </form>
      <div class="composer-hint">
        <span>{{ t('chat.hint') }}</span><span>{{
          t(status?.llm?.mode === 'deepseek' ? 'chat.local' : 'chat.demo')
        }}</span>
      </div>
    </div>
  </section>
</template>
