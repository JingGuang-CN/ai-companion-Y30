import { computed, inject, onBeforeUnmount, onMounted, provide, ref, shallowRef, watch } from 'vue'
import { locale, t } from '../i18n'

const desktopKey = Symbol('yoruprism-desktop')
export const errorText = (error) =>
  String(error?.message || error).replace(/^Error invoking remote method '[^']+': (Error: )?/, '')

export function createDesktop() {
  const status = shallowRef(null)
  const error = ref('')
  const loading = ref(true)
  const page = ref('chat')
  const mode = ref('light')
  const playingFile = ref('')
  const messages = ref([])
  const sending = ref(false)
  let audioPlayer = null
  let appliedThemeProperties = []
  let stopUiState
  let stopEventStream
  let disposed = false
  let latestModeRequest = 0
  try {
    mode.value = localStorage.getItem('yoruprism-theme') === 'dark' ? 'dark' : 'light'
  } catch {}

  const plugins = computed(() => status.value?.plugins || [])
  const running = computed(() => plugins.value.filter((plugin) => plugin.state === 2).length)
  function accept(nextStatus) {
    if (nextStatus) status.value = nextStatus
    if (nextStatus?.mode) mode.value = nextStatus.mode
  }
  async function perform(operation, shouldClearError = true) {
    if (shouldClearError) error.value = ''
    try {
      return await operation()
    } catch (err) {
      error.value = errorText(err)
      return null
    }
  }
  async function refresh() {
    return perform(async () => {
      const nextStatus = await window.yoruprism.list()
      accept(nextStatus)
      return nextStatus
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
  async function setMode(nextMode) {
    const requestId = ++latestModeRequest
    mode.value = nextMode
    await perform(async () => {
      const result = await window.yoruprism.setMode(nextMode)
      if (requestId === latestModeRequest) accept(result)
    })
  }
  function toggle(pluginId, enabled) {
    return perform(async () => {
      const nextStatus = await window.yoruprism.toggle(pluginId, enabled)
      accept(nextStatus)
      return nextStatus
    })
  }
  function stopAudio() {
    if (audioPlayer) {
      audioPlayer.pause()
      audioPlayer.src = ''
      audioPlayer = null
    }
    playingFile.value = ''
  }
  async function playAudio(file) {
    if (!file) return
    await perform(async () => {
      const result = await call('tts', 'audioUrl', [file])
      if (!result?.ok || !result.result || disposed) return
      stopAudio()
      const nextPlayer = new Audio(result.result)
      nextPlayer.playbackRate = status.value?.tts?.playbackRate || 1
      nextPlayer.onended = () => {
        if (audioPlayer === nextPlayer) stopAudio()
      }
      nextPlayer.onerror = () => {
        if (audioPlayer === nextPlayer) {
          stopAudio()
          error.value = t('voice.playFail')
        }
      }
      audioPlayer = nextPlayer
      playingFile.value = file
      try {
        await nextPlayer.play()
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
    const cleaned = String(text)
      .replace(/\x60{3}[\s\S]*?\x60{3}/g, ' ' + t('voice.codeSkipped') + ' ')
      .replace(/!?\[([^\]]*)\]\([^)]*\)/g, '$1')
      .replace(/[#*_~\x60>|]/g, ' ')
      .replace(/\s+/g, ' ')
      .trim()
    if (!cleaned) return
    const result = await call('tts', 'speak', [cleaned, { cache: true }])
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
    (nextMode) => {
      document.documentElement.dataset.theme = nextMode
      document.documentElement.classList.toggle('theme-dark', nextMode === 'dark')
      document.documentElement.classList.toggle('theme-light', nextMode === 'light')
      try {
        localStorage.setItem('yoruprism-theme', nextMode)
      } catch {}
    },
    { immediate: true },
  )
  watch(status, (nextStatus) => {
    const themeVariables = nextStatus?.theme || {}
    for (const key of appliedThemeProperties)
      if (!(key in themeVariables)) document.documentElement.style.removeProperty(key)
    for (const [key, value] of Object.entries(themeVariables))
      document.documentElement.style.setProperty(key, value)
    appliedThemeProperties = Object.keys(themeVariables)
    document.body.style.backgroundImage = nextStatus?.appearance?.backgroundUrl
      ? 'url(' + JSON.stringify(nextStatus.appearance.backgroundUrl) + ')'
      : ''
  })
  onMounted(async () => {
    if (!window.yoruprism) {
      error.value = t('app.browser')
      loading.value = false
      return
    }
    stopUiState = window.yoruprism.onUiState((state) => accept({ ...status.value, ...state }))
    stopEventStream = window.yoruprism.onEvent((event) => {
      if (event?.type === 'plugins.changed') refresh()
    })
    await refresh()
    await perform(async () => {
      messages.value = await window.yoruprism.history()
    })
    loading.value = false
  })
  onBeforeUnmount(() => {
    disposed = true
    stopUiState?.()
    stopEventStream?.()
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
