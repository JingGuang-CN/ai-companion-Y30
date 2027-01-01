// Y30 UI 插件独立膜引擎（双层架构 v2）
//
// 架构：双层阶梯注入
//   Layer 1（底层）：宿主主 UI 主题颜色修改器 → 固定 ID "y30:host-theme"，
//                    对应 <style id="y30-theme-plugin-y30:host-theme">
//                    由 core.theme.colors.get/set 读写，持久化到 config.json 的 themeColors 字段。
//   Layer 2（顶层）：各主题插件（theme-color-changer 等）→ 独立 <style id="y30-theme-plugin-{plugin_id}">
//                    由插件的 theme.getEffective 动态提供，用户自定义持久化在插件自身。
//
// 层叠规则（CSS 层叠）：
//   - Layer 1 始终注入在最底层（最先渲染，order 最小）
//   - Layer 2 插件按 order 升序注入（大的在后 = 靠上），覆盖 Layer 1
//   - 插件未装载 / theme.getEffective 返回空 → Layer 1 的颜色直接生效，不会被静态 manifest 覆盖
//
// 揭膜原则：卸载插件 = 删除对应 style 元素，宿主 Layer 1 永不被触碰。
// 卸载插件后恢复的颜色 = Layer 1 宿主存储的颜色（不是 manifest 静态默认值）。

import { rpcSoft, probe } from "./core.js";

/** Y30 插件命名空间前缀，避免插件与宿主 / 其他插件 ID 冲突 */
export const Y30_NAMESPACE = "y30:";

/** 宿主内置插件的命名空间（不与任何第三方插件冲突） */
export const BUILTIN_PLUGIN_NS = Y30_NAMESPACE + "builtin";

/** 默认主题层（兼容旧语义，插件不得使用此字符串作为自己的 plugin_id） */
export const DEFAULT_LAYER = "default";

/** 宿主主 UI 主题颜色修改器的固定 plugin_id（双层架构的底层锚点） */
export const HOST_THEME_PLUGIN_ID = "y30:host-theme";

const BUILTIN = {
  id: "default",
  plugin_id: BUILTIN_PLUGIN_NS,
  name: "默认外观",
  description: "内置 Fluent 风格，含浅色/深色两套",
  builtin: true,
  layer: DEFAULT_LAYER,
  order: 0,
};

let themes = [BUILTIN];
// 活跃插件集：plugin_id -> true
let activePlugins = new Set([BUILTIN_PLUGIN_NS]);
let activeGlobalId = "default";
const listeners = new Set();

// 宿主层主题颜色缓存（light/dark token maps）
// 初始值与 host default_config 保持一致，由 core.theme.colors.get 异步刷新
let hostColors = { light: {}, dark: {} };
let hostColorsLoaded = false;

const metaCache = new Map();

export const LAYER_LABELS = {
  default: "整体",
  colors: "色彩",
  buttons: "按钮",
  chat: "对话框",
  wallpaper: "壁纸",
  layout: "布局",
};

function emit() {
  const snapshot = {
    themes: themes.map((t) => ({ ...t })),
    activeGlobalId,
    activePlugins: [...activePlugins],
    active: getActiveSummary(),
  };
  for (const fn of [...listeners]) fn(snapshot);
}

function getActiveSummary() {
  const result = { plugins: [] };
  for (const pid of [...activePlugins]) {
    const t = themes.find((th) => th.plugin_id === pid);
    if (t) {
      result.plugins.push({ id: t.id, name: t.name, layer: t.layer, order: t.order });
    }
  }
  const global = themes.find((t) => t.id === activeGlobalId) || BUILTIN;
  result.global = { id: global.id, name: global.name };
  return result;
}

export function getThemeState() {
  return {
    themes: themes.map((t) => ({ ...t })),
    activeGlobalId,
    activePlugins: [...activePlugins],
    active: getActiveSummary(),
  };
}

export function subscribeTheme(fn) {
  listeners.add(fn);
  return () => listeners.delete(fn);
}

