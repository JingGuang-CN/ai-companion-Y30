//
//
//

import { rpcSoft, probe } from "./core.js";

export const YORUPRISM_NAMESPACE = "yoruprism:";

export const BUILTIN_PLUGIN_NS = YORUPRISM_NAMESPACE + "builtin";

export const DEFAULT_LAYER = "default";

export const HOST_THEME_PLUGIN_ID = "yoruprism:host-theme";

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
let activePlugins = new Set([BUILTIN_PLUGIN_NS]);
let activeGlobalId = "default";
const listeners = new Set();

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

async function renderPlugins() {
  if (hostColorsLoaded) {
    setPluginCSS(HOST_THEME_PLUGIN_ID, varsToCss(hostColors.light), varsToCss(hostColors.dark), "");
  }

  const activeThemes = themes
    .filter((t) => activePlugins.has(t.plugin_id) && !t.builtin)
    .sort((a, b) => a.order - b.order || a.plugin_id.localeCompare(b.plugin_id));

  for (const style of document.querySelectorAll("[id^='yoruprism-theme-plugin-']")) {
    const pid = style.id.replace("yoruprism-theme-plugin-", "");
    if (pid === HOST_THEME_PLUGIN_ID) continue;
    if (style.textContent && style.textContent.trim().length > 10) {
      continue;
    }
    style.remove();
  }

  for (const t of activeThemes) {
    let cached = null;
    try { cached = JSON.parse(localStorage.getItem(`yoruprism:${t.plugin_id}:css-tokens`) || "null"); } catch { cached = null; }
    const cl = (cached && cached.light && Object.keys(cached.light).length) ? cached.light : null;
    const cd = (cached && cached.dark) ? cached.dark : {};
    if (cl) {
      setPluginCSS(t.plugin_id, varsToCss(cl), varsToCss(cd), "");
      probe("theme.render", "cache-hit", { p: t.plugin_id });
      continue;
    }
    probe("theme.render", "cache-miss", { p: t.plugin_id });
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
  }
}

function setPluginCSS(pluginId, rootVars, darkVars, customCss = "") {
  const elId = `yoruprism-theme-plugin-${pluginId}`;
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

let _resDirCache = null;
async function getResourceDir() {
  if (_resDirCache) return _resDirCache;
  try {
    const res = await rpcSoft("core.host.resources.dir", {}, null);
    if (res && res.dir) { _resDirCache = res.dir; }
  } catch {}
  return _resDirCache;
}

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

async function restoreBackground() {
  try {
    const raw = localStorage.getItem("yoruprism:theme-color-changer:bg-snapshot");
    if (!raw) { probe("theme.bg", "no-snapshot", {}); return; }
    const snap = JSON.parse(raw);
    const old = document.getElementById("yoruprism-bg-overlay");
    const t = Math.max(0, Math.min(100, Number(snap && snap.opacity) || 0));
    const op = String((100 - t) / 100);
    if (snap && snap.kind === "image-file" && snap.rel) {
      const dataUrl = await readResourceImage(snap.rel, snap.mime);
      if (dataUrl) {
        if (old) old.remove();
        const el = document.createElement("div");
        el.id = "yoruprism-bg-overlay";
        el.style.cssText = "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none;background:#000;background-image:url('" + dataUrl + "');background-position:center;background-size:cover;background-repeat:no-repeat";
        el.style.opacity = op;
        document.body.appendChild(el);
        probe("theme.bg", "restored-image-file", { rel: snap.rel, opacity: Number(snap.opacity) || 0 });
        return;
      }
      probe("theme.bg", "image-file-missing", { rel: snap.rel });
      return;
    }
    if (snap && snap.kind === "image" && snap.content && snap.content.indexOf("data:image/") === 0) {
      if (old) old.remove();
      const el = document.createElement("div");
      el.id = "yoruprism-bg-overlay";
      el.style.cssText = "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none;background:#000;background-image:url('" + snap.content + "');background-position:center;background-size:cover;background-repeat:no-repeat";
      el.style.opacity = op;
      document.body.appendChild(el);
      probe("theme.bg", "restored-image", { opacity: Number(snap.opacity) || 0 });
      return;
    }
    if (!snap || snap.kind !== "css" || !snap.content) { probe("theme.bg", "skip", { kind: snap && snap.kind, hasContent: !!snap && !!snap.content }); return; }
    if (old) old.remove();
    const el = document.createElement("div");
    el.id = "yoruprism-bg-overlay";
    el.style.cssText = "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none";
    el.style.opacity = op;
    el.innerHTML = snap.content;
    document.body.appendChild(el);
    probe("theme.bg", "restored", { kind: snap.kind, opacity: Number(snap.opacity) || 0 });
  } catch (e) {
    probe("theme.bg", "error", String((e && e.message) || e));
  }
}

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
  rpcSoft("core.config.set", { activePlugins: [...activePlugins] }, null);
  localStorage.setItem("yoruprism-active-plugins", JSON.stringify([...activePlugins]));
  emit();
  return true;
}

