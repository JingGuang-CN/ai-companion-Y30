import React, { useCallback, useEffect, useRef, useState } from 'react'
import Markdown from './Markdown.jsx'

const I = ({ d, ...props }) => (
  <svg viewBox="0 0 24 24" fill="none" xmlns="http://www.w3.org/2000/svg" {...props}>
    <path d={d} fill="currentColor" />
  </svg>
)

const ICONS = {
  chat: (
    <I d="M20 2H4a2 2 0 0 0-2 2v18l4-4h14a2 2 0 0 0 2-2V4a2 2 0 0 0-2-2zm-2 12H6v-2h12v2zm0-3H6V9h12v2zm0-3H6V6h12v2z" />
  ),
  plugins: (
    <I d="M20.5 11H19V7a2 2 0 0 0-2-2h-4V3.5A1.5 1.5 0 0 0 11.5 2 1.5 1.5 0 0 0 10 3.5V5H6a2 2 0 0 0-2 2v4h1.5A1.5 1.5 0 0 1 7 12.5 1.5 1.5 0 0 1 5.5 14H4v5a2 2 0 0 0 2 2h4v-1.5A1.5 1.5 0 0 1 11.5 18 1.5 1.5 0 0 1 13 19.5V21h5a2 2 0 0 0 2-2v-4h-1.5a1.5 1.5 0 0 1-1.5-1.5A1.5 1.5 0 0 1 18.5 12z" />
  ),
  about: (
    <I d="M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm1 15h-2v-6h2v6zm0-8h-2V7h2v2z" />
  ),
  palette: (
    <I d="M12 2C6.49 2 2 6.49 2 12s4.49 10 10 10c1.38 0 2.5-1.12 2.5-2.5 0-.61-.23-1.17-.6-1.6a2.5 2.5 0 0 1 1.9-4.1c.44 0 .86.05 1.26.16.6.16 1.29.04 1.66-.34.4-.4.18-1.24-.37-1.93A8 8 0 0 0 12 2zM7.5 12a1.5 1.5 0 1 1 0-3 1.5 1.5 0 0 1 0 3zm3-4a1.5 1.5 0 1 1 0-3 1.5 1.5 0 0 1 0 3zm4 0a1.5 1.5 0 1 1 0-3 1.5 1.5 0 0 1 0 3zm3.5 3a1.5 1.5 0 1 1 0-3 1.5 1.5 0 0 1 0 3z" />
  ),
  memory: (
    <I d="M12 2C7.58 2 4 3.79 4 6v12c0 2.21 3.58 4 8 4s8-1.79 8-4V6c0-2.21-3.58-4-8-4zm0 2c3.52 0 6 1.12 6 2s-2.48 2-6 2-6-1.12-6-2 2.48-2 6-2zm6 14c0 .88-2.48 2-6 2s-6-1.12-6-2v-2.23c1.61.62 3.74 1.03 6 1.03s4.39-.41 6-1.03V18zm0-4c0 .88-2.48 2-6 2s-6-1.12-6-2v-2.23c1.61.62 3.74 1.03 6 1.03s4.39-.41 6-1.03V14zm0-4c0 .88-2.48 2-6 2s-6-1.12-6-2V7.77c1.61.62 3.74 1.03 6 1.03s4.39-.41 6-1.03V10z" />
  ),
  volume: (
    <I d="M3 9v6h4l5 5V4L7 9H3zm13.5 3A4.5 4.5 0 0 0 14 7.97v8.05c1.48-.73 2.5-2.25 2.5-4.02zM14 3.23v2.06c2.89.86 5 3.54 5 6.71s-2.11 5.85-5 6.71v2.06c4.01-.91 7-4.49 7-8.77s-2.99-7.86-7-8.77z" />
  ),
  play: <I d="M8 5v14l11-7z" />,
  stop: <I d="M6 6h12v12H6z" />,
  doc: (
    <I d="M14 2H6c-1.1 0-2 .9-2 2v16c0 1.1.89 2 1.99 2H18c1.1 0 2-.9 2-2V8l-6-6zm2 16H8v-2h8v2zm0-4H8v-2h8v2zm-3-5V3.5L18.5 9H13z" />
  ),
  settings: (
    <I d="M19.14 12.94a7.01 7.01 0 0 0 .06-.94c0-.32-.02-.64-.06-.94l2.02-1.58a.48.48 0 0 0 .12-.61l-1.92-3.32a.49.49 0 0 0-.59-.22l-2.38.96a6.94 6.94 0 0 0-1.62-.94l-.36-2.54a.48.48 0 0 0-.48-.41h-3.84a.48.48 0 0 0-.48.41l-.36 2.54c-.59.24-1.13.56-1.62.94l-2.38-.96a.49.49 0 0 0-.59.22L2.74 8.87a.48.48 0 0 0 .12.61l2.02 1.58c-.04.3-.06.62-.06.94s.02.64.06.94l-2.02 1.58a.48.48 0 0 0-.12.61l1.92 3.32a.49.49 0 0 0 .59.22l2.38-.96c.49.38 1.03.7 1.62.94l.36 2.54a.48.48 0 0 0 .48.41h3.84a.48.48 0 0 0 .48-.41l.36-2.54c.59-.24 1.13-.56 1.62-.94l2.38.96a.49.49 0 0 0 .59-.22l1.92-3.32a.48.48 0 0 0-.12-.61l-2.02-1.58zM12 15a3 3 0 1 1 0-6 3 3 0 0 1 0 6z" />
  ),
  collapse: <I d="M15.41 7.41L14 6l-6 6 6 6 1.41-1.41L10.83 12z" />,
  expand: <I d="M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z" />,
  darkMode: (
    <I d="M12 3c-4.97 0-9 4.03-9 9s4.03 9 9 9 9-4.03 9-9c0-.46-.04-.92-.1-1.36-.98 1.37-2.58 2.26-4.4 2.26-2.98 0-5.4-2.42-5.4-5.4 0-1.81.89-3.42 2.26-4.4-.44-.06-.9-.1-1.36-.1z" />
  ),
  lightMode: (
    <I d="M12 7c-2.76 0-5 2.24-5 5s2.24 5 5 5 5-2.24 5-5-2.24-5-5-5zM2 13h2c.55 0 1-.45 1-1s-.45-1-1-1H2c-.55 0-1 .45-1 1s.45 1 1 1zm18 0h2c.55 0 1-.45 1-1s-.45-1-1-1h-2c-.55 0-1 .45-1 1s.45 1 1 1zM11 2v2c0 .55.45 1 1 1s1-.45 1-1V2c0-.55-.45-1-1-1s-1 .45-1 1zm0 18v2c0 .55.45 1 1 1s1-.45 1-1v-2c0-.55-.45-1-1-1s-1 .45-1 1zM5.99 4.58a.996.996 0 0 0-1.41 0 .996.996 0 0 0 0 1.41l1.06 1.06c.39.39 1.03.39 1.41 0s.39-1.03 0-1.41L5.99 4.58zm12.37 12.37a.996.996 0 0 0-1.41 0 .996.996 0 0 0 0 1.41l1.06 1.06c.39.39 1.03.39 1.41 0a.996.996 0 0 1 0-1.41l-1.06-1.06zm1.06-10.96a.996.996 0 0 0 0-1.41.996.996 0 0 0-1.41 0l-1.06 1.06c-.39.39-.39 1.03 0 1.41s1.03.39 1.41 0l1.06-1.06zM7.05 18.36a.996.996 0 0 0 0-1.41.996.996 0 0 0-1.41 0l-1.06 1.06c-.39.39-.39 1.03 0 1.41s1.03.39 1.41 0l1.06-1.06z" />
  ),
}