function varsToCss(map) {
  if (!map) return "";
  return Object.entries(map)
    .filter(([k, v]) => k && v != null)
    .map(([k, v]) => `${k}:${v};`)
    .join("");
}

// core.theme.colors.get 偶发无响应会让 initThemes 永久 await，从而跳过 restoreBackground，
// 冷启动背景/主题恢复不执行。此 helper 给预加载调用加一个固定上界：超时取哨兵，不阻塞后续恢复。
const PRELOAD_TIMEOUT_MS = 2500;
const TIMED_OUT = Symbol("preload-timeout");
function withPreloadTimeout(p) {
  return Promise.race([
    p,
    new Promise((resolve) => {
      setTimeout(() => resolve(TIMED_OUT), PRELOAD_TIMEOUT_MS);
    }),
  ]);
}

/**
 * 预加载宿主层主题颜色，确保 renderPlugins 能拿到最新值。
 * 在 initThemes 中调用一次；后续由插件变更事件驱动刷新。
 * 注意：此函数绝不允许阻塞 initThemes —— colors.get 挂起时 2.5s 后取哨兵回落 fallback。
 */
async function preloadHostColors() {
  const t0 = performance.now();
  try {
    const res = await withPreloadTimeout(rpcSoft("core.theme.colors.get", {}, null));
    if (res === TIMED_OUT) {
      probe("theme.preload", "timeout", { ms: Math.round(performance.now() - t0), fallback: true });
      hostColors = {
        light: { ...HOST_COLORS_FALLBACK.light },
        dark: { ...HOST_COLORS_FALLBACK.dark },
      };
      hostColorsLoaded = true;
    } else {
      const colors = res && res.colors;
      if (colors && typeof colors === "object") {
        hostColors = {
          light: typeof colors.light === "object" ? colors.light : {},
          dark: typeof colors.dark === "object" ? colors.dark : {},
        };
        hostColorsLoaded = true;
        probe("theme.hostColors", "hit", { ms: Math.round(performance.now() - t0), light: !!hostColors.light, dark: !!hostColors.dark });
      } else {
        hostColors = { light: { ...HOST_COLORS_FALLBACK.light }, dark: { ...HOST_COLORS_FALLBACK.dark } };
        hostColorsLoaded = true;
        probe("theme.hostColors", "empty", { ms: Math.round(performance.now() - t0), res });
      }
    }
  } catch {
    hostColors = {
      light: { ...HOST_COLORS_FALLBACK.light },
      dark: { ...HOST_COLORS_FALLBACK.dark },
    };
    hostColorsLoaded = true;
    probe("theme.hostColors", "error", { ms: Math.round(performance.now() - t0) });
  }
}

/**
 * 按 order 升序注入每个活跃插件的 CSS 到独立 <style> 元素。
 * 双层阶梯架构：
 *   1. 先注入宿主层（Layer 1，固定 ID "y30:host-theme"）
 *   2. 再注入各插件层（Layer 2，按 order 升序，大的靠上）
 * 插件未装载或 theme.getEffective 返回空时，直接保持 Layer 1 的颜色，
 * 不回落至静态 manifest（避免覆盖用户修改）。
 */
