export function isTauri() {
  return typeof window !== 'undefined' && window.__TAURI_INTERNALS__ != null
}

export async function rpc(method, params = {}) {
  if (isTauri()) {
    const { invoke } = await import('@tauri-apps/api/core')
    return invoke('core_call', { method, params })
  }
  const response = await fetch('/rpc', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ method, params }),
  })
  if (!response.ok) {
    let errorBody = ''
    try {
      errorBody = await response.text()
    } catch {}
    throw new Error(`RPC HTTP ${response.status}: ${errorBody}`)
  }
  return response.json()
}

export async function rpcSoft(method, params = {}, fallback = null) {
  try {
    return await rpc(method, params)
  } catch (error) {
    console.warn(`[rpcSoft] ${method} 不可用`, error)
    return fallback
  }
}

export function probe(tag, phase, detail) {
  let detailText
  try {
    detailText = typeof detail === 'string' ? detail : JSON.stringify(detail)
  } catch {
    detailText = String(detail)
  }
  const probeMessage = `YORUPRISM_PROBE:${tag}:${phase}:${detailText}`
  try {
    console.warn(probeMessage)
  } catch {}
  rpc('core.log.probe', { tag, stat: phase, data: detailText }).catch(() => {})
}