const TOKEN_LABELS = [
  ['bg', '页面背景'],
  ['card', '卡片背景'],
  ['text', '正文文字'],
  ['textSecondary', '次要文字'],
]

function getInitialMode() {
  try {
    const saved = localStorage.getItem('y30-theme')
    if (saved === 'dark' || saved === 'light') return saved
  } catch {}
  return 'light'
}

const errText = (err) =>
  String(err?.message || err).replace(/^Error invoking remote method '[^']+': (Error: )?/, '')

// 渲染层只认 CSS 变量：整组替换并清掉上一轮已移除的变量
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

const fmtDur = (ms) => {
  if (ms === null || ms === undefined || ms === '' || !Number.isFinite(Number(ms))) return '语音'
  const s = Math.max(0, Math.round(Number(ms) / 1000))
  return `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`
}

// 朗读按钮：把 Markdown 正文转成适合念出来的纯文本（去掉代码块、标记符号、链接地址）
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

// ── UI 扩展槽位：把插件注册的 JSON 节点渲染到宿主页面目标上 ──────────────
function Slot({ target, slots, className }) {
  const nodes = slots?.[target]
  if (!nodes || nodes.length === 0) return null
  return (
    <div className={'ui-slot ' + (className || '')} data-target={target}>
      {nodes.map((node) => (
        <SlotNode key={node.id} node={node} target={target} />
      ))}
    </div>
  )
}

function SlotNode({ node, target }) {
  if (node.type === 'badge') {
    const tone = node.tone === 'accent' ? 'accent' : node.tone === 'warn' ? 'warn' : ''
    return (
      <span className={'badge ' + tone} data-node={node.id}>
        {node.text}
      </span>
    )
  }
  if (node.type === 'button') {
    return (
      <button
        type="button"
        className="btn btn-sm"
        data-node={node.id}
        onClick={() => window.y30.uiAction({ action: node.action, id: node.id, target })}
      >
        {node.text}
      </button>
    )
  }
  if (node.type === 'text') {
    return (
      <span className="slot-text" data-node={node.id}>
        {node.text}
      </span>
    )
  }
  return null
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
  const modeSynced = useRef(false)
  const audioRef = useRef(null)
  const ttsRef = useRef(null)
  ttsRef.current = status?.tts
  const [playingFile, setPlayingFile] = useState('')

  // 深浅色：改 DOM 属性 + 上报宿主/主题插件（主题插件据此换调色板）。
  // 首次挂载先等 host 报回持久化的模式，避免拿 localStorage 里的旧值盖掉数据目录里的存档。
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
      // 模式以数据目录里的持久化存档为准（渲染层 localStorage 仅作快速首帧）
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

  // 状态变化 → 应用到 DOM（CSS 变量 + 背景图）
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

  // ── 语音播放：全局单实例音频；语音气泡 / 朗读按钮 / 自动播放共用 ──────────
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

  const speakText = async (text) => {
    if (!ttsRef.current?.enabled) {
      setError('语音总闸已关闭（在「语音」页打开后再朗读）')
      return
    }
    const clean = plainForSpeech(text)
    if (!clean) return
    setError('')
    const res = await ttsCall('speak', [clean, { cache: true }])
    if (res?.ok && res.result?.audio) await playAudio(res.result.audio)
  }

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
      </main>
    </div>
  )
}

function ChatPage({ messages, busy, error, input, setInput, onSend, scroller, slots, llmMode, running, total, onSpeak, onPlayAudio, onStopAudio, playingFile }) {
  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>对话</h2>
        </div>
        <div className="page-header-actions">
          <span className={'badge ' + (llmMode === 'deepseek' ? 'on' : '')}>
            {llmMode === 'deepseek' ? 'DeepSeek 在线' : llmMode === 'mock' ? '离线演示 LLM' : 'LLM 未接入'}
          </span>
          <span className="badge">
            {running} / {total} 插件运行中
          </span>
        </div>
      </div>

      <div className="chat-body">
        <div className="messages" ref={scroller}>
          {messages.length === 0 && !busy && (
            <div className="empty-state">
              <div className="icon">{ICONS.chat}</div>
              <div className="text">聊一句试试</div>
              <div className="empty-hint">试试「帮我执行 node --version」或「说句语音」</div>
            </div>
          )}
          {messages.map((m, i) => (
            <Message
              key={m.at + '-' + i}
              msg={m}
              onSpeak={onSpeak}
              onPlayAudio={onPlayAudio}
              onStopAudio={onStopAudio}
              playingFile={playingFile}
            />
          ))}
          {busy && (
            <div className="msg-row assistant">
              <div className="bubble thinking">
                <span />
                <span />
                <span />
              </div>
            </div>
          )}
          {error && <div className="alert">{error}</div>}
        </div>

        <form className="composer" onSubmit={onSend}>
          <input
            value={input}
            onChange={(e) => setInput(e.target.value)}
            placeholder="说点什么…"
            disabled={busy}
            autoFocus
          />
          <Slot target="chat.composer.actions" slots={slots} className="composer-slot" />
          <button type="submit" className="btn btn-primary composer-send" disabled={busy || !input.trim()}>
            发送
          </button>
        </form>
      </div>
    </section>
  )
}

