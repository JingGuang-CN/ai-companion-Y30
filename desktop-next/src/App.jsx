import React, { Suspense, lazy, useCallback, useEffect, useRef, useState } from 'react'
import { ICONS } from './components/Icons.jsx'
import Slot from './components/Slot.jsx'
import { errText } from './lib/format.js'
import ChatPage from './pages/ChatPage.jsx'

const ApiPage = lazy(() => import('./pages/ApiPage.jsx'))
const PromptsPage = lazy(() => import('./pages/PromptsPage.jsx'))
const MemoryPage = lazy(() => import('./pages/MemoryPage.jsx'))
const ThemePage = lazy(() => import('./pages/ThemePage.jsx'))
const VoicePage = lazy(() => import('./pages/VoicePage.jsx'))
const PluginsPage = lazy(() => import('./pages/PluginsPage.jsx'))
const AboutPage = lazy(() => import('./pages/AboutPage.jsx'))

function getInitialMode() {
  try {
    const saved = localStorage.getItem('y30-theme')
    if (saved === 'dark' || saved === 'light') return saved
  } catch {}
  return 'light'
}

let appliedVars = []
function applyThemeVars(theme) {
  const style = document.documentElement.style
  const next = Object.keys(theme || {})
  for (const key of appliedVars) {
    if (!next.includes(key)) style.removeProperty(key)
  }
  for (const key of next) style.setProperty(key, theme[key])
  appliedVars = next
}

function applyBackground(appearance) {
  document.body.style.backgroundImage = appearance?.backgroundUrl ? `url("${appearance.backgroundUrl}")` : ''
}

function plainForSpeech(md) {
  return String(md ?? '')
    .replace(/```[\s\S]*?```/g, ' 代码块已略过 ')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/!\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/\[([^\]]+)\]\([^)]*\)/g, '$1')
    .replace(/^#{1,6}\s+/gm, '')
    .replace(/^>\s?/gm, '')
    .replace(/^\s*[-*+]\s+(\[[ xX]\]\s+)?/gm, '')
    .replace(/^\s*\d+[.)]\s+/gm, '')
    .replace(/[*_~]{1,3}/g, '')
    .replace(/\|/g, ' ')
    .replace(/\s+/g, ' ')
    .trim()
}

