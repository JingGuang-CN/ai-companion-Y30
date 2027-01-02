import React, { useCallback, useEffect, useRef, useState } from 'react'
import { rpcSoft } from '../core.js'
import { loadRemoteRenderer } from '../remoteRenderer.js'

function OverlayFrame({ content, interactive }) {
  const sandbox = interactive ? 'allow-scripts allow-forms allow-modals' : 'allow-scripts'
  return (
    <iframe
      className="yoruprism-overlay-frame"
      title="插件覆盖层（iframe 舱）"
      srcDoc={content}
      sandbox={sandbox}
      loading="lazy"
    />
  )
}

function FloatCard({ overlay }) {
  return (
    <div className="yoruprism-overlay-card" title={overlay.title}>
      <div className="yoruprism-overlay-card-body">
        <OverlayFrame content={overlay.content} interactive />
      </div>
    </div>
  )
}

function PersistentEffect({ overlay }) {
  const [Component, setComponent] = useState(null)
  const [loadFailed, setLoadFailed] = useState(false)

  useEffect(() => {
    let isActive = true
    const loadEffect = () => {
      loadRemoteRenderer(overlay.renderer, overlay.id)
        .then((component) => {
          if (!isActive) return
          if (component) setComponent(component)
          else setLoadFailed(true)
        })
        .catch(() => {
          if (isActive) setLoadFailed(true)
        })
    }
    let timer = null
    if (typeof requestIdleCallback === 'function') {
      requestIdleCallback(() => loadEffect(), { timeout: 500 })
    } else {
      timer = setTimeout(loadEffect, 80)
    }
    return () => {
      isActive = false
      if (timer) clearTimeout(timer)
    }
  }, [overlay.id, overlay.renderer])

  if (!Component) return null
  const finalProps = {
    title: overlay.title,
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
  return React.createElement(Component, finalProps)
}

export default function OverlayHost() {
  const [overlays, setOverlays] = useState([])
  const mounted = useRef(true)

  const refresh = useCallback(async () => {
    if (!mounted.current) return
    const response = await rpcSoft('core.ui.overlays', {}, null)
    const overlayList = response && Array.isArray(response.overlays) ? response.overlays : null
    if (!overlayList) {
      const legacyResponse = await rpcSoft('overlay_list', {}, [])
      if (mounted.current) {
        setOverlays(Array.isArray(legacyResponse?.overlays) ? legacyResponse.overlays : [])
      }
      return
    }
    setOverlays(overlayList)
  }, [])

  useEffect(() => {
    mounted.current = true
    refresh()
    window.addEventListener('yoruprism:plugins-changed', refresh)
    return () => {
      mounted.current = false
      window.removeEventListener('yoruprism:plugins-changed', refresh)
    }
  }, [refresh])

  if (overlays.length === 0) return null

  const backgroundOverlays = overlays.filter((overlay) => overlay.slot === 'background')
  const floatingOverlays = overlays.filter((overlay) => overlay.slot === 'float')
  const effectOverlays = overlays.filter(
    (overlay) => overlay.slot === 'effects' && overlay.renderer,
  )
  const otherOverlays = overlays.filter(
    (overlay) =>
      overlay.slot !== 'background' && overlay.slot !== 'float' && overlay.slot !== 'effects',
  )
  const unknownSlots = new Map()
  for (const overlay of otherOverlays) {
    if (!unknownSlots.has(overlay.slot)) unknownSlots.set(overlay.slot, [])
    unknownSlots.get(overlay.slot).push(overlay)
  }

  return (
    <>
      {backgroundOverlays.length > 0 && (
        <div className="yoruprism-overlay-bg">
          {backgroundOverlays.map((overlay) => (
            <div key={overlay.id} className="yoruprism-overlay-bg-item">
              <OverlayFrame content={overlay.content} interactive={false} />
            </div>
          ))}
        </div>
      )}
      {floatingOverlays.map((overlay) => (
        <FloatCard key={overlay.id} overlay={overlay} />
      ))}
      {effectOverlays.length > 0 && (
        <div className="yoruprism-overlay-effects">
          {effectOverlays.map((overlay) => (
            <PersistentEffect key={overlay.id} overlay={overlay} />
          ))}
        </div>
      )}
      {Array.from(unknownSlots.entries()).map(([slot, slotOverlays]) => (
        <div key={slot} className="yoruprism-overlay-slot" data-overlay-slot={slot}>
          {slotOverlays.map((overlay) => (
            <div key={overlay.id} className="yoruprism-overlay-unknown-item">
              <OverlayFrame content={overlay.content} interactive={overlay.slot === 'float'} />
            </div>
          ))}
        </div>
      ))}
    </>
  )
}