function Message({ msg, onSpeak, onPlayAudio, onStopAudio, playingFile }) {
  const mine = msg.role === 'user'
  const voice = msg.voice
  return (
    <div className={'msg-row ' + (mine ? 'user' : 'assistant')}>
      <div className="msg-wrap">
        {msg.steps?.length > 0 && (
          <div className="steps">
            {msg.steps.map((s, i) => (
              <div className="step" key={i}>
                <span className="step-tag">工具</span>
                <span className="step-name">{s.tool}</span>
                <span className="step-args">{s.args?.cmd ?? JSON.stringify(s.args ?? {})}</span>
              </div>
            ))}
          </div>
        )}
        {msg.content ? (
          <div className="bubble">
            <Markdown content={msg.content} />
            {!mine && onSpeak && (
              <div className="bubble-actions">
                <button
                  type="button"
                  className="read-btn"
                  data-read-btn
                  onClick={() => onSpeak(msg.content)}
                  title="合成并朗读这条回复"
                  aria-label="朗读这条回复"
                >
                  {ICONS.volume}
                  <span>朗读</span>
                </button>
              </div>
            )}
          </div>
        ) : null}
        {voice?.audio && <VoiceBubble voice={voice} playing={playingFile === voice.audio} onPlay={onPlayAudio} onStop={onStopAudio} />}
      </div>
    </div>
  )
}

function VoiceBubble({ voice, playing, onPlay, onStop }) {
  const meta = [voice.container ? String(voice.container).toUpperCase() : '', voice.sampleRate ? `${voice.sampleRate}Hz` : ''].filter(Boolean).join(' · ')
  return (
    <div className={'voice-bubble' + (playing ? ' playing' : '')} data-voice-bubble data-audio={voice.audio}>
      <button
        type="button"
        className="voice-play"
        data-voice-play
        onClick={() => (playing ? onStop?.() : onPlay?.(voice.audio))}
        title={playing ? '停止播放' : '播放语音'}
        aria-label={playing ? '停止播放' : '播放语音'}
      >
        {playing ? ICONS.stop : ICONS.play}
      </button>
      <div className="voice-main">
        <div className="voice-bars" aria-hidden="true">
          {[0, 1, 2, 3, 4, 5, 6].map((i) => (
            <span key={i} style={{ animationDelay: `${i * 0.09}s` }} />
          ))}
        </div>
        <div className="voice-meta">
          <span className="voice-dur">{fmtDur(voice.durationMs)}</span>
          {meta && <span className="voice-tech">{meta}</span>}
          {voice.engine && <span className="voice-engine">{voice.engine}</span>}
          {voice.cached && <span className="badge">缓存</span>}
        </div>
        {voice.spoken && <div className="voice-text">{voice.spoken}</div>}
      </div>
    </div>
  )
}

function ApiPage({ llm, error, onUpdate, onTest, onOpenPlugins }) {
  const [baseUrl, setBaseUrl] = useState('')
  const [model, setModel] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [saving, setSaving] = useState(false)
  const [testing, setTesting] = useState(false)
  const [testResult, setTestResult] = useState(null)
  const [localMsg, setLocalMsg] = useState('')

  useEffect(() => {
    if (!llm) return
    setBaseUrl(llm.baseUrl || '')
    setModel(llm.model || '')
  }, [llm?.baseUrl, llm?.model])

  if (!llm) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>API 设置</h2>
            <div className="page-sub">OpenAI 兼容接口</div>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.settings}</div>
            <div className="text">llm-deepseek 插件未运行</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  const online = llm.mode === 'deepseek'

  const save = async (e) => {
    e?.preventDefault?.()
    setLocalMsg('')
    setTestResult(null)
    setSaving(true)
    const patch = { baseUrl: baseUrl.trim(), model: model.trim() }
    if (apiKey.trim()) patch.apiKey = apiKey.trim()
    const res = await onUpdate(patch)
    setSaving(false)
    if (res?.ok) {
      setApiKey('')
      setLocalMsg('已保存')
    }
  }

  const clearKey = async () => {
    setLocalMsg('')
    setTestResult(null)
    const res = await onUpdate({ apiKey: '' })
    if (res?.ok) setLocalMsg('已清除 Key')
  }

  const runTest = async () => {
    setTesting(true)
    setTestResult(null)
    const res = await onTest()
    setTestResult(res)
    setTesting(false)
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>API 设置</h2>
          <div className="page-sub">OpenAI 兼容接口</div>
        </div>
        <div className="page-header-actions">
          <span className={'badge ' + (online ? 'on' : '')}>{online ? 'DeepSeek 在线' : '离线演示'}</span>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}

        <form className="card" onSubmit={save}>
          <div className="card-row">
            <h3>接口配置</h3>
            <span className="badge">{llm.model}</span>
          </div>
          <div className="field">
            <label htmlFor="api-base">Base URL</label>
            <input
              id="api-base"
              type="text"
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              placeholder={llm.defaults.baseUrl}
              spellCheck={false}
            />
          </div>
          <div className="field">
            <label htmlFor="api-model">模型</label>
            <input
              id="api-model"
              type="text"
              value={model}
              onChange={(e) => setModel(e.target.value)}
              placeholder={llm.defaults.model}
              spellCheck={false}
            />
          </div>
          <div className="field">
            <label htmlFor="api-key">API Key</label>
            <input
              id="api-key"
              type="password"
              value={apiKey}
              onChange={(e) => setApiKey(e.target.value)}
              placeholder={llm.hasKey ? `已保存 ${llm.keyHint}` : 'sk-...'}
              autoComplete="off"
              spellCheck={false}
            />
          </div>
          {localMsg && <div className="form-ok">{localMsg}</div>}
          <div className="card-foot">
            <button type="submit" className="btn btn-primary btn-sm" disabled={saving}>
              {saving ? '保存中…' : '保存'}
            </button>
            <button type="button" className="btn btn-sm" onClick={runTest} disabled={testing}>
              {testing ? '测试中…' : '测试连接'}
            </button>
            {llm.hasKey && llm.keySource === 'saved' && (
              <button type="button" className="btn btn-sm" onClick={clearKey}>
                清除 Key
              </button>
            )}
          </div>
          {testResult && (
            <div className={'test-result ' + (testResult.ok ? 'ok' : 'err')}>
              {testResult.ok
                ? `连接成功 · ${testResult.model} · ${testResult.latencyMs}ms${testResult.reply ? ` · ${testResult.reply}` : ''}`
                : `连接失败：${testResult.error || '未知错误'}（${testResult.latencyMs}ms）`}
            </div>
          )}
        </form>
      </div>
    </section>
  )
}

