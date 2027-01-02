import React, { useCallback, useEffect, useRef, useState } from 'react'
import { rpcSoft } from '../core.js'

function wrapHtml(html) {
  return `<!doctype html><html><head><meta charset="utf-8">
<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:auto;box-sizing:border-box;}</style>
</head><body class="yoruprism-content-item">${html}</body></html>`
}

export default function ContentSlot({ name }) {
  const [items, setItems] = useState(null)
  const mounted = useRef(true)

  const refresh = useCallback(async () => {
    const response = await rpcSoft('core.content.list', {}, null)
    const payload = response && response.content ? response.content : null
    const entries = payload && Array.isArray(payload.entries) ? payload.entries : []
    const matching = entries.filter((entry) => entry.anchor === name)
    if (mounted.current) setItems(matching)
  }, [name])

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

  if (!items || items.length === 0) return null

  return (
    <div className="yoruprism-content-slot" data-content-anchor={name}>
      {items.map((item) => (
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
  )
}