async function renderPlugins() {
  // ── Layer 1：注入宿主主 UI 主题颜色（始终在最底层） ──
  if (hostColorsLoaded) {
    setPluginCSS(HOST_THEME_PLUGIN_ID, varsToCss(hostColors.light), varsToCss(hostColors.dark), "");
  }

  // ── Layer 2：注入各主题插件（按 order 升序，大的在后 = 靠上） ──
  const activeThemes = themes
    .filter((t) => activePlugins.has(t.plugin_id) && !t.builtin)
    .sort((a, b) => a.order - b.order || a.plugin_id.localeCompare(b.plugin_id));

  // 清空所有插件 style 元素（Layer 2 全部重建）。
  // 跳过已由插件页自行注入且内容不为空的 style 元素，避免覆盖用户自定义主题色。
  // 插件页通过 injectCssFromMaps 写入的 CSS 是用户最新选择，优先级高于本处的静态查询结果。
  for (const style of document.querySelectorAll("[id^='y30-theme-plugin-']")) {
    const pid = style.id.replace("y30-theme-plugin-", "");
    if (pid === HOST_THEME_PLUGIN_ID) continue; // Layer 1 不重建
    if (style.textContent && style.textContent.trim().length > 10) {
      // 插件页已有活跃注入，跳过重建，保留用户自定义颜色
      continue;
    }
    style.remove();
  }

  for (const t of activeThemes) {
    // 1) 缓存优先：插件页本地持久化的用户自定义 tokens 是权威来源。
    //    getEffective 在插件 overrides 未落盘 / 插件 RPC 未就绪时会回退到清单静态青色，
    //    用它覆盖缓存会把用户选的颜色（如红色）重置为默认青色。因此先读 localStorage。
    let cached = null;
    try { cached = JSON.parse(localStorage.getItem(`y30:${t.plugin_id}:css-tokens`) || "null"); } catch { cached = null; }
    const cl = (cached && cached.light && Object.keys(cached.light).length) ? cached.light : null;
    const cd = (cached && cached.dark) ? cached.dark : {};
    if (cl) {
      setPluginCSS(t.plugin_id, varsToCss(cl), varsToCss(cd), "");
      probe("theme.render", "cache-hit", { p: t.plugin_id });
      continue;
    }
    probe("theme.render", "cache-miss", { p: t.plugin_id });
    // 2) 无缓存：用插件实时返回的有效 tokens（含用户覆盖）
    const live = await rpcSoft("core.plugin.rpc", {
      plugin_id: t.plugin_id,
      method: "theme.getEffective",
      params: {},
    }, null);
    const plResp = live && live.response;
    const liveRes = plResp && plResp.result;
    const liveLight = liveRes && typeof liveRes.light === "object" ? liveRes.light : null;
    const liveDark = liveRes && typeof liveRes.dark === "object" ? liveRes.dark : null;
    if ((liveLight && Object.keys(liveLight).length) || (liveDark && Object.keys(liveDark).length)) {
      setPluginCSS(t.plugin_id, varsToCss(liveLight || {}), varsToCss(liveDark || {}), "");
      continue;
    }
    // 3) 都无：不写任何 CSS（保持 Layer 1 宿主颜色），也不缓存到 metaCache
    //    这样卸载插件后颜色自然回归宿主存储值，不会被静态 manifest 覆盖
  }
}

function setPluginCSS(pluginId, rootVars, darkVars, customCss = "") {
  const elId = `y30-theme-plugin-${pluginId}`;
  const css = `\n:root{${rootVars}}\nhtml[data-theme="dark"]{${darkVars}}\n${customCss}\n`;
  let el = document.getElementById(elId);
  if (css.trim() || rootVars || darkVars) {
    if (!el) {
      el = document.createElement("style");
      el.id = elId;
      document.head.appendChild(el);
    }
    el.textContent = css;
  } else if (el) {
    el.remove();
  }
}

// 宿主资源目录（缓存，后台只读一次）：背景图等用户资产持久化于此。
let _resDirCache = null;
async function getResourceDir() {
  if (_resDirCache) return _resDirCache;
  try {
    const res = await rpcSoft("core.host.resources.dir", {}, null);
    if (res && res.dir) { _resDirCache = res.dir; }
  } catch {}
  return _resDirCache;
}

/**
 * 读回已写入宿主资源目录的背景资源，返回其 dataURL（用于立即显示）。
 * rel 是相对资源目录的路径，如 "theme-color-changer/bg.png"。
 */
async function readResourceImage(rel, mime) {
  const dir = await getResourceDir();
  if (!dir || !rel) { probe("theme.bg", "no-resdir", { rel }); return null; }
  try {
    const res = await rpcSoft("core.host.filesystem.read_bytes", { path: dir + "/" + rel }, null);
    if (res && res.content) {
      const mt = mime || "image/png";
      probe("theme.bg", "read-ok", { rel, len: res.content.length });
      return "data:" + mt + ";base64," + res.content;
    }
    probe("theme.bg", "read-empty", { rel });
  } catch (e) {
    probe("theme.bg", "read-error", String((e && e.message) || e));
  }
  return null;
}