export default function App() {
  const [status, setStatus] = useState(null)
  const [page, setPage] = useState('chat')
  const [collapsed, setCollapsed] = useState(true)
  const [mode, setMode] = useState(getInitialMode)
  const [messages, setMessages] = useState([])
  const [input, setInput] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const scroller = useRef(null)
  // Persisted host state wins over localStorage during the initial handshake.
  const modeSynced = useRef(false)
  const audioRef = useRef(null)
  const ttsRef = useRef(null)
  ttsRef.current = status?.tts
  const [playingFile, setPlayingFile] = useState('')

  useEffect(() => {
    document.documentElement.setAttribute('data-theme', mode)
    try {
      localStorage.setItem('y30-theme', mode)
    } catch {}
    if (window.y30?.setMode && modeSynced.current) {
      window.y30
        .setMode(mode)
        .then((next) => setStatus(next))
        .catch(() => {})
    }
  }, [mode])

  const refresh = useCallback(async () => {
    if (!window.y30) return
    const next = await window.y30.list()
    setStatus(next)
    return next
  }, [])

  useEffect(() => {
    if (!window.y30) {
      setError('未在 Electron 壳中运行：请用 `npm start` 启动，而不是直接开浏览器')
      return
    }
    ;(async () => {
      const next = await refresh()
      if (!modeSynced.current) {
        modeSynced.current = true
        const savedMode = next?.mode
        if ((savedMode === 'dark' || savedMode === 'light') && savedMode !== mode) setMode(savedMode)
      }
      setMessages(await window.y30.history())
    })()
    const offUi = window.y30.onUiState((state) => {
      setStatus((prev) => (prev ? { ...prev, ...state } : prev))
    })
    const offEvent = window.y30.onEvent((evt) => {
      if (evt?.type === 'plugins.changed') refresh()
    })
    return () => {
      offUi?.()
      offEvent?.()
    }
  }, [refresh])

  useEffect(() => {
    applyThemeVars(status?.theme)
    applyBackground(status?.appearance)
  }, [status?.theme, status?.appearance])

  useEffect(() => {
    scroller.current?.scrollTo({ top: scroller.current.scrollHeight, behavior: 'smooth' })
  }, [messages, busy, page])

  const go = (next) => {
    setPage(next)
    setCollapsed(true)
  }

  const onToggle = async (id, wanted) => {
    setError('')
    try {
      const next = await window.y30.toggle(id, !wanted)
      setStatus(next)
    } catch (err) {
      setError(errText(err))
    }
  }

  const onSend = async (e) => {
    e?.preventDefault?.()
    const text = input.trim()
    if (!text || busy) return
    setError('')
    setInput('')
    setBusy(true)
    setMessages((cur) => [...cur, { role: 'user', content: text, at: Date.now() }])
    try {
      const reply = await window.y30.send(text)
      setMessages((cur) => [...cur, reply])
      if (reply?.voice?.audio && ttsRef.current?.autoPlay) playAudio(reply.voice.audio)
    } catch (err) {
      setError(errText(err))
    } finally {
      setBusy(false)
      refresh()
    }
  }

  const appearanceCall = async (method, args = []) => {
    setError('')
    try {
      const res = await window.y30.appearance(method, args)
      if (res?.status) setStatus(res.status)
    } catch (err) {
      setError(errText(err))
    }
  }

  const pickBackground = async () => {
    try {
      const res = await window.y30.pickBackground()
      if (res?.path) await appearanceCall('setBackground', [res.path])
    } catch (err) {
      setError(errText(err))
    }
  }

  const llmUpdate = async (patch) => {
    setError('')
    try {
      const res = await window.y30.llmUpdate(patch)
      if (res?.status) setStatus(res.status)
      return res
    } catch (err) {
      setError(errText(err))
      return null
    }
  }

  const llmTest = async () => {
    try {
      return await window.y30.llmTest()
    } catch (err) {
      return { ok: false, error: errText(err), latencyMs: 0 }
    }
  }

  const memoryCall = async (method, args = []) => {
    try {
      const res = await window.y30.memory(method, args)
      if (res?.status) setStatus(res.status)
      return res
    } catch (err) {
      setError(errText(err))
      return null
    }
  }

  const promptsCall = async (method, args = []) => {
    try {
      const res = await window.y30.prompts(method, args)
      if (res?.status) setStatus(res.status)
      return res
    } catch (err) {
      setError(errText(err))
      return null
    }
  }

  const plugins = status?.plugins ?? []
  const running = plugins.filter((p) => p.state === 2).length
  const slots = status?.slots ?? {}

  const ttsCall = async (method, args = []) => {
    try {
      const res = await window.y30.tts(method, args)
      if (res?.status) setStatus(res.status)
      return res
    } catch (err) {
      setError(errText(err))
      return null
    }
  }

  const stopAudio = useCallback(() => {
    const a = audioRef.current
    if (a) {
      try {
        a.pause()
      } catch {}
      audioRef.current = null
    }
    setPlayingFile('')
  }, [])

  const playAudio = useCallback(
    async (fileName) => {
      if (!fileName) return
      try {
        const res = await window.y30.tts('audioUrl', [fileName])
        if (!res?.ok || !res.result) return
        stopAudio()
        const audio = new Audio(res.result)
        const rate = ttsRef.current?.playbackRate || 1
        audio.playbackRate = rate
        audio.addEventListener('loadedmetadata', () => {
          try {
            audio.playbackRate = rate
          } catch {}
        })
        audio.addEventListener('ended', () => {
          if (audioRef.current === audio) {
            audioRef.current = null
            setPlayingFile('')
          }
        })
        audioRef.current = audio
        setPlayingFile(fileName)
        await audio.play()
      } catch (err) {
        setError(errText(err))
        setPlayingFile('')
      }
    },
    [stopAudio],
  )

  useEffect(() => () => stopAudio(), [stopAudio])

  const speakText = useCallback(async (text) => {
    if (!ttsRef.current?.enabled) {
      setError('语音总闸已关闭（在「语音」页打开后再朗读）')
      return
    }
    const clean = plainForSpeech(text)
    if (!clean) return
    setError('')
    const res = await window.y30.tts('speak', [clean, { cache: true }]).catch((err) => {
      setError(errText(err))
      return null
    })
    if (res?.status) setStatus(res.status)
    if (res?.ok && res.result?.audio) await playAudio(res.result.audio)
  }, [playAudio])

  return (
    <div className="app-container">
      {collapsed && (
        <button
          type="button"
          className="sidebar-float-toggle"
          onClick={() => setCollapsed(false)}
          title="展开导航"
          aria-label="展开导航"
        >
          {ICONS.expand}
        </button>
      )}
      {!collapsed && <div className="sidebar-backdrop visible" onClick={() => setCollapsed(true)} />}

      <nav className={`sidebar ${collapsed ? 'collapsed' : ''}`}>
        <div className="sidebar-header">
          <div className="sidebar-brand">
            <span className="brand-mark">Y</span>
            <div className="brand-text">
              <b>Y30 Desktop</b>
              <span>next · Cordis</span>
            </div>
          </div>
          <button type="button" className="sidebar-toggle" onClick={() => setCollapsed(true)} title="收起导航">
            {ICONS.collapse}
          </button>
        </div>

        <Slot target="sidebar.top" slots={slots} className="sidebar-slot" />

        <div className="sidebar-menu">
          <button
            type="button"
            className={`menu-item ${page === 'chat' ? 'active' : ''}`}
            data-nav="chat"
            onClick={() => go('chat')}
            title="对话"
          >
            <span className="menu-icon">{ICONS.chat}</span>
            <span className="menu-label">对话</span>
          </button>
          <button
            type="button"
            className={`menu-item ${page === 'memory' ? 'active' : ''}`}
            data-nav="memory"
            onClick={() => go('memory')}
            title="记忆"
          >
            <span className="menu-icon">{ICONS.memory}</span>
            <span className="menu-label">记忆</span>
          </button>
          <button
            type="button"
            className={`menu-item ${page === 'prompts' ? 'active' : ''}`}
            data-nav="prompts"
            onClick={() => go('prompts')}
            title="提示词"
          >
            <span className="menu-icon">{ICONS.doc}</span>
            <span className="menu-label">提示词</span>
          </button>
          <button
            type="button"
            className={`menu-item ${page === 'voice' ? 'active' : ''}`}
            data-nav="voice"
            onClick={() => go('voice')}
            title="语音"
          >
            <span className="menu-icon">{ICONS.volume}</span>
            <span className="menu-label">语音</span>
          </button>
          <button
            type="button"
            className={`menu-item ${page === 'api' ? 'active' : ''}`}
            data-nav="api"
            onClick={() => go('api')}
            title="API 设置"
          >
            <span className="menu-icon">{ICONS.settings}</span>
            <span className="menu-label">API 设置</span>
          </button>
        </div>

        <div className="sidebar-bottom">
          <button
            type="button"
            className="menu-item"
            data-action="theme"
            onClick={() => setMode(mode === 'dark' ? 'light' : 'dark')}
            title="切换深浅色"
          >
            <span className="menu-icon">{mode === 'dark' ? ICONS.lightMode : ICONS.darkMode}</span>
            <span className="menu-label">{mode === 'dark' ? '浅色模式' : '深色模式'}</span>
          </button>
          <button
            type="button"
            className={`menu-item ${page === 'theme' ? 'active' : ''}`}
            data-nav="theme"
            onClick={() => go('theme')}
            title="主题"
          >
            <span className="menu-icon">{ICONS.palette}</span>
            <span className="menu-label">主题</span>
          </button>
          <button
            type="button"
            className={`menu-item ${page === 'plugins' ? 'active' : ''}`}
            data-nav="plugins"
            onClick={() => go('plugins')}
            title="插件管理"
          >
            <span className="menu-icon">{ICONS.plugins}</span>
            <span className="menu-label">插件管理</span>
          </button>
          <button
            type="button"
            className={`menu-item ${page === 'about' ? 'active' : ''}`}
            data-nav="about"
            onClick={() => go('about')}
            title="关于"
          >
            <span className="menu-icon">{ICONS.about}</span>
            <span className="menu-label">关于</span>
          </button>
        </div>
      </nav>

      <main className="content-area">
        <Suspense fallback={<div className="empty-state">加载中…</div>}>
        <Slot target="workspace.header" slots={slots} className="workspace-header-slot" />

        {page === 'chat' && (
          <ChatPage
            messages={messages}
            busy={busy}
            error={error}
            input={input}
            setInput={setInput}
            onSend={onSend}
            scroller={scroller}
            slots={slots}
            llmMode={status?.llmMode}
            running={running}
            total={plugins.length}
            onSpeak={speakText}
            onPlayAudio={playAudio}
            onStopAudio={stopAudio}
            playingFile={playingFile}
          />
        )}
        {page === 'memory' && (
          <MemoryPage mem={status?.memory} error={error} onCall={memoryCall} onOpenPlugins={() => go('plugins')} />
        )}
        {page === 'prompts' && (
          <PromptsPage info={status?.prompts} error={error} onCall={promptsCall} onOpenPlugins={() => go('plugins')} />
        )}
        {page === 'voice' && (
          <VoicePage
            tts={status?.tts}
            error={error}
            onCall={ttsCall}
            onPlayAudio={playAudio}
            playingFile={playingFile}
            onOpenPlugins={() => go('plugins')}
          />
        )}
        {page === 'api' && (
          <ApiPage llm={status?.llm} error={error} onUpdate={llmUpdate} onTest={llmTest} onOpenPlugins={() => go('plugins')} />
        )}
        {page === 'theme' && (
          <ThemePage
            appearance={status?.appearance}
            currentMode={mode}
            error={error}
            onCall={appearanceCall}
            onPickBackground={pickBackground}
            onOpenPlugins={() => go('plugins')}
          />
        )}
        {page === 'plugins' && (
          <PluginsPage plugins={plugins} running={running} total={plugins.length} onToggle={onToggle} />
        )}
        {page === 'about' && <AboutPage />}
        </Suspense>
      </main>
    </div>
  )
}

