//
//

export function isTauri() {
  return typeof window !== 'undefined' && window.__TAURI_INTERNALS__ != null;
}

export async function rpc(method, params = {}) {
  if (isTauri()) {
    const { invoke } = await import('@tauri-apps/api/core');
    return invoke('core_call', { method, params });
  }
  const res = await fetch('/rpc', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ method, params }),
  });
  if (!res.ok) {
    let body = '';
    try { body = await res.text() } catch {}
    throw new Error(`RPC HTTP ${res.status}: ${body}`);
  }
  return res.json();
}

export async function rpcSoft(method, params = {}, fallback = null) {
  try {
    return await rpc(method, params);
  } catch (e) {
    console.warn(`[rpcSoft] ${method} 不可用`, e);
    return fallback;
  }
}

export function probe(tag, phase, detail) {
  let line;
  try {
    line = typeof detail === "string" ? detail : JSON.stringify(detail);
  } catch {
    line = String(detail);
  }
  const msg = `YORUPRISM_PROBE:${tag}:${phase}:${line}`;
  try { console.warn(msg); } catch {}
  rpc("core.log.probe", { tag, stat: phase, data: line }).catch(() => {});
}