/**
 * 启动时恢复插件保存的背景快照：
 *  - 内置 css 预设、自定义图片（dataURL 旧快照）可跨启动完整恢复；
 *  - 图片文件快照（kind=image-file）已 copy 到宿主资源目录，读回字节重建；
 *  - 自定义视频/超大图受读写限制无法持久化，等待用户进主题页重新选择。
 * overlay 复用插件注入时的固定 id "y30-bg-overlay"。
 */
async function restoreBackground() {
  try {
    const raw = localStorage.getItem("y30:theme-color-changer:bg-snapshot");
    if (!raw) { probe("theme.bg", "no-snapshot", {}); return; }
    const snap = JSON.parse(raw);
    const old = document.getElementById("y30-bg-overlay");
    const t = Math.max(0, Math.min(100, Number(snap && snap.opacity) || 0));
    const op = String((100 - t) / 100);
    // 图片文件快照：从宿主资源目录读回字节 → 内存 dataURL → 注入
    if (snap && snap.kind === "image-file" && snap.rel) {
      const dataUrl = await readResourceImage(snap.rel, snap.mime);
      if (dataUrl) {
        if (old) old.remove();
        const el = document.createElement("div");
        el.id = "y30-bg-overlay";
        el.style.cssText = "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none;background:#000;background-image:url('" + dataUrl + "');background-position:center;background-size:cover;background-repeat:no-repeat";
        el.style.opacity = op;
        document.body.appendChild(el);
        probe("theme.bg", "restored-image-file", { rel: snap.rel, opacity: Number(snap.opacity) || 0 });
        return;
      }
      probe("theme.bg", "image-file-missing", { rel: snap.rel });
      return;
    }
    // 自定义图片（旧 dataURL 快照）：兼容已存快照
    if (snap && snap.kind === "image" && snap.content && snap.content.indexOf("data:image/") === 0) {
      if (old) old.remove();
      const el = document.createElement("div");
      el.id = "y30-bg-overlay";
      el.style.cssText = "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none;background:#000;background-image:url('" + snap.content + "');background-position:center;background-size:cover;background-repeat:no-repeat";
      el.style.opacity = op;
      document.body.appendChild(el);
      probe("theme.bg", "restored-image", { opacity: Number(snap.opacity) || 0 });
      return;
    }
    if (!snap || snap.kind !== "css" || !snap.content) { probe("theme.bg", "skip", { kind: snap && snap.kind, hasContent: !!snap && !!snap.content }); return; }
    if (old) old.remove();
    const el = document.createElement("div");
    el.id = "y30-bg-overlay";
    el.style.cssText = "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none";
    el.style.opacity = op;
    el.innerHTML = snap.content;
    document.body.appendChild(el);
    probe("theme.bg", "restored", { kind: snap.kind, opacity: Number(snap.opacity) || 0 });
  } catch (e) {
    probe("theme.bg", "error", String((e && e.message) || e));
  }
}

/**
 * 启用/禁用某个插件主题。
 * 停用 = 删除对应 style 元素（揭膜）
 */
export async function setPluginActive(pluginId, active) {
  if (active) {
    activePlugins.add(pluginId);
  } else {
    activePlugins.delete(pluginId);
  }
  if (!active && pluginId !== "default") {
    metaCache.delete(pluginId);
  }
  await renderPlugins();
  // 持久化
  rpcSoft("core.config.set", { activePlugins: [...activePlugins] }, null);
  localStorage.setItem("y30-active-plugins", JSON.stringify([...activePlugins]));
  emit();
  return true;
}

/**
 * 旧版全局应用（兼容）
 */
