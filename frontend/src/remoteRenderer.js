import React from 'react'
import { rpcSoft, probe } from './core.js'

let babelPromise = null
const babelSrc = () => `${import.meta.env.BASE_URL || './'}babel.min.js`

export function ensureBabel() {
  if (!babelPromise) {
    if (typeof window !== 'undefined' && window.Babel && window.Babel.transform) {
      babelPromise = Promise.resolve(window.Babel)
    } else {
      babelPromise = new Promise((resolve) => {
        const script = document.createElement('script')
        script.src = babelSrc()
        script.onload = () => resolve(window.Babel && window.Babel.transform ? window.Babel : null)
        script.onerror = () => resolve(null)
        document.head.appendChild(script)
      })
    }
  }
  return babelPromise
}

let compileWorker = null
let compileWorkerReady = Promise.resolve(null)
let compileWorkerPromise = null
let pendingCompiles = new Map()
let compileRequestSeq = 0

function getCompileWorker() {
  if (compileWorkerPromise) return compileWorkerPromise
  if (typeof Worker === 'undefined' || typeof Blob === 'undefined') {
    compileWorkerPromise = Promise.resolve(null)
    return compileWorkerPromise
  }
  compileWorkerPromise = new Promise((resolveWorker) => {
    const workerSrc = [
      'var babelUrl = null, ready = false, queue = [], loading = false;',
      'function run(msg) {',
      '  if (!ready || !babelUrl) { if (!loading) loadBabel(); queue.push(msg); return; }',
      '  try {',
      '    var result = self.Babel.transform(msg.source, {',
      "      filename: (msg.filename || 'plugin.jsx'),",
      "      presets: [['react', { runtime: 'classic' }], ['env', { modules: 'commonjs', targets: 'defaults' }]],",
      "      sourceType: 'module',",
      '    });',
      "    self.postMessage({ type: 'done', id: msg.id, code: result.code });",
      '  } catch (err) {',
      "    self.postMessage({ type: 'done', id: msg.id, error: String(err && err.message || err) });",
      '  }',
      '}',
      'function loadBabel() {',
      '  loading = true;',
      '  try {',
      '    importScripts(babelUrl);',
      '    ready = !!(self.Babel && self.Babel.transform);',
      '  } catch (err) {',
      "    self.postMessage({ type: 'ready', ok: false, error: String(err && err.message || err) });",
      '    return;',
      '  }',
      '  loading = false;',
      "  self.postMessage({ type: 'ready', ok: ready });",
      '  while (queue.length) { var q = queue.shift(); run(q); }',
      '}',
      'self.onmessage = function (e) {',
      '  var msg = e.data || {};',
      "  if (msg.type === 'init') {",
      '    babelUrl = msg.babelSrc;',
      "    if (typeof importScripts !== 'undefined') loadBabel();",
      "    else self.postMessage({ type: 'ready', ok: false, error: 'no-importScripts' });",
      "  } else if (msg.type === 'compile') {",
      '    run(msg);',
      '  }',
      '};',
    ].join('\n')
    let settled = false
    try {
      const blob = new Blob([workerSrc], { type: 'application/javascript' })
      const url = URL.createObjectURL(blob)
      const worker = new Worker(url)
      worker.onmessage = (event) => {
        const message = event.data || {}
        if (message.type === 'ready') {
          if (!settled) {
            settled = true
            compileWorkerReady = Promise.resolve(
              message.ok ? null : new Error(message.error || 'worker-ready-failed'),
            )
            message.ok ? resolveWorker(worker) : resolveWorker(null)
          }
        } else if (message.type === 'done') {
          const handler = pendingCompiles.get(message.id)
          pendingCompiles.delete(message.id)
          if (handler)
            message.error ? handler.reject(new Error(message.error)) : handler.resolve(message.code)
        }
      }
      worker.onerror = () => {
        if (!settled) {
          settled = true
          compileWorkerReady = Promise.resolve(new Error('worker-error'))
          resolveWorker(null)
        }
        for (const [, handler] of pendingCompiles) handler.reject(new Error('worker-error'))
        pendingCompiles.clear()
      }
      compileWorker = worker
      worker.postMessage({ type: 'init', babelSrc: babelSrc() })
    } catch {
      settled = true
      resolveWorker(null)
    }
  })
  return compileWorkerPromise
}

function babelOnWorker(source, filename) {
  return getCompileWorker().then((worker) => {
    if (!worker) return null
    const requestId = ++compileRequestSeq
    return new Promise((resolve, reject) => {
      pendingCompiles.set(requestId, { resolve, reject })
      worker.postMessage({ type: 'compile', id: requestId, source, filename })
    })
  })
}

