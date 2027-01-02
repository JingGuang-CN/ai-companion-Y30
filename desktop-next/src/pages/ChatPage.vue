<script setup>
import { nextTick, ref, watch } from 'vue'
import { Button, FontIcon, ProgressRing, TextBox } from '../ui'
import { useDesktop } from '../composables/desktop'
import { formatDuration, formatTime, t } from '../i18n'
import Markdown from '../components/Markdown.vue'
import PluginSlot from '../components/PluginSlot.vue'
const { status, messages, sending, error, send, speakText, playAudio, stopAudio, playingFile } =
  useDesktop()
const draft = ref('')
const scroller = ref(null)
const composer = ref(null)
async function submit() {
  const text = draft.value.trim()
  if (!text || sending.value) return
  error.value = ''
  draft.value = ''
  const sent = await send(text)
  if (!sent && !draft.value) draft.value = text
  composer.value?.$el?.querySelector('textarea')?.focus()
}
function handleComposerKeydown(event) {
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
            @Click="draft = t(key)"
            ><span class="button-content"
              >{{ t(key) }} <span aria-hidden="true">↗</span></span
            ></Button
          >
        </div>
        <div class="privacy-note"><FontIcon Glyph="&#xE72E;" /> {{ t('chat.local') }}</div>
      </div>
      <div v-else class="messages">
        <article
          v-for="(message, index) in messages"
          :key="index"
          class="message"
          :class="message.role === 'user' ? 'mine' : 'assistant'"
        >
          <div class="avatar">{{ message.role === 'user' ? t('chat.you').slice(0, 1) : 'Y' }}</div>
          <div class="message-main">
            <div class="message-label">
              {{ message.role === 'user' ? t('chat.you') : 'YoruPrism' }}
              <time v-if="message.at">{{ formatTime(message.at) }}</time>
            </div>
            <div
              v-for="(step, stepIndex) in message.steps || []"
              :key="stepIndex"
              class="tool-step"
            >
              <span class="badge">{{ t('chat.tool') }}</span><code>{{ step.tool }}</code
              ><span>{{ step.args?.cmd ?? JSON.stringify(step.args || {}) }}</span>
            </div>
            <div v-if="message.content" class="bubble"><Markdown :content="message.content" /></div>
            <Button
              v-if="message.role !== 'user' && message.content"
              Style="SubtleButtonStyle"
              class="read-btn"
              data-read-btn
              @Click="speakText(message.content)"
              ><span class="button-content"
                ><FontIcon Glyph="&#xE767;" /> {{ t('chat.read') }}</span
              ></Button
            >
            <div
              v-if="message.voice?.audio"
              class="voice-bubble"
              data-voice-bubble
              :data-audio="message.voice.audio"
            >
              <Button
                data-voice-play
                :aria-label="t(playingFile === message.voice.audio ? 'chat.stop' : 'chat.play')"
                @Click="
                  playingFile === message.voice.audio ? stopAudio() : playAudio(message.voice.audio)
                "
                ><FontIcon :Glyph="playingFile === message.voice.audio ? '\uE71A' : '\uE768'"
              /></Button>
              <div>
                <div class="voice-bars" aria-hidden="true">
                  <i
                    v-for="barIndex in 15"
                    :key="barIndex"
                    :style="{ height: 8 + ((barIndex * 7) % 18) + 'px' }"
                  ></i>
                </div>
                <div class="voice-meta">
                  <span class="voice-dur">{{ formatDuration(message.voice.durationMs) }}</span><span
                    >{{ message.voice.container?.toUpperCase() }} ·
                    {{ message.voice.sampleRate }} Hz</span
                  ><span v-if="message.voice.cached">{{ t('chat.cache') }}</span>
                </div>
                <p v-if="message.voice.spoken" class="voice-text">{{ message.voice.spoken }}</p>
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
      <form class="composer" @submit.prevent="submit" @keydown="handleComposerKeydown">
        <TextBox
          ref="composer"
          v-model:Text="draft"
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
          :IsEnabled="!!draft.trim() && !sending && !!status"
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