function PromptsPage({ info, error, onCall, onOpenPlugins }) {
  const [items, setItems] = useState([])
  const [drafts, setDrafts] = useState({})
  const [note, setNote] = useState('')
  const [busyKey, setBusyKey] = useState('')

  const load = useCallback(async () => {
    if (!window.y30?.prompts) return
    try {
      const res = await window.y30.prompts('list', [])
      if (res?.ok) {
        setItems(res.result || [])
        setDrafts({})
      }
    } catch {}
  }, [])

  useEffect(() => {
    if (info) load()
    else setItems([])
  }, [info?.total, info?.customized, info?.readonly, load])

  if (!info) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>提示词</h2>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.doc}</div>
            <div className="text">prompts 插件未运行</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  const groups = []
  for (const it of items) if (!groups.includes(it.group)) groups.push(it.group)
  const draftOf = (it) => (Object.prototype.hasOwnProperty.call(drafts, it.key) ? drafts[it.key] : it.text)
  const setDraft = (key, value) => setDrafts((d) => ({ ...d, [key]: value }))

  const save = async (it) => {
    setBusyKey(it.key)
    setNote('')
    const res = await onCall('set', [it.key, draftOf(it)])
    setBusyKey('')
    if (res?.ok) {
      setNote('已保存')
      await load()
    }
  }

  const reset = async (it) => {
    setNote('')
    const res = await onCall('reset', [it.key])
    if (res?.ok) {
      setNote('已恢复默认')
      await load()
    }
  }

  const resetAll = async () => {
    if (!window.confirm('把所有已自定义的提示词恢复默认？')) return
    setNote('')
    const res = await onCall('resetAll', [])
    if (res?.ok) {
      setNote(`已恢复 ${res.result?.reset ?? 0} 条`)
      await load()
    }
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>提示词</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge">共 {info.total} 条</span>
          {info.customized > 0 && <span className="badge warn">已自定义 {info.customized}</span>}
          <button type="button" className="btn btn-sm" disabled={info.customized === 0} onClick={resetAll}>
            全部恢复默认
          </button>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}
        {note && <div className="form-ok" style={{ marginBottom: 12 }}>{note}</div>}

        {groups.map((group) => (
          <div className="prompt-group" key={group}>
            <h3 className="prompt-group-title">{group}</h3>
            {items
              .filter((it) => it.group === group)
              .map((it) => {
                const value = draftOf(it)
                const dirty = !it.readonly && value !== it.text
                return (
                  <div className={'card prompt-card' + (it.readonly ? ' readonly' : '')} key={it.key}>
                    <div className="card-row">
                      <div className="prompt-head">
                        <h3>{it.title}</h3>
                        <code className="prompt-key">{it.key}</code>
                      </div>
                      <div className="prompt-badges">
                        {it.source === 'plugin' ? (
                          <span className="badge accent">只读{it.plugin ? ` · ${it.plugin}` : ''}</span>
                        ) : (
                          <span className="badge">内置</span>
                        )}
                        {it.customized && <span className="badge warn">已自定义</span>}
                      </div>
                    </div>
                    {it.vars?.length > 0 && (
                      <div className="color-note prompt-vars">
                        {it.vars.map((v) => (
                          <code key={v}>{`{{${v}}}`}</code>
                        ))}
                      </div>
                    )}
                    <textarea
                      className="prompt-text"
                      value={value}
                      readOnly={it.readonly}
                      spellCheck={false}
                      rows={Math.min(14, Math.max(4, value.split('\n').length + 1))}
                      onChange={(e) => setDraft(it.key, e.target.value)}
                    />
                    {!it.readonly && (
                      <div className="card-foot">
                        <button
                          type="button"
                          className="btn btn-primary btn-sm"
                          disabled={!dirty || busyKey === it.key}
                          onClick={() => save(it)}
                        >
                          {busyKey === it.key ? '保存中…' : '保存'}
                        </button>
                        <button type="button" className="btn btn-sm" disabled={!it.customized} onClick={() => reset(it)}>
                          恢复默认
                        </button>
                        <span className="color-note prompt-len">{value.length} 字</span>
                      </div>
                    )}
                  </div>
                )
              })}
          </div>
        ))}
      </div>
    </section>
  )
}

const MEM_STATE_NAMES = ['活跃', '休眠', '过期']
const MEM_TYPE_NAMES = ['事实', '偏好', '事件']
const MEM_SOURCE_NAMES = ['对话', '通知', '电话', '种子', '手动']