export async function applyTheme(id) {
  const target = themes.find((t) => t.id === id) || (id === "default" ? BUILTIN : null);
  if (!target) return false;
  activeGlobalId = target.id;
  activePlugins = new Set([BUILTIN_PLUGIN_NS]);
  metaCache.clear();
  try {
    await renderPlugins();
  } catch (e) {
    console.warn("[yoruprism/theme] 应用主题失败，回退内置", e);
  }
  rpcSoft("core.config.set", { uiTheme: id }, null);
  localStorage.setItem("yoruprism-ui-theme", id);
  emit();
  return true;
}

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

export async function getHostThemeColors() {
  if (!hostColorsLoaded) {
    await preloadHostColors();
  }
  return { light: { ...hostColors.light }, dark: { ...hostColors.dark } };
}

const BUNDLE_STAMP = "yoruprism-bundle@" + __BUILD_TIMESTAMP__;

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
    if (r.width < vw * 0.8 || r.height < vh * 0.8) continue;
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

export async function initThemes() {
  probe("kernel", "bundle-version", { stamp: BUNDLE_STAMP });
  probe("theme.init", "start", {});
  dumpLayers("before");
  const [listRes, cfgRes] = await Promise.all([
    rpcSoft("core.ui.themes.list", {}, null),
    rpcSoft("core.config.get", {}, null),
  ]);
  const list = (listRes && Array.isArray(listRes.themes) ? listRes.themes : [])
    .filter((t) => t && t.id);
  themes = [BUILTIN, ...list];

  const localPlugins = localStorage.getItem("yoruprism-active-plugins");
  const storedPlugins = cfgRes && cfgRes.config && cfgRes.config.activePlugins;
  if (storedPlugins !== undefined && storedPlugins !== null && Array.isArray(storedPlugins)) {
    activePlugins = new Set(storedPlugins);
  } else if (localPlugins) {
    try { activePlugins = new Set(JSON.parse(localPlugins)); } catch {}
  }
  probe("theme.init", "config", { themes: list.map((t) => t.id), active: [...activePlugins] });

  const local = localStorage.getItem("yoruprism-ui-theme");
  const storedGlobal = (cfgRes && cfgRes.config && cfgRes.config.uiTheme) || local;
  if (storedGlobal && themes.some((t) => t.id === storedGlobal)) {
    activeGlobalId = storedGlobal;
  }

  activePlugins.add(BUILTIN_PLUGIN_NS);

  for (const t of themes) {
    if (t.id && t.id !== BUILTIN_PLUGIN_NS && !activePlugins.has(t.id)) {
      try {
        const cached = localStorage.getItem(`yoruprism:${t.id}:css-tokens`);
        if (cached && JSON.parse(cached).light) activePlugins.add(t.id);
      } catch {}
    }
  }

  probe("theme.init", "render-start", {});
  preloadHostColors().then(() => {
    renderPlugins();
    emit();
  }).catch(() => {});
  await renderPlugins();
  probe("theme.init", "render-done", {});
  await restoreBackground();
  probe("theme.init", "bg-done", {});
  dumpLayers("after");
  window.removeEventListener("yoruprism:plugins-changed", onPluginsChangedLayer);
  window.addEventListener("yoruprism:plugins-changed", onPluginsChangedLayer);
  probe("theme.init", "end", { active: [...activePlugins] });
  emit();
  return getThemeState();
}

