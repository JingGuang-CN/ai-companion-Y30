// Y30 前端 → backend 桥的统一入口。
//
// - Tauri 环境（桌面窗口）：走 invoke("core_call", { method, params })
// - 浏览器环境（开发 / 调试）：走 fetch('/rpc')
//
// 自动检测：window.__TAURI_INTERNALS__ 存在则判定为 Tauri 环境。
// 注意：必须在函数内动态检查，不能用模块级常量，
// 因为 Tauri 在模块加载后异步注入该全局变量。

/** 动态检测是否在 Tauri 环境中（每次调用时检查，避免模块加载时序问题） */
export function isTauri() {
  return typeof window !== 'undefined' && window.__TAURI_INTERNALS__ != null;
}

/**
 * 调用 backend RPC。
 * @param {string} method  完整方法名，如 "core.plugins.list" / "app_exit"
 * @param {object} params
 * @returns {Promise<any>} backend 返回的 JSON
 */
export async function rpc(method, params = {}) {
  if (isTauri()) {
    // Tauri 模式：需要动态 import 避免浏览器环境下模块加载失败
    const { invoke } = await import('@tauri-apps/api/core');
    return invoke('core_call', { method, params });
  }
  // 浏览器模式：Vite dev server 的 y30Bridge 插件提供 /rpc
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

/** 软调用：失败不抛，返回 fallback（供只想"尽力拿数据"的展示层用）。 */
export async function rpcSoft(method, params = {}, fallback = null) {
  try {
    return await rpc(method, params);
  } catch (e) {
    console.warn(`[rpcSoft] ${method} 不可用`, e);
    return fallback;
  }
}

/**
 * 前端探针：把运行态关键数据点同步打到 console 并异步上报宿主日志
 * （source="probe"，落盘到 .y30-data/logs/app.ndjson），供离线诊断。
 * phase 用 "start/end/hit" 等语义词，方便 grep。Y30PROBE 前缀便于过滤。
 */
export function probe(tag, phase, detail) {
  let line;
  try {
    line = typeof detail === "string" ? detail : JSON.stringify(detail);
  } catch {
    line = String(detail);
  }
  const msg = `Y30PROBE:${tag}:${phase}:${line}`;
  try { console.warn(msg); } catch {}
  // 异步上报，绝不阻塞主流程；失败静默。
  rpc("core.log.probe", { tag, stat: phase, data: line }).catch(() => {});
}
