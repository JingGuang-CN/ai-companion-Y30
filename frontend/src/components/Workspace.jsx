import React, { Component, forwardRef, useImperativeHandle } from 'react'
import PlaceholderPage from '../pages/PlaceholderPage.jsx'
import SettingsPage from '../pages/SettingsPage.jsx'
import PluginsPage from '../pages/PluginsPage.jsx'
import AboutPage from '../pages/AboutPage.jsx'
import DevicePage from '../pages/DevicePage.jsx'
import PromptConsolidatorPage from '../pages/PromptConsolidatorPage.jsx'
import { CUSTOM_RENDERERS, loadRemoteRenderer } from '../remoteRenderer.js'

export const BUILTIN_RENDERERS = {
  settings: SettingsPage,
  plugins: PluginsPage,
  about: AboutPage,
  device: DevicePage,
  'prompt-consolidator': PromptConsolidatorPage,
}

function resolveRenderer(name) {
  if (BUILTIN_RENDERERS[name]) return BUILTIN_RENDERERS[name]
  if (CUSTOM_RENDERERS.has(name)) return CUSTOM_RENDERERS.get(name)
  return RemoteRendererBridge
}

class PluginErrorBoundary extends Component {
  constructor(props) {
    super(props)
    this.state = { error: null }
  }
  static getDerivedStateFromError(error) {
    return { error }
  }
  componentDidCatch(error) {
    console.error('[YoruPrism] 插件渲染器崩溃：', error && (error.message || error))
  }
  render() {
    if (this.state.error) {
      const renderError = this.state.error
      return (
        <PlaceholderPage
          title={this.props.title || '插件页面'}
          note={String((renderError && renderError.message) || renderError)}
        />
      )
    }
    return this.props.children
  }
}

function RemoteRendererBridge({ title, method, entry, entryId, service, pluginId }) {
  const rendererName = (entry && entry.renderer) || ''
  const resolvedEntryId = entryId || (entry && entry.id) || ''
  const [state, setState] = React.useState({ component: null, failed: false })

  React.useEffect(() => {
    let isActive = true
    loadRemoteRenderer(rendererName, resolvedEntryId)
      .then((component) => {
        if (!isActive) return
        setState(component ? { component, failed: false } : { component: null, failed: true })
      })
      .catch(() => {
        if (isActive) setState({ component: null, failed: true })
      })
    return () => {
      isActive = false
    }
  }, [rendererName, resolvedEntryId])

  if (state.component) {
    const entryData = entry && entry.id ? entry : null
    const finalProps = {
      title: title || rendererName || (entryData && entryData.title) || resolvedEntryId,
      service: service || (entryData && entryData.service),
      method: method,
      pluginId: pluginId || (entryData && entryData.plugin_id),
      entry: entryData,
      React,
      hooks: {
        useState: React.useState,
        useEffect: React.useEffect,
        useRef: React.useRef,
        useMemo: React.useMemo,
        useCallback: React.useCallback,
        useContext: React.useContext,
        useReducer: React.useReducer,
      },
    }
    return React.createElement(state.component, finalProps)
  }
  if (state.failed) {
    return (
      <PlaceholderPage
        title={title || rendererName}
        note="该插件渲染器未提供源码，或宿主运行时加载失败。"
      />
    )
  }
  return (
    <div className="page">
      <div className="loading">
        <div className="spinner" />
        加载插件渲染器 {rendererName || '...'}...
      </div>
    </div>
  )
}

const Workspace = forwardRef(({ activeEntry, entries = [], onActiveChange }, ref) => {
  useImperativeHandle(ref, () => ({
    openPage: (entryId) => {
      if (onActiveChange) onActiveChange(entryId)
    },
  }))

  const defaultEntry = { id: 'settings', title: '设置', renderer: 'settings' }
  const entry = activeEntry || defaultEntry
  const PageComponent = resolveRenderer(entry.renderer)
  const pageTitle = entry.title || entry.renderer || '插件页面'

  return (
    <div className="workspace-host">
      <PluginErrorBoundary title={pageTitle}>
        <PageComponent
          title={entry.title}
          service={entry.service}
          method={entry.method}
          pluginId={entry.plugin_id}
          entry={entry}
          entryId={entry.id}
        />
      </PluginErrorBoundary>
    </div>
  )
})

Workspace.displayName = 'Workspace'

export default Workspace