function MemoryPage({ mem, error, onCall, onOpenPlugins }) {
  const [items, setItems] = useState([])
  const [query, setQuery] = useState('')
  const [searching, setSearching] = useState(false)
  const [results, setResults] = useState(null)
  const [content, setContent] = useState('')
  const [type, setType] = useState(0)
  const [importance, setImportance] = useState(0.7)
  const [busy, setBusy] = useState(false)
  const [note, setNote] = useState('')

  const total = mem?.stats?.total ?? 0
  const active = !!mem

  const loadList = useCallback(async () => {
    if (!window.y30?.memory) return
    try {
      const res = await window.y30.memory('listAll', [])
      if (res?.ok) setItems(res.result || [])
    } catch {}
  }, [])

  useEffect(() => {
    if (active) loadList()
    else setItems([])
  }, [active, total, loadList])

  const doSearch = async (e) => {
    e?.preventDefault?.()
    const q = query.trim()
    if (!q) return
    setSearching(true)
    setNote('')
    const res = await onCall('probe', [q, 5])
    setSearching(false)
    if (res?.ok) setResults(res.result || [])
  }

  const doWrite = async (e) => {
    e?.preventDefault?.()
    const text = content.trim()
    if (!text || busy) return
    setBusy(true)
    setNote('')
    const res = await onCall('write', [{ content: text, type: Number(type), importance: Number(importance) }])
    setBusy(false)
    if (res?.ok && res.result?.id > 0) {
      setContent('')
      setNote('已写入')
    } else if (res) {
      setNote('写入失败')
    }
  }

  const doDelete = async (id) => {
    const res = await onCall('delete', [id])
    if (res?.ok) setResults((r) => (r ? r.filter((x) => x.id !== id) : r))
  }

  const doMaintain = async () => {
    const res = await onCall('maintain', [])
    if (res?.ok) {
      const r = res.result
      setNote(`已维护：衰减 ${r.decayed} 条，回收 ${r.recycled} 条`)
      loadList()
    }
  }

  const doClear = async () => {
    if (!window.confirm('清空全部记忆？此操作不可撤销')) return
    const res = await onCall('clearAll', [])
    if (res?.ok) {
      setResults(null)
      setNote(`已清空 ${res.result} 条`)
    }
  }

  const toggle = (key) => onCall('updateSettings', [{ [key]: !mem[key] }])

  if (!mem) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>记忆</h2>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.memory}</div>
            <div className="text">vector-memory 插件未运行</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>记忆</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge">共 {mem.stats.total} 条</span>
          <span className="badge on">活跃 {mem.stats.active}</span>
          {mem.stats.dormant > 0 && <span className="badge warn">休眠 {mem.stats.dormant}</span>}
          {mem.stats.over > 0 && <span className="badge">过期 {mem.stats.over}</span>}
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}
        {mem.error && <div className="alert">嵌入模型加载失败：{mem.error}</div>}
        {!mem.ready && !mem.error && <div className="info-bar">嵌入模型加载中…</div>}

        <div className="card">
          <div className="card-row">
            <h3>开关</h3>
            <span className="badge">{mem.enabled ? '已启用' : '已停用'}</span>
          </div>
          <div className="switch-row">
            <div className="switch-title">启用记忆</div>
            <label className="toggle-switch">
              <input type="checkbox" checked={mem.enabled} onChange={() => toggle('enabled')} aria-label="启用记忆" />
              <span className="toggle-slider" />
            </label>
          </div>
          <div className="switch-row">
            <div className="switch-title">自动提取事实</div>
            <label className="toggle-switch">
              <input type="checkbox" checked={mem.autoExtract} onChange={() => toggle('autoExtract')} aria-label="自动提取事实" />
              <span className="toggle-slider" />
            </label>
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>检索测试</h3>
          </div>
          <form className="memory-search" onSubmit={doSearch}>
            <input
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder="输入一句话检索…"
              spellCheck={false}
            />
            <button type="submit" className="btn btn-primary btn-sm" disabled={searching || !query.trim()}>
              {searching ? '检索中…' : '搜索'}
            </button>
          </form>
          {results &&
            (results.length === 0 ? (
              <div className="color-note" style={{ marginTop: 10 }}>
                {mem.stats.total === 0 ? '暂无记忆' : '没有候选'}
              </div>
            ) : (
              <>
                {results.every((h) => !h.injectable) && (
                  <div className="color-note" style={{ marginTop: 10 }}>
                    均低于注入线 0.55，仅供管理查看
                  </div>
                )}
                <div className="memory-list" style={{ marginTop: 10 }}>
                  {results.map((h) => (
                    <div className="memory-row" key={'hit-' + h.id}>
                      <div className="memory-row-main">
                        <div className="memory-content">{h.content}</div>
                        <div className="memory-meta">
                          <span className="badge accent">Sim {Number(h.sim).toFixed(2)}</span>
                          <span className={'badge ' + (h.injectable ? 'on' : 'warn')}>{h.injectable ? '可注入' : '未达线'}</span>
                          {h.literal && <span className="badge on">字面命中</span>}
                          <span className="badge">{MEM_TYPE_NAMES[h.type]}</span>
                        </div>
                      </div>
                    </div>
                  ))}
                </div>
              </>
            ))}
        </div>

        <form className="card" onSubmit={doWrite}>
          <div className="card-row">
            <h3>写入记忆</h3>
          </div>
          <div className="field">
            <label htmlFor="mem-content">内容</label>
            <input
              id="mem-content"
              type="text"
              value={content}
              onChange={(e) => setContent(e.target.value)}
              placeholder="用户…"
              spellCheck={false}
            />
          </div>
          <div className="memory-form-row">
            <div className="field">
              <label htmlFor="mem-type">类型</label>
              <select id="mem-type" value={type} onChange={(e) => setType(Number(e.target.value))}>
                <option value={0}>事实</option>
                <option value={1}>偏好</option>
                <option value={2}>事件</option>
              </select>
            </div>
            <div className="field">
              <label htmlFor="mem-imp">重要度 {Number(importance).toFixed(2)}</label>
              <input
                id="mem-imp"
                type="range"
                min="0.05"
                max="1"
                step="0.05"
                value={importance}
                onChange={(e) => setImportance(Number(e.target.value))}
              />
            </div>
            <button type="submit" className="btn btn-primary btn-sm" disabled={busy || !content.trim()}>
              {busy ? '写入中…' : '写入'}
            </button>
          </div>
        </form>

        <div className="card">
          <div className="card-row">
            <h3>全部记忆</h3>
            <span className="badge">{items.length} 条</span>
          </div>
          {items.length === 0 ? (
            <div className="color-note">暂无记忆</div>
          ) : (
            <div className="memory-list">
              {items.map((m) => (
                <div className="memory-row" key={m.id}>
                  <div className="memory-row-main">
                    <div className="memory-content">{m.content}</div>
                    <div className="memory-meta">
                      <span className={'badge ' + (m.state === 0 ? 'on' : m.state === 1 ? 'warn' : 'off')}>
                        {MEM_STATE_NAMES[m.state]}
                      </span>
                      <span className="badge">{MEM_TYPE_NAMES[m.type]}</span>
                      <span className="badge">w {Number(m.imp).toFixed(2)}</span>
                      <span className="badge">命中 {m.hitCount}</span>
                      <span className="memory-id">#{m.id}</span>
                    </div>
                  </div>
                  <button type="button" className="btn btn-sm" onClick={() => doDelete(m.id)}>
                    删除
                  </button>
                </div>
              ))}
            </div>
          )}
          <div className="card-foot">
            <button type="button" className="btn btn-sm" onClick={doMaintain}>
              立即维护
            </button>
            <button type="button" className="btn btn-sm" onClick={doClear} disabled={items.length === 0}>
              清空全部
            </button>
          </div>
        </div>

        {note && <div className="form-ok">{note}</div>}
      </div>
    </section>
  )
}

