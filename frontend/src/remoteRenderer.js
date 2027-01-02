//
//

import React from "react";
import { rpcSoft, probe } from "./core.js";

let babelPromise = null;
const babelSrc = () => `${import.meta.env.BASE_URL || "./"}babel.min.js`;

export function ensureBabel() {
  if (!babelPromise) {
    if (typeof window !== "undefined" && window.Babel && window.Babel.transform) {
      babelPromise = Promise.resolve(window.Babel);
    } else {
      babelPromise = new Promise((resolve) => {
        const s = document.createElement("script");
        s.src = babelSrc();
        s.onload = () => resolve(window.Babel && window.Babel.transform ? window.Babel : null);
        s.onerror = () => resolve(null);
        document.head.appendChild(s);
      });
    }
  }
  return babelPromise;
}


let compileWorker = null;
let compileWorkerReady = Promise.resolve(null);
let compileWorkerPromise = null;
let pending = new Map();
let compileSeq = 0;

function getCompileWorker() {
  if (compileWorkerPromise) return compileWorkerPromise;
  if (typeof Worker === "undefined" || typeof Blob === "undefined") {
    compileWorkerPromise = Promise.resolve(null);
    return compileWorkerPromise;
  }
  compileWorkerPromise = new Promise((resolveOuter) => {
    const workerSrc = [
      "var babelUrl = null, ready = false, queue = [], loading = false;",
      "function run(msg) {",
      "  if (!ready || !babelUrl) { if (!loading) loadBabel(); queue.push(msg); return; }",
      "  try {",
      "    var result = self.Babel.transform(msg.source, {",
      "      filename: (msg.filename || 'plugin.jsx'),",
      "      presets: [['react', { runtime: 'classic' }], ['env', { modules: 'commonjs', targets: 'defaults' }]],",
      "      sourceType: 'module',",
      "    });",
      "    self.postMessage({ type: 'done', id: msg.id, code: result.code });",
      "  } catch (err) {",
      "    self.postMessage({ type: 'done', id: msg.id, error: String(err && err.message || err) });",
      "  }",
      "}",
      "function loadBabel() {",
      "  loading = true;",
      "  try {",
      "    importScripts(babelUrl);",
      "    ready = !!(self.Babel && self.Babel.transform);",
      "  } catch (err) {",
      "    self.postMessage({ type: 'ready', ok: false, error: String(err && err.message || err) });",
      "    return;",
      "  }",
      "  loading = false;",
      "  self.postMessage({ type: 'ready', ok: ready });",
      "  while (queue.length) { var q = queue.shift(); run(q); }",
      "}",
      "self.onmessage = function (e) {",
      "  var msg = e.data || {};",
      "  if (msg.type === 'init') {",
      "    babelUrl = msg.babelSrc;",
      "    if (typeof importScripts !== 'undefined') loadBabel();",
      "    else self.postMessage({ type: 'ready', ok: false, error: 'no-importScripts' });",
      "  } else if (msg.type === 'compile') {",
      "    run(msg);",
      "  }",
      "};",
    ].join("\n");
    let settled = false;
    try {
      const blob = new Blob([workerSrc], { type: "application/javascript" });
      const url = URL.createObjectURL(blob);
      const w = new Worker(url);
      w.onmessage = (e) => {
        const m = e.data || {};
        if (m.type === "ready") {
          if (!settled) {
            settled = true;
            compileWorkerReady = Promise.resolve(m.ok ? null : new Error(m.error || "worker-ready-failed"));
            m.ok ? resolveOuter(w) : resolveOuter(null);
          }
        } else if (m.type === "done") {
          const handlers = pending.get(m.id);
          pending.delete(m.id);
          if (handlers) (m.error ? handlers.reject(new Error(m.error)) : handlers.resolve(m.code));
        }
      };
      w.onerror = () => {
        if (!settled) {
          settled = true;
          compileWorkerReady = Promise.resolve(new Error("worker-error"));
          resolveOuter(null);
        }
        for (const [, h] of pending) h.reject(new Error("worker-error"));
        pending.clear();
      };
      compileWorker = w;
      w.postMessage({ type: "init", babelSrc: babelSrc() });
    } catch (e) {
      settled = true;
      resolveOuter(null);
    }
  });
  return compileWorkerPromise;
}