export const CUSTOM_RENDERERS = new Map()
const loadedRenderers = new Map()
const inflightLoads = new Map()

export function registerRenderer(name, component) {
  if (!name || typeof component !== 'function') return
  CUSTOM_RENDERERS.set(name, component)
}

export function unregisterRenderer(name) {
  if (!name) return
  CUSTOM_RENDERERS.delete(name)
}

export function isBuiltinRenderer(renderer) {
  return (
    renderer === 'settings' ||
    renderer === 'plugins' ||
    renderer === 'about' ||
    renderer === 'device' ||
    renderer === 'prompt-consolidator'
  )
}

function checkSourceSupported(renderer, source) {
  const unsupported = []
  const sourceLines = String(source).split('\n')
  sourceLines.forEach((line, lineIndex) => {
    const trimmed = line.trim()
    if (
      /^import\s/m.test(trimmed) ||
      /^\s*export\s+.*\s+from\s+["']/.test(trimmed) ||
      /^require\s*\(/.test(trimmed) ||
      /^import\s*\(/.test(trimmed)
    ) {
      unsupported.push(`第 ${lineIndex + 1} 行：${trimmed.slice(0, 80)}`)
    }
  })
  return unsupported
}

function sourceFingerprint(source) {
  let hash = 5381
  for (let index = 0; index < source.length; index++) {
    hash = ((hash << 5) + hash + source.charCodeAt(index)) >>> 0
  }
  return hash.toString(36)
}

let rendererCacheDir = null
async function getRendererCacheDir() {
  if (rendererCacheDir) return rendererCacheDir
  try {
    const response = await rpcSoft('core.host.resources.dir', {}, null)
    if (response && response.dir) rendererCacheDir = response.dir + '/_renderer_cache'
  } catch {}
  return rendererCacheDir
}
function rendererCacheFileName(renderer, fingerprint) {
  const sanitizedName = String(renderer).replace(/[^\w.-]/g, '_')
  return `${sanitizedName}-${fingerprint}.js`
}
function b64EncodeUtf8(text) {
  try {
    return btoa(unescape(encodeURIComponent(text)))
  } catch {
    return null
  }
}
function b64DecodeUtf8(encoded) {
  try {
    return decodeURIComponent(escape(atob(encoded)))
  } catch {
    return null
  }
}
async function readRendererCache(renderer, fingerprint) {
  const cacheDir = await getRendererCacheDir()
  if (!cacheDir) return null
  try {
    const response = await rpcSoft(
      'core.host.filesystem.read_bytes',
      { path: cacheDir + '/' + rendererCacheFileName(renderer, fingerprint) },
      null,
    )
    if (response && response.content) return b64DecodeUtf8(response.content)
  } catch {}
  return null
}
function writeRendererCache(renderer, fingerprint, code) {
  const encoded = b64EncodeUtf8(code)
  if (!encoded) return
  getRendererCacheDir().then((cacheDir) => {
    if (!cacheDir) return
    try {
      rpcSoft(
        'core.host.filesystem.write_bytes',
        { path: cacheDir + '/' + rendererCacheFileName(renderer, fingerprint), content: encoded },
        null,
      )
    } catch {}
  })
}

async function compileRenderer(renderer, source) {
  const unsupported = checkSourceSupported(renderer, source)
  if (unsupported.length) {
    throw new Error(
      `插件 ${renderer} 的渲染器源码包含宿主不支持的模块导入（当前为单文件协议）：\n` +
        unsupported.join('\n') +
        '\n如需使用第三方库，请在发布期将其预构建内联为单个 JS 文件后再放入插件目录。',
    )
  }

  let code = null
  const fingerprint = sourceFingerprint(source)
  const cacheKey = `yoruprism:renderer:${renderer}:${fingerprint}`
  let loadedFromDisk = false
  try {
    code = localStorage.getItem(cacheKey)
  } catch {
    code = null
  }

  if (code) {
    probe('renderer.compile', 'cache-hit', { r: renderer })
  } else {
    if (!loadedFromDisk) {
      const diskCode = await readRendererCache(renderer, fingerprint)
      if (diskCode) {
        code = diskCode
        loadedFromDisk = true
        probe('renderer.compile', 'disk-cache', { r: renderer })
      }
    }
  }

  if (loadedFromDisk) {
    try {
      localStorage.setItem(cacheKey, code)
    } catch {}
  } else if (!code) {
    probe('renderer.compile', 'cache-miss', { r: renderer })
    const startedAt = performance.now()
    let workerCode = null
    let compiledVia = 'main'
    try {
      workerCode = await babelOnWorker(source, `${renderer}.jsx`)
      if (workerCode) compiledVia = 'worker'
    } catch (error) {
      console.warn(`[remote-renderer] worker 编译失败，回退主线程: ${error && error.message}`)
    }
    if (workerCode) {
      code = workerCode
    } else {
      const babel = await ensureBabel()
      if (!babel) throw new Error('Babel 加载失败，无法编译插件渲染器')
      try {
        const result = babel.transform(source, {
          filename: `${renderer}.jsx`,
          presets: [
            ['react', { runtime: 'classic' }],
            ['env', { modules: 'commonjs', targets: 'defaults' }],
          ],
          sourceType: 'module',
        })
        code = result.code
      } catch (error) {
        throw new Error(`插件 ${renderer} 渲染器编译失败：${error && error.message}`)
      }
    }
    probe('renderer.compile', 'cache-miss', {
      r: renderer,
      via: compiledVia,
      ms: Math.round(performance.now() - startedAt),
      srcLen: source.length,
    })
    console.log(
      `[remote-renderer] ${renderer} 首次编译完成，耗时 ${Math.round(performance.now() - startedAt)}ms（后续走 localStorage 缓存）`,
    )
    try {
      localStorage.setItem(cacheKey, code)
    } catch {}
    writeRendererCache(renderer, fingerprint, code)
  }

  code = code.replace(/window\.YoruPrism\.React/g, 'React').replace(/window\.React/g, 'React')

  let factory
  try {
    factory = new Function(
      'React',
      `"use strict";
var module = { exports: {} };
var exports = module.exports;
${code}
return module.exports.default;`,
    )
  } catch (error) {
    throw new Error(`插件 ${renderer} 渲染器创建失败：${error && error.message}`)
  }

  let Component
  try {
    Component = factory(React)
  } catch (error) {
    throw new Error(
      `插件 ${renderer} 渲染器执行失败（请检查源码是否能独立运行）：${error && error.message}`,
    )
  }
  if (typeof Component !== 'function') {
    throw new Error(
      `插件 ${renderer} 渲染器未导出默认组件函数（实际得到 ${typeof Component}）。` +
        '请在文件末尾写 export default MyPage;',
    )
  }
  return Component
}

export async function loadRemoteRenderer(renderer, entryId) {
  if (!renderer || isBuiltinRenderer(renderer)) return null
  if (loadedRenderers.has(renderer)) return loadedRenderers.get(renderer)
  if (inflightLoads.has(renderer)) return inflightLoads.get(renderer)

  const loadPromise = (async () => {
    const startedAt = performance.now()
    try {
      const response = await rpcSoft('core.ui.renderer.invoke', { entry_id: entryId }, null)
      probe('renderer.load', 'invoke', {
        r: renderer,
        ms: Math.round(performance.now() - startedAt),
      })
      const rendererPayload =
        response && response.renderer
          ? response.renderer
          : response && response.response && response.response.renderer
            ? response.response.renderer
            : response || null
      const source =
        rendererPayload &&
        typeof rendererPayload.source === 'string' &&
        rendererPayload.source.length
          ? rendererPayload.source
          : null
      if (!source) {
        probe('renderer.load', 'no-source', { r: renderer })
        return null
      }
      const Component = await compileRenderer(renderer, source)
      registerRenderer(renderer, Component)
      loadedRenderers.set(renderer, Component)
      probe('renderer.load', 'ready', {
        r: renderer,
        totalMs: Math.round(performance.now() - startedAt),
      })
      return Component
    } catch (error) {
      console.error(`[remote-renderer] ${renderer} 加载失败:`, error)
      probe('renderer.load', 'error', { r: renderer, e: String((error && error.message) || error) })
      return null
    } finally {
      inflightLoads.delete(renderer)
    }
  })()
  inflightLoads.set(renderer, loadPromise)
  return loadPromise
}

export function unregisterRemoteRenderer(renderer) {
  if (!renderer) return
  loadedRenderers.delete(renderer)
  inflightLoads.delete(renderer)
  unregisterRenderer(renderer)
}

export function clearRemoteRendererCache() {
  for (const name of Array.from(loadedRenderers.keys())) unregisterRenderer(name)
  loadedRenderers.clear()
  inflightLoads.clear()
}