export async function applyTheme(id) {
  const target = themes.find((t) => t.id === id) || (id === "default" ? BUILTIN : null);
  if (!target) return false;
  activeGlobalId = target.id;
  // 全局模式：停用所有分层插件，只保留 builtin
  activePlugins = new Set([BUILTIN_PLUGIN_NS]);
  metaCache.clear();
  try {
    await renderPlugins();
  } catch (e) {
    console.warn("[y30/theme] 应用主题失败，回退内置", e);
  }
  rpcSoft("core.config.set", { uiTheme: id }, null);
  localStorage.setItem("y30-ui-theme", id);
  emit();
  return true;
}

/**
 * 设置宿主层主题颜色（双层架构 - 底层锚点）。
 * 调用后自动重新渲染，所有插件卸载后的颜色均从此处恢复。
 */
export async function setHostThemeColors(light, dark) {
  const result = await rpcSoft("core.theme.colors.set", { light, dark }, null);
  if (result) {
    hostColors = { light: light || {}, dark: dark || {} };
    hostColorsLoaded = true;
    await renderPlugins();
    emit();
  }
  return result;
}

/**
 * 获取宿主层主题颜色（双层架构 - 底层锚点）。
 */
export async function getHostThemeColors() {
  if (!hostColorsLoaded) {
    await preloadHostColors();
  }
  return { light: { ...hostColors.light }, dark: { ...hostColors.dark } };
}

/** 每个前端源码构建都会更新的唯一戳，用于判定窗口是否加载到「最新构建的 dist」。
 *  若某次冷启动日志里搜不到此戳，说明窗口跑的是陈旧 bundle。 */
const BUNDLE_STAMP = "y30-bundle@" + __BUILD_TIMESTAMP__;

/**
 * 层级栈探针：抓取运行时"到底谁盖谁"的实锤证据，用于诊断"背景盖住 UI"类层叠问题。
 * 核心手段：document.elementFromPoint(中心/左上) 直接取当前屏幕该点**最顶层元素**及其
 * 祖先链的 position/z-index/背景 —— 不靠 CSS 推理，直接看浏览器实际绘制顺序。
 * 输出经 probe 落盘 app.ndjson（source=probe），浏览器与 shell 各跑一次即对比出差异。
 */
function describeLayerEl(el) {
  if (!el) return null;
  const cs = window.getComputedStyle(el);
  return {
    node: el.nodeName.toLowerCase(),
    id: el.id || "",
    cls: (typeof el.className === "string" && el.className) || "",
    pos: cs.position,
    z: cs.zIndex,
    op: cs.opacity,
    pointer: cs.pointerEvents,
    bg: cs.backgroundColor,
  };
}
/**
 * 找出"全屏 + 有可见背景"的候选覆盖元素：遍历所有元素，取 position:fixed、
 * 覆盖近整视口、背景非全透明者，按 z 倒序。命中即为"谁盖住 UI"的直接元凶。
 */