function babelOnWorker(source, filename) {
  return getCompileWorker().then((w) => {
    if (!w) return null;
    const id = ++compileSeq;
    return new Promise((resolve, reject) => {
      pending.set(id, { resolve, reject });
      w.postMessage({ type: "compile", id, source, filename });
    });
  });
}

export const CUSTOM_RENDERERS = new Map();
const loaded = new Map();
const inflight = new Map();

export function registerRenderer(name, component) {
  if (!name || typeof component !== "function") return;
  CUSTOM_RENDERERS.set(name, component);
}

export function unregisterRenderer(name) {
  if (!name) return;
  CUSTOM_RENDERERS.delete(name);
}

export function isBuiltinRenderer(renderer) {
  return renderer === "settings" || renderer === "plugins"
    || renderer === "about" || renderer === "device"
    || renderer === "prompt-consolidator";
}

function checkSourceSupported(renderer, source) {
  const bad = [];
  const lines = String(source).split("\n");
  lines.forEach((line, i) => {
    const t = line.trim();
    if (
      /^import\s/m.test(t)
      || /^\s*export\s+.*\s+from\s+["']/.test(t)
      || /^require\s*\(/.test(t)
      || /^import\s*\(/.test(t)
    ) {
      bad.push(`第 ${i + 1} 行：${t.slice(0, 80)}`);
    }
  });
  return bad;
}

function sourceFingerprint(source) {
  let h = 5381;
  for (let i = 0; i < source.length; i++) {
    h = ((h << 5) + h + source.charCodeAt(i)) >>> 0;
  }
  return h.toString(36);
}

let _rendererCacheDir = null;
async function getRendererCacheDir() {
  if (_rendererCacheDir) return _rendererCacheDir;
  try {
    const res = await rpcSoft("core.host.resources.dir", {}, null);
    if (res && res.dir) _rendererCacheDir = res.dir + "/_renderer_cache";
  } catch {   }
  return _rendererCacheDir;
}
function rendererCacheRel(renderer, fp) {
  const safe = String(renderer).replace(/[^\w.-]/g, "_");
  return `${safe}-${fp}.js`;
}
function b64EncodeUtf8(str) {
  try { return btoa(unescape(encodeURIComponent(str))); } catch { return null; }
}
function b64DecodeUtf8(b64) {
  try { return decodeURIComponent(escape(atob(b64))); } catch { return null; }
}
async function readRendererCache(renderer, fp) {
  const dir = await getRendererCacheDir();
  if (!dir) return null;
  try {
    const res = await rpcSoft("core.host.filesystem.read_bytes", { path: dir + "/" + rendererCacheRel(renderer, fp) }, null);
    if (res && res.content) return b64DecodeUtf8(res.content);
  } catch {   }
  return null;
}
function writeRendererCache(renderer, fp, code) {
  const b64 = b64EncodeUtf8(code);
  if (!b64) return;
  getRendererCacheDir().then((dir) => {
    if (!dir) return;
    try {
      rpcSoft("core.host.filesystem.write_bytes", { path: dir + "/" + rendererCacheRel(renderer, fp), content: b64 }, null);
    } catch {   }
  });
}

async function compileRenderer(renderer, source) {
  const bad = checkSourceSupported(renderer, source);
  if (bad.length) {
    throw new Error(
      `插件 ${renderer} 的渲染器源码包含宿主不支持的模块导入（当前为单文件协议）：\n`
      + bad.join("\n")
      + "\n如需使用第三方库，请在发布期将其预构建内联为单个 JS 文件后再放入插件目录。"
    );
  }

  let code = null;
  const fp = sourceFingerprint(source);
  const cacheKey = `yoruprism:renderer:${renderer}:${fp}`;
  let fromDisk = false;
  try { code = localStorage.getItem(cacheKey); } catch { code = null; }

  if (code) {
    probe("renderer.compile", "cache-hit", { r: renderer });
  } else {
    if (!fromDisk) {
      const diskCode = await readRendererCache(renderer, fp);
      if (diskCode) {
        code = diskCode;
        fromDisk = true;
        probe("renderer.compile", "disk-cache", { r: renderer });
      }
    }
  }

  if (fromDisk) {
    try { localStorage.setItem(cacheKey, code); } catch {   }
  } else if (!code) {
    probe("renderer.compile", "cache-miss", { r: renderer });
    const t0 = performance.now();
    let workerCode = null;
    let via = "main";
    try {
      workerCode = await babelOnWorker(source, `${renderer}.jsx`);
      if (workerCode) via = "worker";
    } catch (e) {
      console.warn(`[remote-renderer] worker 编译失败，回退主线程: ${e && e.message}`);
    }
    if (workerCode) {
      code = workerCode;
    } else {
      const Babel = await ensureBabel();
      if (!Babel) throw new Error("Babel 加载失败，无法编译插件渲染器");
      try {
        const result = Babel.transform(source, {
          filename: `${renderer}.jsx`,
          presets: [
            ["react", { runtime: "classic" }],
            ["env", { modules: "commonjs", targets: "defaults" }],
          ],
          sourceType: "module",
        });
        code = result.code;
      } catch (e) {
        throw new Error(`插件 ${renderer} 渲染器编译失败：${e && e.message}`);
      }
    }
    probe("renderer.compile", "cache-miss", { r: renderer, via, ms: Math.round(performance.now() - t0), srcLen: source.length });
    console.log(
      `[remote-renderer] ${renderer} 首次编译完成，耗时 ${Math.round(performance.now() - t0)}ms（后续走 localStorage 缓存）`
    );
    try { localStorage.setItem(cacheKey, code); } catch {   }
    writeRendererCache(renderer, fp, code);
  }

  code = code
    .replace(/window\.YoruPrism\.React/g, "React")
    .replace(/window\.React/g, "React");

  let factory;
  try {
    factory = new Function("React", `"use strict";
var module = { exports: {} };
var exports = module.exports;
${code}
return module.exports.default;`);
  } catch (e) {
    throw new Error(`插件 ${renderer} 渲染器创建失败：${e && e.message}`);
  }

  let Comp;
  try {
    Comp = factory(React);
  } catch (e) {
    throw new Error(`插件 ${renderer} 渲染器执行失败（请检查源码是否能独立运行）：${e && e.message}`);
  }
  if (typeof Comp !== "function") {
    throw new Error(
      `插件 ${renderer} 渲染器未导出默认组件函数（实际得到 ${typeof Comp}）。`
      + "请在文件末尾写 export default MyPage;"
    );
  }
  return Comp;
}

export async function loadRemoteRenderer(renderer, entryId) {
  if (!renderer || isBuiltinRenderer(renderer)) return null;
  if (loaded.has(renderer)) return loaded.get(renderer);
  if (inflight.has(renderer)) return inflight.get(renderer);

  const p = (async () => {
    const t0 = performance.now();
    try {
      const res = await rpcSoft("core.ui.renderer.invoke", { entry_id: entryId }, null);
      probe("renderer.load", "invoke", { r: renderer, ms: Math.round(performance.now() - t0) });
      const data = (res && res.renderer) ? res.renderer
        : (res && res.response && res.response.renderer) ? res.response.renderer
        : res || null;
      const source = data && typeof data.source === "string" && data.source.length
        ? data.source : null;
      if (!source) { probe("renderer.load", "no-source", { r: renderer }); return null; }
      const Comp = await compileRenderer(renderer, source);
      registerRenderer(renderer, Comp);
      loaded.set(renderer, Comp);
      probe("renderer.load", "ready", { r: renderer, totalMs: Math.round(performance.now() - t0) });
      return Comp;
    } catch (e) {
      console.error(`[remote-renderer] ${renderer} 加载失败:`, e);
      probe("renderer.load", "error", { r: renderer, e: String((e && e.message) || e) });
      return null;
    } finally {
      inflight.delete(renderer);
    }
  })();
  inflight.set(renderer, p);
  return p;
}

export function unregisterRemoteRenderer(renderer) {
  if (!renderer) return;
  loaded.delete(renderer);
  inflight.delete(renderer);
  unregisterRenderer(renderer);
}

export function clearRemoteRendererCache() {
  for (const name of Array.from(loaded.keys())) unregisterRenderer(name);
  loaded.clear();
  inflight.clear();
}
