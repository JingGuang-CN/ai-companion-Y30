import React, { useState, useEffect, useRef } from 'react'
import { rpc, rpcSoft } from '../core.js'
import {
  subscribeTheme,
  getThemeState,
  applyTheme,
  setPluginActive,
  getLayerList,
} from '../theme.js'
import { clearRemoteRendererCache } from '../remoteRenderer.js'
import ApiConfigSection from './ApiConfigSection.jsx'

const LAYER_LABELS = {
  default: '整体风格',
  colors: '色彩',
  buttons: '按钮',
  chat: '对话框',
  wallpaper: '壁纸',
  layout: '布局',
}

export default function SettingsPage() {
  const [toast, setToast] = useState('')
  const [logs, setLogs] = useState([])
  const [logLoading, setLogLoading] = useState(false)
  const [logLevel, setLogLevel] = useState('')
  const [logSource, setLogSource] = useState('')
  const [themeState, setThemeState] = useState(getThemeState)
  const [mode, setMode] = useState(() =>
    document.documentElement.getAttribute('data-theme') === 'dark' ? 'dark' : 'light',
  )
  const [layerOptions, setLayerOptions] = useState({})
  const [availableLayers, setAvailableLayers] = useState([])
  const mounted = useRef(true)
  const toastTimer = useRef(null)
  const logEndRef = useRef(null)
  const logViewerRef = useRef(null)
  const userScrolledUp = useRef(false)
  const isFirstLoad = useRef(true)
  const [configPlugins, setConfigPlugins] = useState([])
  const [configEdits, setConfigEdits] = useState({})
  const [configSaving, setConfigSaving] = useState({})

  const showToast = (message, durationMs = 2000) => {
    if (toastTimer.current) clearTimeout(toastTimer.current)
    setToast(message)
    toastTimer.current = setTimeout(() => setToast(''), durationMs)
  }

  useEffect(() => {
    mounted.current = true
    fetchLogs('system')
    return () => {
      mounted.current = false
      if (toastTimer.current) clearTimeout(toastTimer.current)
    }
  }, [])

  useEffect(() => {
    const unsubscribe = subscribeTheme((snapshot) => setThemeState(snapshot))
    return () => unsubscribe()
  }, [])

  useEffect(() => {
    const loadLayers = async () => {
      const layers = await getLayerList()
      setAvailableLayers(layers)
    }
    loadLayers()
  }, [])

  const handlePluginToggle = async (pluginId, active) => {
    await setPluginActive(pluginId, active)
    clearRemoteRendererCache()
    showToast(active ? `已启用「${pluginId}」` : `已停用「${pluginId}」`)
  }

  const applyDisplayMode = (nextMode) => {
    setMode(nextMode)
    document.documentElement.setAttribute('data-theme', nextMode)
    try {
      localStorage.setItem('yoruprism-theme', nextMode)
    } catch {}
  }

  const applyAppearance = async (themeId) => {
    const applied = await applyTheme(themeId)
    if (applied) showToast(applied && themeId === 'default' ? '已恢复默认外观' : '外观已切换')
  }

  useEffect(() => {
    let active = true
    const loadPluginConfigs = async () => {
      const response = await rpcSoft('core.plugins.list', {}, null).catch(() => null)
      const pluginList = Array.isArray(response?.plugins) ? response.plugins : []
      const configurablePlugins = pluginList.filter(
        (plugin) =>
          plugin.config && typeof plugin.config === 'object' && !Array.isArray(plugin.config),
      )
      setConfigPlugins(configurablePlugins)
      const nextEdits = {}
      for (const plugin of configurablePlugins) {
        const namespaceResponse = await rpcSoft(
          'core.config.ns.get',
          { plugin_id: plugin.id },
          null,
        ).catch(() => null)
        const persisted =
          namespaceResponse && namespaceResponse.namespace && namespaceResponse.namespace.config
            ? namespaceResponse.namespace.config
            : {}
        const merged = { ...plugin.config }
        for (const key of Object.keys(persisted)) merged[key] = persisted[key]
        nextEdits[plugin.id] = merged
      }
      if (active) setConfigEdits(nextEdits)
    }
    loadPluginConfigs()
    return () => {
      active = false
    }
  }, [])

  const setConfigValue = (pluginId, key, value) => {
    setConfigEdits((previous) => ({
      ...previous,
      [pluginId]: { ...(previous[pluginId] || {}), [key]: value },
    }))
  }

  const savePluginConfig = async (pluginId) => {
    const edits = configEdits[pluginId] || {}
    const SAVE_TIMEOUT_MS = 5000
    setConfigSaving((previous) => ({ ...previous, [pluginId]: true }))

    try {
      const savePromise = rpc('core.config.ns.set', { plugin_id: pluginId, ...edits })
      const timeoutPromise = new Promise((_, reject) =>
        setTimeout(() => reject(new Error('TIMEOUT')), SAVE_TIMEOUT_MS),
      )
      const saveResult = await Promise.race([savePromise, timeoutPromise])

      if (saveResult?.saved !== true) {
        setConfigSaving((previous) => ({ ...previous, [pluginId]: false }))
        showToast(`保存失败 (ERR_SAVE_LINK): 保存链路返回异常`)
        return
      }

      const getPromise = rpc('core.config.ns.get', { plugin_id: pluginId })
      const verifyResult = await Promise.race([getPromise, timeoutPromise])

      const persistedConfig = verifyResult?.namespace?.config || {}

      let mismatch = false
      for (const [key, value] of Object.entries(edits)) {
        if (JSON.stringify(persistedConfig[key]) !== JSON.stringify(value)) {
          mismatch = true
          break
        }
      }

      setConfigSaving((previous) => ({ ...previous, [pluginId]: false }))

      if (mismatch) {
        showToast(`保存失败 (ERR_VERIFY_MISMATCH): 验返内容不一致`)
      } else {
        showToast(`保存成功 (OK_SAVED)`)
      }
    } catch (error) {
      setConfigSaving((previous) => ({ ...previous, [pluginId]: false }))
      if (error?.message === 'TIMEOUT' || String(error).includes('TIMEOUT')) {
        showToast(`超时 (ERR_TIMEOUT): 操作超过 ${SAVE_TIMEOUT_MS / 1000} 秒`)
      } else {
        showToast(`保存失败 (ERR_SAVE): ${error}`)
      }
    }
  }

  const renderConfigField = (pluginId, key, value) => {
    if (typeof value === 'boolean') {
      return (
        <input
          type="checkbox"
          checked={value}
          onChange={(event) => setConfigValue(pluginId, key, event.target.checked)}
          style={{ width: 18, height: 18, accentColor: 'var(--accent)' }}
        />
      )
    }
    if (typeof value === 'number') {
      return (
        <input
          type="number"
          step="any"
          value={Number.isFinite(value) ? value : ''}
          onChange={(event) =>
            setConfigValue(
              pluginId,
              key,
              event.target.value === '' ? 0 : Number(event.target.value),
            )
          }
          style={{
            width: 160,
            padding: '4px 8px',
            borderRadius: 'var(--radius-sm)',
            border: '1px solid var(--border-strong)',
            background: 'var(--bg-input)',
            color: 'var(--text)',
          }}
        />
      )
    }
    if (typeof value === 'string') {
      return (
        <input
          type="text"
          value={value}
          onChange={(event) => setConfigValue(pluginId, key, event.target.value)}
          style={{
            minWidth: 220,
            padding: '4px 8px',
            borderRadius: 'var(--radius-sm)',
            border: '1px solid var(--border-strong)',
            background: 'var(--bg-input)',
            color: 'var(--text)',
          }}
        />
      )
    }
    return (
      <textarea
        rows={2}
        value={typeof value === 'string' ? value : JSON.stringify(value, null, 2)}
        onChange={(event) => {
          try {
            setConfigValue(pluginId, key, JSON.parse(event.target.value))
          } catch {}
        }}
        style={{
          minWidth: 220,
          fontFamily: 'monospace',
          fontSize: 12,
          padding: '4px 8px',
          borderRadius: 'var(--radius-sm)',
          border: '1px solid var(--border-strong)',
          background: 'var(--bg-input)',
          color: 'var(--text)',
        }}
      />
    )
  }

  useEffect(() => {
    const viewer = logViewerRef.current
    if (!viewer) return
    const handleScroll = () => {
      userScrolledUp.current = viewer.scrollHeight - viewer.scrollTop - viewer.clientHeight > 80
    }
    viewer.addEventListener('scroll', handleScroll, { passive: true })
    return () => viewer.removeEventListener('scroll', handleScroll)
  }, [])

  useEffect(() => {
    if (isFirstLoad.current || !userScrolledUp.current) {
      setTimeout(() => {
        logEndRef.current?.scrollIntoView({ behavior: 'smooth' })
      }, 50)
    }
    isFirstLoad.current = false
  }, [logs])

  const fetchLogs = async (source = logSource) => {
    setLogLoading(true)
    try {
      const response = await rpc('core.log.list', {
        limit: 200,
        offset: 0,
        ...(logLevel ? { level: logLevel } : {}),
        ...(source ? { source } : {}),
      })
      setLogs(Array.isArray(response?.entries) ? response.entries : [])
    } catch (error) {
      showToast(`加载日志失败: ${error}`)
    } finally {
      setLogLoading(false)
    }
  }

  const handleLoadLogs = async () => {
    userScrolledUp.current = false
    isFirstLoad.current = true
    await fetchLogs(logSource || 'system')
  }

  const handleSourceChange = (event) => {
    const selectedSource = event.target.value
    setLogSource(selectedSource)
    userScrolledUp.current = false
    isFirstLoad.current = true
    fetchLogs(selectedSource)
  }

  const handleExportLogs = async () => {
    try {
      const response = await rpc('core.log.export', { limit: 1000 })
      const content = response?.content || ''
      const blob = new Blob([content], { type: 'text/plain' })
      const url = URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = url
      link.download = `yoruprism-log-${new Date().toISOString().slice(0, 10)}.txt`
      link.click()
      URL.revokeObjectURL(url)
      showToast('日志已导出')
    } catch (error) {
      showToast(`导出失败: ${error}`)
    }
  }

  const handleClearLogs = async () => {
    try {
      await rpc('core.log.clear', {})
      setLogs([])
      showToast('日志已清空')
    } catch (error) {
      showToast(`清空失败: ${error}`)
    }
  }

  return (
    <div className="page">
      <div className="page-header">
        <h2>设置</h2>
      </div>
      <div className="page-content">
        {toast && <div className="toast">{toast}</div>}

        <div className="section">
          <h3>外观</h3>
          <div className="card">
            <div className="card-row">
              <h3>显示模式</h3>
              <div style={{ display: 'flex', gap: 8 }}>
                <button
                  className={`btn btn-sm ${mode === 'light' ? 'btn-primary' : ''}`}
                  onClick={() => applyDisplayMode('light')}
                >
                  浅色
                </button>
                <button
                  className={`btn btn-sm ${mode === 'dark' ? 'btn-primary' : ''}`}
                  onClick={() => applyDisplayMode('dark')}
                >
                  深色
                </button>
              </div>
            </div>
            <div className="section-desc" style={{ marginBottom: 0 }}>
              明暗模式决定底色明暗；外观主题采用「插件独立膜」架构——每个主题插件贡献一个独立膜，卸载
              = 揭膜，天然支持混搭。
            </div>
          </div>

          <div className="card">
            <div className="card-row">
              <h3>外观插件（独立膜）</h3>
              <span className="muted">
                {themeState.themes.filter((theme) => !theme.builtin).length} 个可用
              </span>
            </div>
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {themeState.themes
                .filter((theme) => !theme.builtin)
                .map((theme) => {
                  const isActive =
                    themeState.activePlugins && themeState.activePlugins.includes(theme.plugin_id)
                  return (
                    <div
                      key={theme.id}
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 12,
                        padding: '10px 14px',
                        background: 'var(--bg-elevated, var(--bg-card))',
                        border: '1px solid var(--border)',
                        borderRadius: 'var(--radius)',
                      }}
                    >
                      <div style={{ minWidth: 0 }}>
                        <div style={{ fontSize: 14, fontWeight: 600, color: 'var(--text)' }}>
                          {theme.name}
                          {isActive && (
                            <span className="badge on" style={{ marginLeft: 8 }}>
                              启用
                            </span>
                          )}
                          <span className="tag" style={{ marginLeft: 8 }}>
                            {LAYER_LABELS[theme.layer] || theme.layer}
                          </span>
                          {theme.order !== 0 && (
                            <span className="tag" style={{ marginLeft: 4, opacity: 0.7 }}>
                              order:{theme.order}
                            </span>
                          )}
                        </div>
                        {theme.description && (
                          <div className="muted" style={{ fontSize: 12, marginTop: 2 }}>
                            {theme.description}
                          </div>
                        )}
                      </div>
                      <button
                        className="btn btn-sm"
                        disabled={isActive}
                        onClick={() => handlePluginToggle(theme.plugin_id, true)}
                      >
                        {isActive ? '已启用' : '启用'}
                      </button>
                    </div>
                  )
                })}
            </div>
          </div>
        </div>

        <div className="section">
          <h3>API 配置</h3>
          <div className="section-desc" style={{ marginBottom: 12 }}>
            AI 对话通道的 API 对接集中管理：多上游降级 + 备用 Key 轮换。此界面为宿主内置，不依赖
            api-config 插件。
          </div>
          <ApiConfigSection />
        </div>

        <div className="section">
          <h3>插件配置</h3>
          {configPlugins.length === 0 ? (
            <div className="card">
              <div className="muted" style={{ fontSize: 13 }}>
                暂无可配置插件。插件在 manifest 里声明 <code>config</code>{' '}
                对象后，这里即为它提供独立的配置编辑器。
              </div>
            </div>
          ) : (
            configPlugins.map((plugin) => {
              const edits = configEdits[plugin.id] || {}
              const keys = Object.keys(edits)
              return (
                <div key={plugin.id} className="card">
                  <div className="card-row">
                    <h3 style={{ fontSize: 14 }}>
                      {plugin.name || plugin.id}
                      <span className="tag" style={{ marginLeft: 8 }}>
                        {plugin.kind || 'unknown'}
                      </span>
                      <span className="tag" style={{ marginLeft: 4, opacity: 0.7 }}>
                        {plugin.version || ''}
                      </span>
                    </h3>
                    <button
                      className="btn btn-sm"
                      disabled={configSaving[plugin.id]}
                      onClick={() => savePluginConfig(plugin.id)}
                    >
                      {configSaving[plugin.id] ? '保存中...' : '保存配置'}
                    </button>
                  </div>
                  {plugin.description && (
                    <div className="muted" style={{ fontSize: 12, marginBottom: 10 }}>
                      {plugin.description}
                    </div>
                  )}
                  <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
                    {keys.map((key) => (
                      <div key={key} style={{ display: 'flex', alignItems: 'center', gap: 12 }}>
                        <label
                          title="键名"
                          style={{
                            minWidth: 120,
                            fontSize: 13,
                            color: 'var(--text)',
                            fontWeight: 500,
                          }}
                        >
                          {key}
                        </label>
                        {renderConfigField(plugin.id, key, edits[key])}
                      </div>
                    ))}
                  </div>
                  <div className="section-desc" style={{ marginBottom: 0, marginTop: 10 }}>
                    配置隔离存储在 <code>plugins.{plugin.id}</code>
                    ，可跨重启持久化；插件可在运行时装在宿主命令读取。
                  </div>
                </div>
              )
            })
          )}
        </div>

        <div className="section">
          <h3>日志</h3>
          <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', marginBottom: 12 }}>
            <select
              value={logSource}
              onChange={handleSourceChange}
              style={{
                padding: '4px 8px',
                borderRadius: 'var(--radius-sm)',
                border: '1px solid var(--border-strong)',
                background: 'var(--bg-input)',
                color: 'var(--text)',
              }}
            >
              <option value="">全部来源</option>
              <option value="system">system</option>
              <option value="rpc">rpc</option>
            </select>
            <select
              value={logLevel}
              onChange={(event) => {
                setLogLevel(event.target.value)
                isFirstLoad.current = true
              }}
              style={{
                padding: '4px 8px',
                borderRadius: 'var(--radius-sm)',
                border: '1px solid var(--border-strong)',
                background: 'var(--bg-input)',
                color: 'var(--text)',
              }}
            >
              <option value="">所有级别</option>
              <option value="INFO">INFO</option>
              <option value="WARN">WARN</option>
              <option value="ERROR">ERROR</option>
            </select>
            <button className="btn btn-sm" onClick={handleLoadLogs} disabled={logLoading}>
              {logLoading ? '加载中...' : '加载'}
            </button>
            <button className="btn btn-sm" onClick={handleExportLogs}>
              导出
            </button>
            <button className="btn btn-sm btn-danger" onClick={handleClearLogs}>
              清空
            </button>
            <span className="muted" style={{ fontSize: 12, alignSelf: 'center' }}>
              {logs.length} 条记录
            </span>
          </div>
          <div
            ref={logViewerRef}
            style={{
              maxHeight: 400,
              overflowY: 'auto',
              border: '1px solid var(--border)',
              borderRadius: 'var(--radius-sm)',
              background: 'var(--bg-elevated)',
            }}
          >
            {logs.length > 0 ? (
              logs.map((entry, index) => (
                <div
                  key={index}
                  style={{
                    padding: '4px 8px',
                    borderBottom: '1px solid var(--border)',
                    color:
                      entry.level === 'ERROR'
                        ? 'var(--danger)'
                        : entry.level === 'WARN'
                          ? 'var(--warning)'
                          : 'var(--text)',
                    fontSize: 12,
                    fontFamily: 'monospace',
                  }}
                >
                  [{entry.timestamp}] [{entry.level}] [{entry.source}] {entry.message}
                </div>
              ))
            ) : (
              <div className="muted" style={{ padding: 12, fontSize: 12 }}>
                暂无日志
              </div>
            )}
            <div ref={logEndRef} />
          </div>
        </div>
      </div>
    </div>
  )
}