function findCoverCandidates() {
  const vw = window.innerWidth, vh = window.innerHeight;
  const hits = [];
  const all = document.body ? document.body.getElementsByTagName("*") : [];
  let guard = 0;
  for (let i = 0; i < all.length && guard < 4000; i++, guard++) {
    const el = all[i];
    const cs = window.getComputedStyle(el);
    if (cs.position !== "fixed" && cs.position !== "absolute") continue;
    const r = el.getBoundingClientRect();
    // 覆盖近整视口
    if (r.width < vw * 0.8 || r.height < vh * 0.8) continue;
    // 排除透明/不可见
    if (parseFloat(cs.opacity || "1") === 0) continue;
    const match = (cs.backgroundColor || "").match(/rgba?\(([^)]+)\)/);
    let bgAlpha = 1;
    if (match) {
      const parts = match[1].split(",").map((s) => parseFloat(s));
      if (parts.length === 4) bgAlpha = parts[3];
      else if (parts[3] === undefined && !cs.backgroundImage) bgAlpha = 1;
    }
    if (bgAlpha < 0.05 && !cs.backgroundImage) continue;
    const hasImg = cs.backgroundImage && cs.backgroundImage !== "none";
    if (bgAlpha < 0.05 && !hasImg) continue;
    hits.push({
      node: el.nodeName.toLowerCase(), id: el.id || "",
      cls: (typeof el.className === "string" && el.className) || "",
      pos: cs.position, z: cs.zIndex, op: cs.opacity,
      bg: cs.backgroundColor, bgImg: hasImg, cover: `${Math.round(r.width)}x${Math.round(r.height)}`,
    });
    if (hits.length >= 12) break;
  }
  return hits.sort((a, b) => Number(b.z) - Number(a.z));
}
function dumpLayers(tag) {
  try {
    const cx = Math.floor(window.innerWidth / 2);
    const cy = Math.floor(window.innerHeight / 2);
    const top = document.elementFromPoint(cx, cy);
    const chain = [];
    let n = top, guard = 0;
    while (n && guard++ < 14) { chain.push(describeLayerEl(n)); n = n.parentElement; }
    const bodyChildren = Array.from(document.body.children).map(describeLayerEl).filter(Boolean);
    const payload = {
      win: { w: window.innerWidth, h: window.innerHeight },
      centerTop: describeLayerEl(top),
      centerChain: chain,
      tlTop: describeLayerEl(document.elementFromPoint(2, 2)),
      bodyChildren: bodyChildren,
      coverCandidates: findCoverCandidates(),
    };
    probe("theme.layer", tag, payload);
  } catch (e) {
    probe("theme.layer", "error", String((e && e.message) || e));
  }
}

/**
 * 初始化：拉取主题清单 + 恢复插件状态 + 预加载宿主层颜色并应用。
 */
export async function initThemes() {
  // 第一个探针：包版本戳。命中此戳 = 窗口确实加载到本次构建的最新前端。
  probe("kernel", "bundle-version", { stamp: BUNDLE_STAMP });
  probe("theme.init", "start", {});
  // 基线层级栈：在背景/插件注入前任取 DOM 实际层叠（诊断"背景盖 UI"用）
  dumpLayers("before");
  const [listRes, cfgRes] = await Promise.all([
    rpcSoft("core.ui.themes.list", {}, null),
    rpcSoft("core.config.get", {}, null),
  ]);
  const list = (listRes && Array.isArray(listRes.themes) ? listRes.themes : [])
    .filter((t) => t && t.id);
  themes = [BUILTIN, ...list];

  // 恢复活跃插件配置
  const localPlugins = localStorage.getItem("y30-active-plugins");
  const storedPlugins = cfgRes && cfgRes.config && cfgRes.config.activePlugins;
  if (storedPlugins !== undefined && storedPlugins !== null && Array.isArray(storedPlugins)) {
    activePlugins = new Set(storedPlugins);
  } else if (localPlugins) {
    try { activePlugins = new Set(JSON.parse(localPlugins)); } catch {}
  }
  probe("theme.init", "config", { themes: list.map((t) => t.id), active: [...activePlugins] });

  // 兼容旧版全局主题
  const local = localStorage.getItem("y30-ui-theme");
  const storedGlobal = (cfgRes && cfgRes.config && cfgRes.config.uiTheme) || local;
  if (storedGlobal && themes.some((t) => t.id === storedGlobal)) {
    activeGlobalId = storedGlobal;
  }

  // 确保 builtin 始终在 activePlugins 中（default 层兜底）
  activePlugins.add(BUILTIN_PLUGIN_NS);

  // 让"设置过主题色"的已安装插件在启动时也全局应用：
  // 只要该插件写过 css-tokens 缓存（即有用户自定义颜色），即视为用户启用过它。
  // activePlugins 若未持久化/被重置，也能保证主题色在打开应用的那一刻即覆盖。
  for (const t of themes) {
    if (t.id && t.id !== BUILTIN_PLUGIN_NS && !activePlugins.has(t.id)) {
      try {
        const cached = localStorage.getItem(`y30:${t.id}:css-tokens`);
        if (cached && JSON.parse(cached).light) activePlugins.add(t.id);
      } catch {}
    }
  }

  // 预加载宿主层颜色并渲染。
  // 关键路径上绝不 await colors.get：shell 的 core_call 是同步阻塞 IPC（按 request_id
  // 串行匹配），colors.get 响应一旦匹配不上会把整个主线程冻住，连 setTimeout 都加不进
  // 队列——这正是此前 initThemes 永久卡死、超时兜底不生效的根因。改为后台刷新：
  // renderPlugins/restoreBackground 直接走 localStorage 缓存 + 资源目录，持久化即刻生效。
  probe("theme.init", "render-start", {});
  preloadHostColors().then(() => {
    // colors 若能回来（不阻塞时）再补一次渲染，让 Layer 1 宿主颜色也尽早落地
    renderPlugins();
    emit();
  }).catch(() => {});
  await renderPlugins();
  probe("theme.init", "render-done", {});
  // 恢复插件设置的背景（CSS 预设 / 资源目录图片 / 旧 dataURL 快照）
  await restoreBackground();
  probe("theme.init", "bg-done", {});
  // 注入后的层级栈：确认此时屏幕中心/左上最顶层是 UI 而非 #y30-bg-overlay
  dumpLayers("after");
  // 运行时层级捕捉：任何插件启/停（y30:plugins-changed）后延时 dump 一次层叠，
  // 直接捕捉"开启主题颜色插件 → UI 被盖住"那一瞬的实际最顶层元素与覆盖候选。
  window.removeEventListener("y30:plugins-changed", onPluginsChangedLayer);
  window.addEventListener("y30:plugins-changed", onPluginsChangedLayer);
  probe("theme.init", "end", { active: [...activePlugins] });
  emit();
  return getThemeState();
}

