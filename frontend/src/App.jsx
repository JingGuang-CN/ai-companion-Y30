import React, { useState, useMemo, useCallback, useRef, useEffect } from 'react'
import Workspace from './components/Workspace.jsx'
import OverlayHost from './components/OverlayHost.jsx'
import ContentSlot from './components/ContentSlot.jsx'
import ContentHostFallback from './components/ContentHostFallback.jsx'
import { ICONS } from './components/Icons.jsx'
import { initThemes, reloadThemes, syncHooks, unloadPluginHooks } from './theme.js'
import { rpcSoft } from './core.js'
import { loadRemoteRenderer, isBuiltinRenderer, ensureBabel } from './remoteRenderer.js'
import './App.css'

function getInitialTheme() {
  try {
    const saved = localStorage.getItem('yoruprism-theme')
    if (saved === 'dark' || saved === 'light') return saved
  } catch {}
  return 'light'
}

function applyTheme(mode) {
  document.documentElement.setAttribute('data-theme', mode)
}

const BOTTOM_ITEMS = [
  { id: 'theme', title: null, icon: null, action: 'theme' },
  { id: 'device', title: '设备采集', icon: 'device', action: 'nav' },
  { id: 'plugins', title: '插件管理', icon: 'plugins', action: 'nav' },
  { id: 'settings', title: '设置', icon: 'settings', action: 'nav' },
  { id: 'about', title: '关于', icon: 'about', action: 'nav' },
]

const MENU_ENTRIES = {
  device: { id: 'device', title: '设备采集', renderer: 'device' },
  plugins: { id: 'plugins', title: '插件管理', renderer: 'plugins' },
  settings: { id: 'settings', title: '设置', renderer: 'settings' },
  about: { id: 'about', title: '关于', renderer: 'about' },
  'prompt-consolidator': {
    id: 'prompt-consolidator',
    title: '提示词整合',
    renderer: 'prompt-consolidator',
    icon: 'settings',
  },
}

const FEATURE_ITEMS = ['prompt-consolidator']

