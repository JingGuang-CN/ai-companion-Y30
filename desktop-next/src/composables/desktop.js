import { computed, inject, onBeforeUnmount, onMounted, provide, ref, shallowRef, watch } from 'vue'
import { locale, t } from '../i18n'

const desktopKey = Symbol('yoruprism-desktop')
export const errorText = (err) =>
  String(err?.message || err).replace(/^Error invoking remote method '[^']+': (Error: )?/, '')

export function createDesktop() {
  const status = shallowRef(null)
  const error = ref('')
  const loading = ref(true)
  const page = ref('chat')
  const mode = ref('light')
  const playingFile = ref('')
  const messages = ref([])
  const sending = ref(false)
  let audio = null
  let applied = []
  let stopUi
  let stopEvents
  let stopped = false
  let modeRequest = 0
  try {
    mode.value = localStorage.getItem('yoruprism-theme') === 'dark' ? 'dark' : 'light'
  } catch {}

  const plugins = computed(() => status.value?.plugins || [])
  const running = computed(() => plugins.value.filter((item) => item.state === 2).length)
  function accept(next) {
    if (next) status.value = next
    if (next?.mode) mode.value = next.mode
  }
  async function perform(fn, clearError = true) {
    if (clearError) error.value = ''
    try {
      return await fn()
    } catch (err) {
      error.value = errorText(err)
      return null
    }
  }
  async function refresh() {
    return perform(async () => {
      const next = await window.yoruprism.list()
      accept(next)
      return next
    }, false)
  }
  function call(service, method, args = []) {
    return perform(async () => {
      const result = await window.yoruprism[service](method, args)
      if (result?.status) accept(result.status)
      return result
    })
  }
  function updateLlm(patch) {
    return perform(async () => {
      const result = await window.yoruprism.llmUpdate(patch)
      accept(result?.status)
      return result
    })
  }
  async function setMode(next) {
    const request = ++modeRequest
    mode.value = next
    await perform(async () => {
      const result = await window.yoruprism.setMode(next)
      if (request === modeRequest) accept(result)
    })
  }
  function toggle(id, enabled) {
    return perform(async () => {
      const next = await window.yoruprism.toggle(id, enabled)
      accept(next)
      return next
    })
  }
  function stopAudio() {
    if (audio) {
      audio.pause()
      audio.src = ''
      audio = null
    }
    playingFile.value = ''
  }
  async function playAudio(file) {
    if (!file) return
    await perform(async () => {
      const result = await call('tts', 'audioUrl', [file])
      if (!result?.ok || !result.result || stopped) return
      stopAudio()
      const next = new Audio(result.result)
      next.playbackRate = status.value?.tts?.playbackRate || 1
      next.onended = () => {
        if (audio === next) stopAudio()
      }
      next.onerror = () => {
        if (audio === next) {
          stopAudio()
          error.value = t('voice.playFail')
        }
      }
      audio = next
      playingFile.value = file
      try {
        await next.play()
      } catch (err) {
        stopAudio()
        throw err
      }
    })
  }
  async function speakText(text) {
    if (!status.value?.tts?.enabled) {
      error.value = t('voice.enableFirst')
      return
    }
    const clean = String(text)
      .replace(/\x60{3}[\s\S]*?\x60{3}/g, ' ' + t('voice.codeSkipped') + ' ')
      .replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1')
      .replace(/[#*_~\x60>|]/g, ' ')
      .replace(/\s+/g, ' ')
      .trim()
    if (!clean) return
    const result = await call('tts', 'speak', [clean, { cache: true }])
    if (result?.result?.audio) await playAudio(result.result.audio)
  }
  async function send(text) {
    const content = text.trim()
    if (!content || sending.value) return false
    sending.value = true
    messages.value.push({ role: 'user', content, at: Date.now() })
    let success = false
    try {
      const reply = await window.yoruprism.send(content)
      messages.value.push(reply)
      success = true
      if (reply?.voice?.audio && status.value?.tts?.autoPlay) await playAudio(reply.voice.audio)
    } catch (err) {
      error.value = errorText(err)
      try {
        messages.value = await window.yoruprism.history()
      } catch {}
    } finally {
      sending.value = false
      await refresh()
    }
    return success
  }
  async function pickBackground() {
    await perform(async () => {
      const result = await window.yoruprism.pickBackground(locale.value)
      if (result?.path) await call('appearance', 'setBackground', [result.path])
    })
  }

  watch(
    mode,
    (next) => {
      document.documentElement.dataset.theme = next
      document.documentElement.classList.toggle('theme-dark', next === 'dark')
      document.documentElement.classList.toggle('theme-light', next === 'light')
      try {
        localStorage.setItem('yoruprism-theme', next)
      } catch {}
    },
    { immediate: true },
  )
  watch(status, (next) => {
    const vars = next?.theme || {}
    for (const key of applied)
      if (!(key in vars)) document.documentElement.style.removeProperty(key)
    for (const [key, value] of Object.entries(vars))
      document.documentElement.style.setProperty(key, value)
    applied = Object.keys(vars)
    document.body.style.backgroundImage = next?.appearance?.backgroundUrl
      ? 'url(' + JSON.stringify(next.appearance.backgroundUrl) + ')'
      : ''
  })
  onMounted(async () => {
    if (!window.yoruprism) {
      error.value = t('app.browser')
      loading.value = false
      return
    }
    stopUi = window.yoruprism.onUiState((state) => accept({ ...status.value, ...state }))
    stopEvents = window.yoruprism.onEvent((event) => {
      if (event?.type === 'plugins.changed') refresh()
    })
    await refresh()
    await perform(async () => {
      messages.value = await window.yoruprism.history()
    })
    loading.value = false
  })
  onBeforeUnmount(() => {
    stopped = true
    stopUi?.()
    stopEvents?.()
    stopAudio()
  })
  const desktop = {
    status,
    error,
    loading,
    page,
    mode,
    plugins,
    running,
    messages,
    sending,
    playingFile,
    perform,
    refresh,
    call,
    updateLlm,
    setMode,
    toggle,
    send,
    playAudio,
    stopAudio,
    speakText,
    pickBackground,
  }
  provide(desktopKey, desktop)
  return desktop
}

export function useDesktop() {
  return inject(desktopKey)
}
