// Y30 生态：插件前端渲染器动态加载器（方案 A · props 注入式）。
//
// 膜原则落点：宿主前端是静态构建产物，构建时不可能知道未来会装什么插件。
// 于是宿主提供"运行时取源码 + 编译注册"的基础设施：Workspace 遇到一个尚未
// 本地注册的 renderer 名时，经 core.ui.renderer.invoke 取该插件渲染器源码
// （manifest 声明的 source 相对路径），用 @babel/standalone 把 JSX 编译成
// 浏览器可执行 JS，再注册到 CUSTOM_RENDERERS。卸载插件 = 揭膜。
//
// 协议（方案 A · 与旧版的关键差异）：
//  - 插件组件固定为 `function MyPage(props)`，React 与 hooks 由宿主在渲染时
//    通过 props 注入（props.React / props.hooks）。插件源码不再假设
//    window.React 存在；旧写法 `window.Y30.React` 仍兼容（编译期替换为注入
//    React 参数，保证与 props.React 同一实例）。
//  - 编译直接返回模块的默认导出组件，不做包装调用，根除历史"组件被预调用 /
//    props 为 null / 状态误存 element"类问题。
//  - 单文件约束：源码不允许 import/require（new Function 上下文无模块系统）。
//    需要第三方库的插件，请在发布期用 esbuild 等预构建内联成单个文件。

import React from "react";
import { rpcSoft, probe } from "./core.js";

// @babel/standalone 是 UMD/全局脚本。Vite dev（esbuild 预构建）对它的 CommonJS
// 互操作会丢 default 导出；生产（rollup）则能拿到。为统一，直接以静态脚本方式
// 加载 public/babel.min.js（UMD 加载后自会设置 window.Babel），编译前用
// ensureBabel() 兜底。
let babelPromise = null;
const babelSrc = () => `${import.meta.env.BASE_URL || "./"}babel.min.js`;

/**
 * 确保 Babel 在主线程就绪（仅用于兜底与探测；编译本身走 Web Worker）。
 * @returns {Promise<object|null>} window.Babel（不可用时为 null，不抛错）
 */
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

// ─── Web Worker 编译（根治首屏卡死）────────────────────────────────────────
// Babel standalone 编译一个 JSX 文件约需数百 ms~数秒，若跑在主线程会冻结整棵
// React 树（历史"点击主题颜色后整窗无响应"的根因）。这里将 transform 移入一个
// 常驻 Worker：主线程只做收发包与 new Function 执行（毫秒级），编译期间 UI 全可点。

let compileWorker = null;
let compileWorkerReady = Promise.resolve(null);
let compileWorkerPromise = null;
let pending = new Map();
let compileSeq = 0;