function onPluginsChangedLayer() {
  setTimeout(() => dumpLayers("plugin-changed"), 60);
  setTimeout(() => dumpLayers("plugin-changed-late"), 600);
}

export async function reloadThemes() {
  try {
    const listRes = await rpcSoft("core.ui.themes.list", {}, null);
    const list = (listRes && Array.isArray(listRes.themes) ? listRes.themes : [])
      .filter((t) => t && t.id);
    themes = [BUILTIN, ...list];
    for (const pid of [...activePlugins]) {
      if (pid !== "default" && !themes.some((t) => t.plugin_id === pid)) {
        activePlugins.delete(pid);
      }
    }
    if (activeGlobalId !== "default" && !themes.some((t) => t.id === activeGlobalId)) {
      activeGlobalId = "default";
    }
    metaCache.clear();
    await preloadHostColors();
    await renderPlugins();
    emit();
  } catch (e) {
    console.warn("[yoruprism/theme] 刷新主题清单失败", e);
  }
}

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

export async function getLayerList() {
  try {
    const res = await rpcSoft("core.ui.themes.layers.list", {}, null);
    return res && Array.isArray(res.layers) ? res.layers : [DEFAULT_LAYER];
  } catch {
    return [DEFAULT_LAYER];
  }
}

export function getActivePluginList() {
  return themes
    .filter((t) => activePlugins.has(t.plugin_id) && !t.builtin)
    .sort((a, b) => a.order - b.order || a.plugin_id.localeCompare(b.plugin_id));
}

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


const _hookElements = new Map();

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

export async function unregisterHook(token) {
  const el = _hookElements.get(token);
  if (el) { el.remove(); _hookElements.delete(token); }
  const res = await rpcSoft("core.ui.hook.unregister", { token }, null);
  return (res && res.found) === true;
}

export async function listHooks() {
  const res = await rpcSoft("core.ui.hook.list", {}, null);
  return (res && res.hooks) || [];
}

export async function syncHooks() {
  try {
    const hooks = await listHooks();
    for (const [token, el] of _hookElements) {
      const found = hooks.find((h) => h.token === token);
      if (!found) { el.remove(); _hookElements.delete(token); }
    }
    for (const hook of hooks) {
      if (!_hookElements.has(hook.token)) {
        _renderHook(hook.token, hook.plugin_id, hook.element_type, hook.parent_selector, hook.content);
      }
    }
  } catch (e) {
    console.warn("[yoruprism/hook] syncHooks 失败", e);
  }
}

function _renderHook(token, pluginId, elementType, parentSelector, content) {
  try {
    let el = document.querySelector(`[data-hook-token="${token}"]`);
    if (el) { el.remove(); }
    const parent = document.querySelector(parentSelector);
    if (!parent) {
      console.warn(`[yoruprism/hook] 父节点未找到: ${parentSelector}`);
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
    console.warn(`[yoruprism/hook] 渲染失败 token=${token}`, e);
  }
}

export const _HOOK_UNLOAD = async (pluginId) => {
  const tokens = [];
  for (const [token, el] of _hookElements) {
    const elPlugin = el.getAttribute("data-hook-plugin");
    if (elPlugin === pluginId) { el.remove(); _hookElements.delete(token); tokens.push(token); }
  }
  for (const token of tokens) {
    try { await rpcSoft("core.ui.hook.unregister", { token }, null); } catch {}
  }
};