/** 插件清单变更后延时 dump 层级（等 React 重新挂载浮层/页面后再采样）。 */
function onPluginsChangedLayer() {
  setTimeout(() => dumpLayers("plugin-changed"), 60);
  setTimeout(() => dumpLayers("plugin-changed-late"), 600);
}

/**
 * 刷新主题清单（插件安装/卸载后调用），保留当前选择。
 */
export async function reloadThemes() {
  try {
    const listRes = await rpcSoft("core.ui.themes.list", {}, null);
    const list = (listRes && Array.isArray(listRes.themes) ? listRes.themes : [])
      .filter((t) => t && t.id);
    themes = [BUILTIN, ...list];
    // 过滤掉已卸载的插件
    for (const pid of [...activePlugins]) {
      if (pid !== "default" && !themes.some((t) => t.plugin_id === pid)) {
        activePlugins.delete(pid);
      }
    }
    if (activeGlobalId !== "default" && !themes.some((t) => t.id === activeGlobalId)) {
      activeGlobalId = "default";
    }
    metaCache.clear();
    // 刷新宿主层颜色（插件卸载后可能触发颜色回归）
    await preloadHostColors();
    await renderPlugins();
    emit();
  } catch (e) {
    console.warn("[y30/theme] 刷新主题清单失败", e);
  }
}

/** 获取所有已安装主题（按 layer 分组） */
export function getThemesByLayer() {
  const groups = { default: [BUILTIN] };
  for (const t of themes) {
    if (t.builtin) continue;
    const layer = t.layer || "default";
    if (!groups[layer]) groups[layer] = [];
    groups[layer].push(t);
  }
  return groups;
}

/** 获取所有可用的 layer 列表 */
export async function getLayerList() {
  try {
    const res = await rpcSoft("core.ui.themes.layers.list", {}, null);
    return res && Array.isArray(res.layers) ? res.layers : [DEFAULT_LAYER];
  } catch {
    return [DEFAULT_LAYER];
  }
}

/** 获取按 order 排序的活跃插件列表 */
export function getActivePluginList() {
  return themes
    .filter((t) => activePlugins.has(t.plugin_id) && !t.builtin)
    .sort((a, b) => a.order - b.order || a.plugin_id.localeCompare(b.plugin_id));
}