function getCompileWorker() {
  if (compileWorkerPromise) return compileWorkerPromise;
  if (typeof Worker === "undefined" || typeof Blob === "undefined") {
    compileWorkerPromise = Promise.resolve(null); // 无 Worker 环境：回退主线程编译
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

/** 经 Worker 编译；环境不支持时返回 null（调用方回退主线程）。 */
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

/// 注册表内聚在本模块：加载器（本文件）与渲染器（Workspace）共用同一份，
/// 避免跨模块循环依赖导致的 "CUSTOM_RENDERERS 未定义" 类问题。
export const CUSTOM_RENDERERS = new Map();
const loaded = new Map();
const inflight = new Map();

/** 注册自定义页面渲染器；同名覆盖、可重复调用。 */
export function registerRenderer(name, component) {
  if (!name || typeof component !== "function") return;
  CUSTOM_RENDERERS.set(name, component);
}

/** 反注册自定义页面渲染器（插件停用/卸载/更新后调用）。 */
export function unregisterRenderer(name) {
  if (!name) return;
  CUSTOM_RENDERERS.delete(name);
}

/** 判断这个 renderer 是否宿主内置（无需远程加载）。 */
export function isBuiltinRenderer(renderer) {
  return renderer === "settings" || renderer === "plugins"
    || renderer === "about" || renderer === "device"
    || renderer === "prompt-consolidator";
}

/**
 * 编译前静态检查：单文件协议下不允许模块导入。
 * @returns {string[]} 不合法语句列表（空数组 = 通过）
 */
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

/**
 * 简单源码指纹（djb2）。用于给编译产物做持久化缓存 key：
 * 插件源码未变时，重启后直接复用缓存代码（new Function 执行 ≈ 毫秒级），
 * 避免每次冷启动进入插件页都要重新 Babel 编译（约数秒）。
 */
function sourceFingerprint(source) {
  let h = 5381;
  for (let i = 0; i < source.length; i++) {
    h = ((h << 5) + h + source.charCodeAt(i)) >>> 0;
  }
  return h.toString(36);
}

// ─── 磁盘缓存：编译产物落盘到宿主资源目录，冷启动免 Babel ──────────────────
// localStorage 在 Tauri 生产环境（tauri://localhost 原始来源）可能不跨启动持久，
// 导致每个 effects 渲染器冷启动都 cache-miss、主线程重编译数百 ms（应用冻结）。
// 这里把编译出的 JS 写到宿主资源目录 _renderer_cache/ 下，按「渲染器名+源码指纹」
// 作 key：插件源码未变时，重启直接读盘 + new Function（毫秒级），彻底移除反复冻结。
let _rendererCacheDir = null;
async function getRendererCacheDir() {
  if (_rendererCacheDir) return _rendererCacheDir;
  try {
    const res = await rpcSoft("core.host.resources.dir", {}, null);
    if (res && res.dir) _rendererCacheDir = res.dir + "/_renderer_cache";
  } catch { /* 环境不支持时回退 localStorage/每次编译 */ }
  return _rendererCacheDir;
}
function rendererCacheRel(renderer, fp) {
  // 渲染器名可能含路径分隔符，仅保留安全字符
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
  } catch { /* 读盘失败回退 */ }
  return null;
}
function writeRendererCache(renderer, fp, code) {
  const b64 = b64EncodeUtf8(code);
  if (!b64) return;
  getRendererCacheDir().then((dir) => {
    if (!dir) return;
    try {
      rpcSoft("core.host.filesystem.write_bytes", { path: dir + "/" + rendererCacheRel(renderer, fp), content: b64 }, null);
    } catch { /* 写盘失败不影响功能 */ }
  });
}

/**
 * 把插件 JSX 源码编译成 React 组件。
 * - Babel preset-react（classic runtime）把 JSX 转成 React.createElement；
 * - preset-env（modules: commonjs）把 `export default` 转成 CommonJS；
 * - new Function("React", ...) 注入宿主 React（与 window.Y30.React 同一实例），
 *   插件 JSX 中 `React.createElement` 与旧写法 `window.Y30.React` 全部指向它；
 * - 返回模块默认导出的组件函数，不做任何包装。
 * - 编译产物按源码指纹缓存到 localStorage：插件未改动则免 Babel。
 */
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
  const cacheKey = `y30:renderer:${renderer}:${fp}`;
  let fromDisk = false;
  try { code = localStorage.getItem(cacheKey); } catch { code = null; }

  if (code) {
    probe("renderer.compile", "cache-hit", { r: renderer });
  } else {
    // 冷启动首选读盘缓存（Tauri 下 localStorage 不一定跨启动持久）。
    // 读盘是异步 RPC、不占主线程，命中则完全跳过 Babel（new Function 毫秒级）。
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
    try { localStorage.setItem(cacheKey, code); } catch { /* setItem 失败忽略 */ }
  } else if (!code) {
    probe("renderer.compile", "cache-miss", { r: renderer });
    const t0 = performance.now();
    // 优先 Web Worker 编译：Babel standalone transform 约数百 ms~数秒，
    // 若跑在主线程会冻结整棵 React 树（历史"点击主题颜色后整窗无响应"根因）。
    // Worker 不可用时（无 Worker/Blob 环境、importScripts 失败等）回退主线程。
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
    try { localStorage.setItem(cacheKey, code); } catch { /* 存储不可用时忽略 */ }
    // 落盘：下一次冷启动直接读盘跳过 Babel（异步写盘，不等待）
    writeRendererCache(renderer, fp, code);
  }

  // 旧写法兼容：插件源码若显式写 window.Y30.React / window.React，
  // 统一替换为注入参数，确保与 props.React 同一实例。
  code = code
    .replace(/window\.Y30\.React/g, "React")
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

/**
 * 从 backend 获取并注册一个远端渲染器（幂等，可安全重复调用）。
 * @returns {Promise<Component|null>} 组件；拿不到源码/编译失败返回 null。
 */
export async function loadRemoteRenderer(renderer, entryId) {
  if (!renderer || isBuiltinRenderer(renderer)) return null;
  if (loaded.has(renderer)) return loaded.get(renderer);
  if (inflight.has(renderer)) return inflight.get(renderer);

  const p = (async () => {
    const t0 = performance.now();
    try {
      const res = await rpcSoft("core.ui.renderer.invoke", { entry_id: entryId }, null);
      probe("renderer.load", "invoke", { r: renderer, ms: Math.round(performance.now() - t0) });
      // 后端 ok() 返回 { type, status, renderer: {...} }；可能嵌套在 response 里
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

/** 反注册某个 renderer（同时清缓存与注册表），下次解析重新取源码。 */
export function unregisterRemoteRenderer(renderer) {
  if (!renderer) return;
  loaded.delete(renderer);
  inflight.delete(renderer);
  unregisterRenderer(renderer);
}

/**
 * 全量清除远程渲染器缓存（loaded + inflight + CUSTOM_RENDERERS）。
 * 插件启用/停用/卸载后调用，强制下次打开插件页时重新向宿主拉取最新 renderer.jsx，
 * 实现「改插件无需重启应用」的热更新。
 */
export function clearRemoteRendererCache() {
  for (const name of Array.from(loaded.keys())) unregisterRenderer(name);
  loaded.clear();
  inflight.clear();
}