function ThemePage({ appearance, currentMode, error, onCall, onPickBackground, onOpenPlugins }) {
  const editMode = currentMode === 'dark' ? 'dark' : 'light'

  if (!appearance) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>主题</h2>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.palette}</div>
            <div className="text">theme 插件未运行</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>主题</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge accent">{appearance.mode === 'dark' ? '深色' : '浅色'}</span>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}

        <div className="card">
          <div className="card-row">
            <h3>主题色</h3>
          </div>
          <div className="color-row">
            <input
              type="color"
              data-color="accent"
              value={appearance.accent}
              onChange={(e) => onCall('setAccent', [e.target.value])}
            />
            <code className="color-hex">{appearance.accent}</code>
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>{editMode === 'dark' ? '深色配色' : '浅色配色'}</h3>
          </div>
          {TOKEN_LABELS.map(([token, label]) => (
            <div className="color-row" key={token}>
              <span className="color-label">{label}</span>
              <input
                type="color"
                data-color={token}
                value={appearance[editMode][token]}
                onChange={(e) => onCall('setColor', [editMode, token, e.target.value])}
              />
              <code className="color-hex">{appearance[editMode][token]}</code>
            </div>
          ))}
          <div className="card-foot">
            <button type="button" className="btn btn-sm" onClick={() => onCall('resetColors', [])}>
              恢复默认颜色
            </button>
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>背景图片</h3>
            <span className="badge">{appearance.background || '未设置'}</span>
          </div>
          {appearance.backgroundUrl ? (
            <div
              className="bg-preview"
              style={{ backgroundImage: `url("${appearance.backgroundUrl}")` }}
              onClick={onPickBackground}
              title="点击更换背景图片"
            />
          ) : (
            <div className="bg-empty" onClick={onPickBackground}>
              点击选择图片 · png / jpg / webp / gif / bmp
            </div>
          )}
          <div className="card-foot">
            <button type="button" className="btn btn-primary btn-sm" onClick={onPickBackground}>
              {appearance.background ? '更换图片' : '选择图片'}
            </button>
            {appearance.background && (
              <button type="button" className="btn btn-sm" onClick={() => onCall('clearBackground', [])}>
                移除背景
              </button>
            )}
          </div>
        </div>
      </div>
    </section>
  )
}

const TTS_PY_STATES = { idle: '未启动', starting: '预热中…', ready: '已就绪', error: '预热失败' }
const TTS_MODEL_STATES = { unloaded: '未启动', starting: '启动中…', loaded: '已加载', stopping: '关闭中…', error: '失败' }