/**
 * 插件热注册：安装后由宿主或插件自身调用，将新主题加入清单并重新渲染。
 * 插件不可直接使用此函数（应通过后端装配引擎），此函数仅供宿主装配完成后调用。
 */
export function addThemeFromPlugin(decl) {
  if (!decl || !decl.plugin_id) return false;
  const exists = themes.some((t) => t.plugin_id === decl.plugin_id);
  if (exists) return false;
  themes.push({
    id: decl.id || decl.plugin_id,
    plugin_id: decl.plugin_id,
    name: decl.name || decl.plugin_id,
    description: decl.description,
    builtin: false,
    layer: decl.layer || DEFAULT_LAYER,
    order: decl.order || 0,
    tokens: decl.tokens || {},
    css: decl.css || "",
  });
  return true;
}

// ─── UI Hook 渲染层 ────────────────────────────────────────────────────────────

// 当前已渲染的 hook 元素列表，token -> DOM 元素
const _hookElements = new Map();

/** 注册一个可交互元素到宿主，返回 token */
export async function registerHook(pluginId, elementType, parentSelector, content) {
  const res = await rpcSoft("core.ui.hook.register", {
    plugin_id: pluginId,
    element_type: elementType,
    parent_selector: parentSelector,
    content: content,
  }, null);
  const token = (res && res.token) || "";
  if (token) {
    _renderHook(token, pluginId, elementType, parentSelector, content);
  }
  return token;
}

/** 注销单个 hook 元素（按 token） */
export async function unregisterHook(token) {
  const el = _hookElements.get(token);
  if (el) { el.remove(); _hookElements.delete(token); }
  const res = await rpcSoft("core.ui.hook.unregister", { token }, null);
  return (res && res.found) === true;
}

/** 列出宿主当前所有已注册的 hook 元素 */
export async function listHooks() {
  const res = await rpcSoft("core.ui.hook.list", {}, null);
  return (res && res.hooks) || [];
}

/** 批量渲染所有 hook（由 syncHooks 调用，供初始化使用） */
export async function syncHooks() {
  try {
    const hooks = await listHooks();
    // 移除已不存在的 hook 元素
    for (const [token, el] of _hookElements) {
      const found = hooks.find((h) => h.token === token);
      if (!found) { el.remove(); _hookElements.delete(token); }
    }
    // 新增未渲染的 hook
    for (const hook of hooks) {
      if (!_hookElements.has(hook.token)) {
        _renderHook(hook.token, hook.plugin_id, hook.element_type, hook.parent_selector, hook.content);
      }
    }
  } catch (e) {
    console.warn("[y30/hook] syncHooks 失败", e);
  }
}

function _renderHook(token, pluginId, elementType, parentSelector, content) {
  try {
    let el = document.querySelector(`[data-hook-token="${token}"]`);
    if (el) { el.remove(); }
    const parent = document.querySelector(parentSelector);
    if (!parent) {
      console.warn(`[y30/hook] 父节点未找到: ${parentSelector}`);
      return;
    }
    const wrapper = document.createElement("span");
    wrapper.setAttribute("data-hook-token", token);
    wrapper.setAttribute("data-hook-plugin", pluginId);
    wrapper.setAttribute("data-hook-type", elementType);
    wrapper.innerHTML = content;
    parent.appendChild(wrapper);
    _hookElements.set(token, wrapper);
  } catch (e) {
    console.warn(`[y30/hook] 渲染失败 token=${token}`, e);
  }
}

export const _HOOK_UNLOAD = async (pluginId) => {
  // 先清前端 DOM，同时收集 token 用于后端注销
  const tokens = [];
  for (const [token, el] of _hookElements) {
    const elPlugin = el.getAttribute("data-hook-plugin");
    if (elPlugin === pluginId) { el.remove(); _hookElements.delete(token); tokens.push(token); }
  }
  // 再通知后端注销，防止幽灵 hook
  for (const token of tokens) {
    try { await rpcSoft("core.ui.hook.unregister", { token }, null); } catch {}
  }
};
