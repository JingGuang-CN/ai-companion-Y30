import React, { useCallback, useEffect, useRef, useState } from 'react'
import { rpcSoft } from '../core.js'

function wrapHtml(html) {
  return `<!doctype html><html><head><meta charset="utf-8">
<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:auto;box-sizing:border-box;}</style>
</head><body class="yoruprism-content-item">${html}</body></html>`
}

export default function ContentHostFallback() {
  const [groups, setGroups] = useState(null) // [{anchor, items[]}]
  const mounted = useRef(true)

  const refresh = useCallback(async () => {
    const response = await rpcSoft('core.content.list', {}, null)
    const payload = response && response.content ? response.content : null
    const entries = payload && Array.isArray(payload.entries) ? payload.entries : []
    const knownAnchors =
      payload && Array.isArray(payload.known_anchors) ? payload.known_anchors : []
    const byAnchor = new Map()
    for (const entry of entries) {
      if (knownAnchors.includes(entry.anchor)) continue
      if (!byAnchor.has(entry.anchor)) byAnchor.set(entry.anchor, [])
      byAnchor.get(entry.anchor).push(entry)
    }
    const nextGroups = Array.from(byAnchor.entries()).map(([anchor, items]) => ({
      anchor,
      items: items.sort((first, second) => (first.order ?? 0) - (second.order ?? 0)),
    }))
    if (mounted.current) setGroups(nextGroups)
  }, [])

  useEffect(() => {
    mounted.current = true
    refresh()
    const handleChanged = () => refresh()
    window.addEventListener('yoruprism:plugins-changed', handleChanged)
    return () => {
      mounted.current = false
      window.removeEventListener('yoruprism:plugins-changed', handleChanged)
    }
  }, [refresh])

  if (!groups || groups.length === 0) return null

  return (
    <div className="yoruprism-content-host-fallback">
      {groups.map((group) => (
        <div
          key={group.anchor}
          className="yoruprism-content-anchor"
          data-content-anchor={group.anchor}
        >
          <div className="yoruprism-content-anchor-name">{group.anchor}</div>
          {group.items.map((item) => (
            <div
              key={item.id}
              className="yoruprism-content-item"
              data-content-id={item.id}
              title={item.title || item.id}
            >
              <iframe
                className="yoruprism-content-frame"
                title={item.title || item.id}
                srcDoc={wrapHtml(item.html)}
                sandbox="allow-scripts allow-forms allow-modals"
                loading="lazy"
              />
            </div>
          ))}
        </div>
      ))}
    </div>
  )
}