function VoicePage({ tts, error, onCall, onPlayAudio, playingFile, onOpenPlugins }) {
  const [selectedId, setSelectedId] = useState('')
  const [draft, setDraft] = useState(null)
  const [note, setNote] = useState('')
  const [busySave, setBusySave] = useState(false)
  const [previewText, setPreviewText] = useState('')
  const [speaking, setSpeaking] = useState(false)
  const [lastSpeak, setLastSpeak] = useState(null)
  const [acting, setActing] = useState(false)
  const previewInit = useRef(false)

  const engines = tts?.engines || []
  const selected = engines.find((e) => e.id === selectedId) || null
  const active = engines.find((e) => e.id === tts?.activeEngine) || null

  useEffect(() => {
    if (!tts) return
    if (!selectedId || !engines.some((e) => e.id === selectedId)) setSelectedId(tts.activeEngine)
  }, [tts, engines, selectedId])

  const selectedSnap = selected
    ? JSON.stringify([
        selected.id,
        selected.name,
        selected.character,
        selected.language,
        selected.modelDir,
        selected.refAudioPath,
        selected.refAudioText,
      ])
    : ''

  useEffect(() => {
    if (!selected) {
      setDraft(null)
      return
    }
    setDraft({
      name: selected.name,
      character: selected.character,
      language: selected.language,
      modelDir: selected.modelDir,
      refAudioPath: selected.refAudioPath,
      refAudioText: selected.refAudioText,
    })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selectedSnap])

  useEffect(() => {
    if (previewInit.current) return
    previewInit.current = true
    setPreviewText(tts?.defaults?.preview || '你好，我是 Y30 的语音助手。')
  }, [tts?.defaults?.preview])

  if (!tts) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>语音</h2>
            <div className="page-sub">本机 Python 常驻（genie_tts，进程内调用不走 HTTP）· 启动即预热 · 点「启动TTS」才加载模型</div>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.volume}</div>
            <div className="text">tts 插件未运行</div>
            <div className="empty-hint">去插件管理里开启 tts 插件，才能预热本机 Python 并启动 TTS 模型。</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  const patch = (k, v) => setDraft((d) => (d ? { ...d, [k]: v } : d))
  const languages = tts.languages || ['Chinese', 'English', 'Japanese']
  const py = tts.python || {}
  const model = tts.model || { state: 'unloaded' }
  const busy = !!model.busy || acting
  const loadedMatches = !!tts.defaults?.loadedMatches
  const canSpeak = model.state === 'loaded' && loadedMatches && !busy && !!tts.enabled

  const saveSettings = (patchObj) => onCall('updateSettings', [patchObj])

  const saveEngine = async (e) => {
    e?.preventDefault?.()
    if (!selected || !draft) return
    setBusySave(true)
    setNote('')
    const res = await onCall('upsertEngine', [{ id: selected.id, ...draft }])
    setBusySave(false)
    if (res?.ok) setNote(`已保存「${draft.name}」`)
  }

  const addEngine = async () => {
    setNote('')
    const used = new Set(engines.map((e) => e.id))
    let n = engines.length + 1
    while (used.has(`engine-${n}`)) n++
    const id = `engine-${n}`
    const base = active || engines[0]
    const res = await onCall('upsertEngine', [
      {
        id,
        name: `新语音引擎 ${n}`,
        character: base?.character || 'YUKI',
        language: base?.language || 'Chinese',
        modelDir: base?.modelDir || '',
        refAudioPath: base?.refAudioPath || '',
        refAudioText: base?.refAudioText || '',
      },
    ])
    if (res?.ok) {
      setSelectedId(id)
      setNote(`已新增 ${id}`)
    }
  }

  const removeEngine = async () => {
    if (!selected) return
    if (!window.confirm(`删除引擎「${selected.name}」（${selected.id}）？`)) return
    setNote('')
    const res = await onCall('removeEngine', [selected.id])
    if (res?.ok) {
      setNote(`已删除 ${selected.id}`)
      setSelectedId(res.result?.activeEngine || '')
    }
  }

  const activateEngine = async () => {
    if (!selected) return
    setNote('')
    const res = await onCall('setActiveEngine', [selected.id])
    if (res?.ok) setNote(`当前引擎 →「${selected.name}」，重启TTS后生效`)
  }

  const startModel = async () => {
    if (busy) return
    setNote('')
    setActing(true)
    const res = await onCall('startModel', [])
    setActing(false)
    const m = res?.result?.model
    if (res?.ok && m) {
      if (m.state === 'loaded') setNote(`已启动：${m.engineName}（${m.loadMs ?? '?'}ms）`)
      else if (m.state === 'error') setNote(`启动TTS失败：${m.error || '未知错误'}`)
    }
  }

  const stopModel = async () => {
    if (busy) return
    setNote('')
    setActing(true)
    setLastSpeak(null)
    const res = await onCall('stopModel', [])
    setActing(false)
    const m = res?.result?.model
    if (res?.ok && m) {
      if (m.state === 'unloaded') setNote('已关闭TTS，模型已卸载')
      else if (m.state === 'error') setNote(`关闭TTS失败：${m.error || '未知错误'}`)
    }
  }

  const preview = async (e) => {
    e?.preventDefault?.()
    const text = previewText.trim()
    if (!text || !canSpeak) return
    setSpeaking(true)
    setLastSpeak(null)
    const res = await onCall('speak', [text, { cache: true }])
    setSpeaking(false)
    if (res?.ok && res.result?.audio) {
      setLastSpeak(res.result)
      onPlayAudio(res.result.audio)
    }
  }

  const clearAudio = async () => {
    if (!window.confirm('清空 .data/tts/audio/ 里的全部语音文件？已发出的语音气泡将无法重播。')) return
    setNote('')
    const res = await onCall('clearAudio', [])
    if (res?.ok) {
      const r = res.result || {}
      if (r.failed) setNote(`清空语音文件：成功 ${r.removed ?? 0} 个，失败 ${r.failed} 个（${r.error || '未知原因'}），剩余 ${r.stats?.files ?? 0} 个`)
      else setNote(`已清空 ${r.removed ?? 0} 个语音文件`)
    }
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>语音</h2>
          <div className="page-sub">本机 Python 常驻 · 启动即预热 · 手动启动 / 关闭模型</div>
        </div>
        <div className="page-header-actions">
          <span className={'badge ' + (py.state === 'ready' ? 'on' : py.state === 'error' ? 'off' : 'warn')}>
            Python {TTS_PY_STATES[py.state] || py.state || '未启动'}
          </span>
          <span
            className={
              'badge ' +
              (model.state === 'loaded' ? 'on' : model.state === 'starting' || model.state === 'stopping' ? 'warn' : model.state === 'error' ? 'off' : '')
            }
          >
            模型 {TTS_MODEL_STATES[model.state] || model.state}
          </span>
          <span className="badge">{tts.stats.files} 个音频</span>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}
        {note && (
          <div className="form-ok" style={{ marginBottom: 12 }}>
            {note}
          </div>
        )}

        <div className="card">
          <div className="card-row">
            <h3>TTS 模型</h3>
            <div className="tts-engine-bar">
              <button
                type="button"
                className="btn btn-primary btn-sm"
                data-tts="start-tts"
                onClick={startModel}
                disabled={busy || (model.state === 'loaded' && loadedMatches)}
              >
                {model.state === 'starting' ? '启动中…' : '启动TTS'}
              </button>
              <button
                type="button"
                className="btn btn-sm"
                data-tts="close-tts"
                onClick={stopModel}
                disabled={busy || model.state === 'unloaded'}
              >
                {model.state === 'stopping' ? '关闭中…' : '关闭TTS'}
              </button>
            </div>
          </div>
          <div className="tts-status-line">
            <span>
              {active?.name || tts.activeEngine} · <code>{active?.character}</code> / {active?.language}
            </span>
            <span>
              {model.state === 'loaded'
                ? `已加载 ${model.engineName}（${model.loadMs ?? '?'}ms）`
                : model.state === 'error'
                  ? `失败：${model.error || '未知错误'}`
                  : TTS_MODEL_STATES[model.state] || model.state}
            </span>
          </div>
          {model.state === 'loaded' && !loadedMatches && (
            <div className="color-note" style={{ marginTop: 8 }}>
              配置已变更：请先「关闭TTS」再「启动TTS」。
            </div>
          )}
          {py.state === 'ready' && (
            <div className="tts-runtime" title={py.interpreter || ''}>
              Python {py.version || '?'} · genie_tts {py.genieTts || '?'} · onnxruntime {py.onnxruntime || '?'} · 预热 {py.prewarmMs ?? '?'}ms
            </div>
          )}
          {py.state === 'error' && (
            <div className="color-note" style={{ marginTop: 8 }}>
              Python 预热失败：{py.error}
            </div>
          )}
        </div>

        <div className="card">
          <div className="card-row">
            <h3>开关与播放</h3>
          </div>
          <div className="switch-row">
            <div className="switch-title">启用语音</div>
            <label className="toggle-switch">
              <input
                type="checkbox"
                data-tts="enabled"
                checked={!!tts.enabled}
                onChange={() => saveSettings({ enabled: !tts.enabled })}
                aria-label="启用语音"
              />
              <span className="toggle-slider" />
            </label>
          </div>
          <div className="switch-row">
            <div className="switch-title">自动播放语音消息</div>
            <label className="toggle-switch">
              <input
                type="checkbox"
                data-tts="autoplay"
                checked={!!tts.autoPlay}
                onChange={() => saveSettings({ autoPlay: !tts.autoPlay })}
                aria-label="自动播放语音消息"
              />
              <span className="toggle-slider" />
            </label>
          </div>
          <div className="field" style={{ marginTop: 12 }}>
            <label htmlFor="tts-prob">
              语音概率 <span className="tts-range-value">{Math.round((tts.voiceProb || 0) * 100)}%</span>
            </label>
            <input
              id="tts-prob"
              data-tts="voice-prob"
              type="range"
              min="0"
              max="1"
              step="0.05"
              value={tts.voiceProb}
              onChange={(e) => saveSettings({ voiceProb: Number(e.target.value) })}
            />
          </div>
          <div className="field" style={{ marginBottom: 0 }}>
            <label htmlFor="tts-rate">
              播放语速 <span className="tts-range-value">{Number(tts.playbackRate || 1).toFixed(2)}×</span>
            </label>
            <input
              id="tts-rate"
              data-tts="playback-rate"
              type="range"
              min="0.5"
              max="2"
              step="0.05"
              value={tts.playbackRate}
              onChange={(e) => saveSettings({ playbackRate: Number(e.target.value) })}
            />
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>引擎配置</h3>
            <div className="tts-engine-bar">
              <select
                className="tts-engine-select"
                data-tts="engine-select"
                value={selectedId}
                onChange={(e) => {
                  setSelectedId(e.target.value)
                  setNote('')
                }}
                aria-label="选择语音引擎"
              >
                {engines.map((e) => (
                  <option key={e.id} value={e.id}>
                    {e.name}
                    {e.id === tts.activeEngine ? '（当前）' : ''}
                  </option>
                ))}
              </select>
              <button type="button" className="btn btn-sm" data-tts="add-engine" onClick={addEngine}>
                新增
              </button>
              <button type="button" className="btn btn-sm" data-tts="remove-engine" onClick={removeEngine} disabled={engines.length <= 1}>
                删除
              </button>
            </div>
          </div>

          {draft && selected && (
            <form onSubmit={saveEngine}>
              <div className="tts-grid">
                <div className="field">
                  <label htmlFor="tts-name">名称</label>
                  <input id="tts-name" data-tts="name" type="text" value={draft.name} onChange={(e) => patch('name', e.target.value)} spellCheck={false} />
                </div>
                <div className="field">
                  <label htmlFor="tts-character">角色名</label>
                  <input
                    id="tts-character"
                    data-tts="character"
                    type="text"
                    value={draft.character}
                    onChange={(e) => patch('character', e.target.value)}
                    spellCheck={false}
                  />
                </div>
                <div className="field">
                  <label htmlFor="tts-language">语言</label>
                  <select id="tts-language" data-tts="language" value={draft.language} onChange={(e) => patch('language', e.target.value)}>
                    {languages.map((l) => (
                      <option key={l} value={l}>
                        {l}
                      </option>
                    ))}
                  </select>
                </div>
                <div className="field tts-wide">
                  <label htmlFor="tts-model-dir">模型目录</label>
                  <input
                    id="tts-model-dir"
                    data-tts="modelDir"
                    type="text"
                    value={draft.modelDir}
                    onChange={(e) => patch('modelDir', e.target.value)}
                    spellCheck={false}
                  />
                </div>
                <div className="field tts-wide">
                  <label htmlFor="tts-ref-path">参考音频</label>
                  <input
                    id="tts-ref-path"
                    data-tts="refAudioPath"
                    type="text"
                    value={draft.refAudioPath}
                    onChange={(e) => patch('refAudioPath', e.target.value)}
                    spellCheck={false}
                  />
                </div>
                <div className="field tts-wide">
                  <label htmlFor="tts-ref-text">参考音频文本</label>
                  <input
                    id="tts-ref-text"
                    data-tts="refAudioText"
                    type="text"
                    value={draft.refAudioText}
                    onChange={(e) => patch('refAudioText', e.target.value)}
                    spellCheck={false}
                  />
                </div>
              </div>
              <div className="card-foot">
                <button type="submit" className="btn btn-primary btn-sm" data-tts="save-engine" disabled={busySave}>
                  {busySave ? '保存中…' : '保存'}
                </button>
                {selected.id !== tts.activeEngine ? (
                  <button type="button" className="btn btn-sm" data-tts="activate-engine" onClick={activateEngine}>
                    设为当前引擎
                  </button>
                ) : (
                  <span className="badge accent">当前引擎</span>
                )}
              </div>
            </form>
          )}
        </div>

        <div className="card">
          <div className="card-row">
            <h3>试听</h3>
          </div>
          <form className="memory-search" onSubmit={preview}>
            <input
              data-tts="preview-input"
              value={previewText}
              onChange={(e) => setPreviewText(e.target.value)}
              placeholder="输入要合成的文字…"
              spellCheck={false}
            />
            <button
              type="submit"
              className="btn btn-primary btn-sm"
              data-tts="preview-btn"
              disabled={speaking || !canSpeak || !previewText.trim()}
              title={!tts.enabled ? '先启用语音' : model.state !== 'loaded' ? '先启动TTS' : !loadedMatches ? '配置已变更：请关闭并重新启动TTS' : ''}
            >
              {speaking ? '合成中…' : '合成并播放'}
            </button>
          </form>
          {lastSpeak && (
            <div className="color-note" style={{ marginTop: 8 }}>
              已合成：{lastSpeak.audio} · {String(lastSpeak.container || '').toUpperCase()} · {lastSpeak.sampleRate ?? '?'}Hz/{lastSpeak.channels ?? '?'}ch · 时长{' '}
              {fmtDur(lastSpeak.durationMs)} · {lastSpeak.latencyMs}ms{lastSpeak.cached ? '（缓存）' : ''}
            </div>
          )}
        </div>

        <div className="card">
          <div className="card-row">
            <h3>语音文件</h3>
            <div className="tts-engine-bar">
              <span className="badge">
                {tts.stats.files} 个 · {(Number(tts.stats.bytes || 0) / 1024).toFixed(0)} KB
              </span>
              <button type="button" className="btn btn-sm" data-tts="clear-audio" onClick={clearAudio} disabled={tts.stats.files === 0}>
                清空
              </button>
            </div>
          </div>
        </div>
      </div>
    </section>
  )
}