export default function App() {
  const [activeId, setActiveId] = useState('settings')
  const [sidebarCollapsed, setSidebarCollapsed] = useState(true)
  const [theme, setTheme] = useState(getInitialTheme)
  const [pluginStateKey, setPluginStateKey] = React.useState(0)
  const workspaceRef = useRef(null)

  React.useEffect(() => {
    applyTheme(theme)
    try {
      localStorage.setItem('yoruprism-theme', theme)
    } catch {}
  }, [theme])

  React.useEffect(() => {
    initThemes()
    syncHooks()
    const handlePluginsChanged = async (event) => {
      const pluginId = event.detail?.plugin_id || null
      await Promise.all([
        reloadThemes(),
        syncHooks(),
        pluginId ? unloadPluginHooks(pluginId) : Promise.resolve(),
      ])
    }
    window.addEventListener('yoruprism:plugins-changed', handlePluginsChanged)
    return () => window.removeEventListener('yoruprism:plugins-changed', handlePluginsChanged)
  }, [])

  const toggleTheme = useCallback(() => {
    const nextTheme = theme === 'dark' ? 'light' : 'dark'
    setTheme(nextTheme)
  }, [theme])

  const [menu, setMenu] = useState([])
  useEffect(() => {
    ensureBabel().catch(() => {})

    const loadMenu = async () => {
      try {
        const response = await rpcSoft('core.ui.menus.list', {}, null)
        const entries = response && Array.isArray(response.entries) ? response.entries : []
        setMenu(entries)
        const pluginEntries = (entries || []).filter(
          (entry) => entry && entry.renderer && !isBuiltinRenderer(entry.renderer),
        )
        if (pluginEntries.length) {
          ensureBabel()
            .then(() => {
              pluginEntries.forEach((entry) =>
                loadRemoteRenderer(entry.renderer, entry.id).catch(() => {}),
              )
            })
            .catch(() => {})
        }
      } catch {
        setMenu([])
      }
    }
    loadMenu()
    const handlePluginsChanged = () => {
      loadMenu()
      rendererCache.current.clear()
      setPluginStateKey((previousKey) => previousKey + 1)
    }
    window.addEventListener('yoruprism:plugins-changed', handlePluginsChanged)
    return () => window.removeEventListener('yoruprism:plugins-changed', handlePluginsChanged)
  }, [])

  const rendererCache = useRef(new Map())

  const activeEntry = useMemo(() => {
    if (MENU_ENTRIES[activeId]) {
      return MENU_ENTRIES[activeId]
    }
    if (rendererCache.current.has(activeId)) {
      const cachedRenderer = rendererCache.current.get(activeId)
      const entry = {
        id: cachedRenderer?.id || activeId,
        title: cachedRenderer?.title || activeId.split('.').pop() || activeId,
        renderer: cachedRenderer?.renderer || '',
        service: cachedRenderer?.service || '',
        plugin_id: cachedRenderer?.service || '',
      }
      return entry
    }
    const menuEntry = menu.find((candidate) => candidate.id === activeId)
    if (menuEntry && menuEntry.renderer) {
      return {
        id: menuEntry.id,
        title: menuEntry.title || menuEntry.id.split('.').pop() || menuEntry.id,
        renderer: menuEntry.renderer,
        plugin_id: menuEntry.plugin_id || menuEntry.service || '',
      }
    }
    return MENU_ENTRIES.settings
  }, [activeId, menu])

  const handleOpenPage = useCallback(
    (entryId) => {
      setActiveId(entryId)
      if (!MENU_ENTRIES[entryId] && !rendererCache.current.has(entryId)) {
        rpcSoft('core.ui.renderer.invoke', { entry_id: entryId }, null)
          .then((response) => {
            if (response && response.renderer) {
              rendererCache.current.set(entryId, response.renderer)
              setActiveId(entryId)
            }
          })
          .catch(() => {})
      }
    },
    [activeId, menu],
  )

  const handleActiveChange = (entryId) => {
    if (entryId) setActiveId(entryId)
  }

  return (
    <>
      <div className="app-container">
        {sidebarCollapsed && (
          <button
            className="sidebar-float-toggle"
            onClick={() => setSidebarCollapsed(false)}
            title="展开导航"
          >
            {ICONS.expand}
          </button>
        )}
        {!sidebarCollapsed && (
          <div className="sidebar-backdrop visible" onClick={() => setSidebarCollapsed(true)} />
        )}
        <nav className={`sidebar ${sidebarCollapsed ? 'collapsed' : ''}`}>
          <div className="sidebar-header">
            <button
              className="sidebar-toggle"
              onClick={() => setSidebarCollapsed(!sidebarCollapsed)}
              title={sidebarCollapsed ? '展开导航' : '收起导航'}
            >
              {sidebarCollapsed ? ICONS.expand : ICONS.collapse}
            </button>
          </div>
          <ContentSlot name="sidebar.top" />
          <div className="sidebar-menu">
            {menu.map((menuEntry) => (
              <button
                key={menuEntry.id}
                className={`menu-item ${activeId === menuEntry.id ? 'active' : ''}`}
                onClick={() => handleOpenPage(menuEntry.id)}
                title={menuEntry.title}
              >
                <span className="menu-icon">{ICONS[menuEntry.icon] || ICONS.plugins}</span>
                {!sidebarCollapsed && <span className="menu-label">{menuEntry.title}</span>}
              </button>
            ))}
            {FEATURE_ITEMS.map((featureId) => {
              const featureEntry = MENU_ENTRIES[featureId]
              return (
                <button
                  key={featureId}
                  className={`menu-item ${activeId === featureId ? 'active' : ''}`}
                  onClick={() => handleOpenPage(featureId)}
                  title={featureEntry.title}
                >
                  <span className="menu-icon">{ICONS[featureEntry.icon] || ICONS.plugins}</span>
                  {!sidebarCollapsed && <span className="menu-label">{featureEntry.title}</span>}
                </button>
              )
            })}
          </div>
          <div className="sidebar-bottom">
            {BOTTOM_ITEMS.map((bottomItem) => {
              const isActive = bottomItem.id === activeId
              if (bottomItem.action === 'theme') {
                return (
                  <button
                    key="theme"
                    className="menu-item"
                    onClick={toggleTheme}
                    title={theme === 'dark' ? '切换到浅色模式' : '切换到深色模式'}
                  >
                    <span className="menu-icon">
                      {theme === 'dark' ? ICONS.lightMode : ICONS.darkMode}
                    </span>
                    {!sidebarCollapsed && (
                      <span className="menu-label">
                        {theme === 'dark' ? '浅色模式' : '深色模式'}
                      </span>
                    )}
                  </button>
                )
              }
              return (
                <button
                  key={bottomItem.id}
                  className={`menu-item ${isActive ? 'active' : ''}`}
                  onClick={() => handleOpenPage(bottomItem.id)}
                  title={bottomItem.title}
                >
                  <span className="menu-icon">{ICONS[bottomItem.icon]}</span>
                  {!sidebarCollapsed && <span className="menu-label">{bottomItem.title}</span>}
                </button>
              )
            })}
          </div>
        </nav>
        <main className="content-area">
          <ContentSlot name="workspace.header" />
          <Workspace
            key={pluginStateKey}
            ref={workspaceRef}
            onActiveChange={handleActiveChange}
            activeEntry={activeEntry}
            entries={menu}
          />
        </main>
      </div>
      <OverlayHost />
      <ContentHostFallback />
    </>
  )
}
