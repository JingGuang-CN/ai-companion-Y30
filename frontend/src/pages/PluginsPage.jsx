import React, { useState, useEffect, useRef } from 'react'
import { rpc, rpcSoft, isTauri } from '../core.js'
import { open } from '@tauri-apps/plugin-dialog'
import {
  subscribeTheme,
  getThemeState,
  applyTheme,
  reloadThemes,
  syncHooks,
  LAYER_LABELS,
  setPluginActive,
} from '../theme.js'
import { clearRemoteRendererCache } from '../remoteRenderer.js'

export default function PluginsPage() {
  const [plugins, setPlugins] = useState([])
  const [loading, setLoading] = useState(true)
  const [loadingError, setLoadingError] = useState(null)
  const [toast, setToast] = useState('')
  const mounted = useRef(true)
  const [working, setWorking] = useState(false)
  const [installDir, setInstallDir] = useState('')
  const [themeState, setThemeState] = useState(getThemeState)

  const showToast = (message, durationMs = 2500) => {
    setTimeout(() => setToast(''), durationMs)
    setToast(message)
  }

  useEffect(() => {
    mounted.current = true
    setLoading(true)
    setLoadingError(null)
    rpcSoft('core.plugins.list', {}, null)
      .then((response) => {
        if (mounted.current) {
          setPlugins(Array.isArray(response?.plugins) ? response.plugins : [])
        }
      })
      .catch((error) => {
        if (mounted.current) {
          setLoadingError(`加载插件清单失败: ${error}`)
        }
      })
      .finally(() => {
        if (mounted.current) setLoading(false)
      })
    rpcSoft('core.plugins.install_dir_path', {}, null)
      .then((response) => {
        if (mounted.current && response?.path) {
          setInstallDir(response.path)
        }
      })
      .catch(() => {})
    return () => {
      mounted.current = false
    }
  }, [])

  useEffect(() => {
    const unsubscribe = subscribeTheme((snapshot) => setThemeState(snapshot))
    return () => unsubscribe()
  }, [])

  const notifyPluginsChanged = (pluginId) => {
    window.dispatchEvent(
      new CustomEvent('yoruprism:plugins-changed', { detail: { plugin_id: pluginId || null } }),
    )
  }

  const applyAppearance = async (themeId) => {
    const applied = await applyTheme(themeId)
    if (applied) {
      showToast(applied && themeId === 'default' ? '已恢复默认外观' : '已应用该主题外观')
    }
  }

  const togglePluginTheme = async (pluginId, active) => {
    await setPluginActive(pluginId, active)
    clearRemoteRendererCache()
    showToast(active ? `已启用「${pluginId}」` : `已停用「${pluginId}」`)
  }

  const reloadPlugins = async () => {
    try {
      const response = await rpc('core.plugins.list', {})
      if (mounted.current) {
        setPlugins(Array.isArray(response?.plugins) ? response.plugins : [])
      }
      await reloadThemes()
      await syncHooks()
    } catch (error) {
      showToast(`刷新失败: ${error}`)
    }
  }

  const togglePlugin = async (plugin, enabled) => {
    try {
      const response = await rpc('core.plugins.set_enabled', { id: plugin.id, enabled })
      if (Array.isArray(response?.plugins)) setPlugins(response.plugins)
      clearRemoteRendererCache()
      showToast(`已${enabled ? '启用' : '停用'}「${plugin.name || plugin.id}」`)
      notifyPluginsChanged(null)
    } catch (error) {
      showToast(`操作失败: ${error}`)
    }
  }

  const uninstallPlugin = async (plugin) => {
    if (working) return
    setWorking(true)
    try {
      await rpc('core.plugins.uninstall', { id: plugin.id })
      setPlugins((previous) => previous.filter((candidate) => candidate.id !== plugin.id))
      clearRemoteRendererCache()
      showToast(`已卸载「${plugin.name || plugin.id}」`)
      notifyPluginsChanged(plugin.id)
    } catch (error) {
      showToast(`卸载失败: ${error}`)
    } finally {
      setWorking(false)
    }
  }

  const pickDir = async () => {
    if (!isTauri()) return
    try {
      const selected = await open({ directory: true, multiple: false })
      if (selected && !working) {
        const directory = Array.isArray(selected) ? selected[0] : selected
        setInstallDir(directory)
        await doInstall(directory)
      }
    } catch (error) {
      console.warn('[PluginsPage] 文件夹选择失败:', error)
      showToast(`文件夹选择失败: ${error}`)
    }
  }

  const doInstall = async (directory) => {
    if (!directory || working) return
    setWorking(true)
    try {
      await rpc('core.plugins.install_dir', { dir: directory })
      await reloadPlugins()
      setInstallDir('')
      showToast(`已从目录安装插件: ${directory}`)
      notifyPluginsChanged(null)
    } catch (error) {
      showToast(`安装失败: ${error}`, 4000)
    } finally {
      setWorking(false)
    }
  }

  const handleInstallDir = async () => {
    if (working) return
    if (isTauri()) {
      await pickDir()
    } else {
      if (installDir) await doInstall(installDir)
    }
  }

  const openPluginDir = async () => {
    try {
      await rpc('core.plugins.open_dir', {})
      showToast(`已打开插件文件夹`)
    } catch (error) {
      showToast(`打开失败: ${error}`)
    }
  }

  const isTauriApp = isTauri()

  return (
    <div className="page">
      <div className="page-header">
        <h2>插件管理</h2>
        <div className="page-header-actions">
          <button className="btn btn-sm" onClick={reloadPlugins} title="重新加载">
            刷新
          </button>
          <button
            className="btn btn-sm"
            disabled={working}
            onClick={handleInstallDir}
            title="从本地目录安装插件（需包含 plugin.json）"
          >
            安装文件夹
          </button>
          <button
            className="btn btn-sm"
            onClick={openPluginDir}
            title="在文件管理器中打开插件所在文件夹"
          >
            插件文件夹
          </button>
        </div>
      </div>

      <div className="page-content">
        <div className="section-desc">
          YoruPrism 采用「一切皆插件」架构：核心仅内置系统 / 设置 / 插件 /
          关于，其余能力由插件扩展。
          这里管理插件的启用、停用与安装；插件具体运行逻辑由宿主运行时（Sidecar）加载。
          甚至「外观主题」本身也是插件——在下方装上某个主题插件，即可切换到该 UI 风格。
          支持「多层膜」混搭：不同 UI 层次（色彩/按钮/对话框等）可独立选择不同主题。
        </div>

        {themeState.themes.length > 1 && (
          <div className="section" style={{ marginTop: 16 }}>
            <h3>外观主题（独立膜）</h3>
            <div className="section-desc" style={{ marginBottom: 8 }}>
              每个主题插件贡献一个独立膜，启用即叠加，停用即揭膜。
            </div>
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
              {themeState.themes.map((theme) => {
                if (theme.builtin) return null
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
                      onClick={() => togglePluginTheme(theme.plugin_id, true)}
                    >
                      {isActive ? '已启用' : '启用'}
                    </button>
                  </div>
                )
              })}
            </div>
          </div>
        )}

        <div className="section" style={{ marginTop: 16 }}>
          <h3>快速安装</h3>
          <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
            <button
              className="btn btn-sm btn-primary"
              onClick={handleInstallDir}
              disabled={working}
              title={
                isTauriApp
                  ? '打开系统文件夹选择对话框，选中的插件目录将直接安装'
                  : '在下方输入插件目录路径后点击安装'
              }
            >
              {working ? '安装中...' : isTauriApp ? '选择文件夹并安装' : '安装'}
            </button>
            {!isTauriApp && (
              <>
                <input
                  type="text"
                  placeholder="输入插件目录路径..."
                  value={installDir}
                  onChange={(event) => setInstallDir(event.target.value)}
                  style={{
                    flex: 1,
                    minWidth: 200,
                    padding: '6px 10px',
                    borderRadius: 'var(--radius-sm)',
                    border: '1px solid var(--border-strong)',
                    background: 'var(--bg-input)',
                    color: 'var(--text)',
                  }}
                />
                <button
                  className="btn btn-sm"
                  onClick={() => doInstall(installDir)}
                  disabled={working || !installDir}
                >
                  确认安装
                </button>
              </>
            )}
          </div>
          <p className="muted" style={{ fontSize: 12, marginTop: 8 }}>
            插件目录需包含 <code>plugin.json</code> 清单文件。
            {isTauriApp ? '点击上方按钮选择插件所在文件夹，选中即自动安装。' : ''}
          </p>
        </div>

        {loading ? (
          <div className="loading">
            <div className="spinner" />
            加载中...
          </div>
        ) : loadingError ? (
          <div className="empty-state">
            <div className="icon">⚠</div>
            <div className="text">加载插件清单失败</div>
            <div className="empty-hint">{loadingError}</div>
            <button className="btn btn-sm" onClick={reloadPlugins}>
              重试
            </button>
          </div>
        ) : plugins.length === 0 ? (
          <div className="empty-state">
            <div className="icon">▦</div>
            <div className="text">暂无插件</div>
            <div className="empty-hint">
              当前插件目录为空。你可以通过「选择文件夹」添加插件。 插件目录：
              {installDir || '（未设置）'}
            </div>
          </div>
        ) : (
          <div className="plugin-list">
            {plugins.map((plugin) => (
              <div key={plugin.id} className={`plugin-card ${!plugin.enabled ? 'disabled' : ''}`}>
                <div className="plugin-body">
                  <div className="plugin-icon">
                    <span className="plugin-icon-glyph">▦</span>
                  </div>
                  <div className="plugin-info">
                    <div className="plugin-name">
                      {plugin.name || plugin.id}
                      <span className="plugin-version">v{plugin.version}</span>
                      {plugin.bundled ? (
                        <span className="tag tag-bundled">内置</span>
                      ) : (
                        <span className="tag tag-user">用户安装</span>
                      )}
                      {plugin.kind && <span className="tag tag-kind">{plugin.kind}</span>}
                    </div>
                    {plugin.description && <div className="plugin-desc">{plugin.description}</div>}
                    {plugin.author && (
                      <div className="plugin-meta">
                        <span className="plugin-id">{plugin.id}</span>
                        <span>· {plugin.author}</span>
                        {plugin.depends?.length > 0 && (
                          <span>· 依赖: {plugin.depends.join(', ')}</span>
                        )}
                      </div>
                    )}
                    {plugin.runtime && (
                      <div className="plugin-meta">
                        <span className="tag tag-runtime">
                          运行时: {plugin.runtime.command || '未知'}
                        </span>
                        {plugin.runtime.args?.length > 0 && (
                          <span>· 参数: {plugin.runtime.args.join(' ')}</span>
                        )}
                      </div>
                    )}
                    {plugin.provides?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-service">服务</span>
                        {plugin.provides.map((service, serviceIndex) => (
                          <span key={serviceIndex} className="tag tag-service-item">
                            {service.name}
                            {service.version ? `@${service.version}` : ''}
                          </span>
                        ))}
                      </div>
                    )}
                    {plugin.subscribes?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-event">事件</span>
                        {plugin.subscribes.map((subscription, subscriptionIndex) => (
                          <span key={subscriptionIndex} className="tag tag-event-item">
                            {subscription.topic}
                            {subscription.method ? `→${subscription.method}` : ''}
                          </span>
                        ))}
                      </div>
                    )}
                    {plugin.parses?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-parser">解析</span>
                        {plugin.parses.map((parser, parserIndex) => (
                          <span key={parserIndex} className="tag tag-parser-item">
                            {parser.name || parser.id}
                          </span>
                        ))}
                      </div>
                    )}
                    {plugin.prompts?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-prompt">提示词</span>
                        <span>{plugin.prompts.length} 条</span>
                      </div>
                    )}
                    {plugin.ui && (
                      <div className="plugin-meta">
                        <span className="tag tag-ui">UI</span>
                        {plugin.ui.slots?.length > 0 && (
                          <span>· 槽位: {plugin.ui.slots.join(', ')}</span>
                        )}
                        {plugin.ui.entries?.length > 0 && (
                          <span>· 条目: {plugin.ui.entries.length}</span>
                        )}
                      </div>
                    )}
                    {plugin.permissions?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-perm">权限</span>
                        {plugin.permissions.map((permission, permissionIndex) => (
                          <span key={permissionIndex} className="tag tag-perm-item">
                            {typeof permission === 'string'
                              ? permission
                              : permission.type || JSON.stringify(permission)}
                          </span>
                        ))}
                      </div>
                    )}
                    {plugin.path && (
                      <div className="plugin-meta">
                        <span className="plugin-path" title={plugin.path}>
                          {plugin.path}
                        </span>
                      </div>
                    )}
                  </div>
                </div>
                <div className="plugin-actions">
                  {!plugin.bundled && (
                    <button
                      className="btn btn-sm btn-danger"
                      onClick={() => uninstallPlugin(plugin)}
                      disabled={working}
                      title="卸载该插件（连同插件目录一起删除）"
                    >
                      卸载
                    </button>
                  )}
                  <label className="toggle-switch" title={plugin.enabled ? '点击停用' : '点击启用'}>
                    <input
                      type="checkbox"
                      checked={plugin.enabled}
                      onChange={(event) => togglePlugin(plugin, event.target.checked)}
                      disabled={working}
                    />
                    <span className="toggle-slider" />
                  </label>
                </div>
              </div>
            ))}
          </div>
        )}

        {toast && <div className="toast">{toast}</div>}
      </div>
    </div>
  )
}