function PluginsPage({ plugins, running, total, onToggle }) {
  const stateCls = (p) => {
    if (!p.wanted) return ''
    if (p.state === 2) return 'on'
    if (p.state === 0) return 'warn'
    if (p.state === 3) return 'off'
    return ''
  }
  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>插件管理</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge">
            {running} / {total} 运行中
          </span>
        </div>
      </div>
      <div className="page-content">
        <div className="plugin-list">
          {plugins.map((p) => (
            <div key={p.id} className={'plugin-card' + (p.wanted ? '' : ' disabled')}>
              <div className="plugin-body">
                <div className="plugin-info">
                  <div className="plugin-name">
                    {p.name.replace(/^@y30\//, '')}
                    <span className="plugin-version">v{p.version}</span>
                    <span className={'badge ' + stateCls(p)}>{p.stateName}</span>
                  </div>
                </div>
              </div>
              <div className="plugin-actions">
                <label className="toggle-switch" title={p.wanted ? '停用' : '启用'}>
                  <input
                    type="checkbox"
                    checked={p.wanted}
                    data-plugin={p.id}
                    aria-label={`开关 ${p.id}`}
                    onChange={() => onToggle(p.id, p.wanted)}
                  />
                  <span className="toggle-slider" />
                </label>
              </div>
            </div>
          ))}
        </div>
      </div>
    </section>
  )
}

function AboutPage() {
  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>关于</h2>
          <div className="page-sub">Y30 Desktop Next · v0.0.1</div>
        </div>
      </div>
      <div className="page-content">
        <div className="card">
          <dl className="kv">
            <dt>外壳</dt>
            <dd>Electron</dd>
            <dt>运行时</dt>
            <dd>Node + Cordis 4</dd>
            <dt>前端</dt>
            <dd>React 19 + Vite</dd>
            <dt>插件</dt>
            <dd>plugins/ 下每个目录一个模块</dd>
            <dt>旧桌面端</dt>
            <dd>已归档</dd>
          </dl>
        </div>
      </div>
    </section>
  )
}

