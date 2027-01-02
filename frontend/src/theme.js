import { rpcSoft, probe } from './core.js'

export const YORUPRISM_NAMESPACE = 'yoruprism:'

export const BUILTIN_PLUGIN_NS = YORUPRISM_NAMESPACE + 'builtin'

export const DEFAULT_LAYER = 'default'

export const HOST_THEME_PLUGIN_ID = 'yoruprism:host-theme'

const BUILTIN = {
  id: 'default',
  plugin_id: BUILTIN_PLUGIN_NS,
  name: '默认外观',
  description: '内置 Fluent 风格，含浅色/深色两套',
  builtin: true,
  layer: DEFAULT_LAYER,
  order: 0,
}

let themes = [BUILTIN]
let activePlugins = new Set([BUILTIN_PLUGIN_NS])
let activeGlobalId = 'default'
const listeners = new Set()

let hostColors = { light: {}, dark: {} }
let hostColorsLoaded = false

const metaCache = new Map()

export const LAYER_LABELS = {
  default: '整体',
  colors: '色彩',
  buttons: '按钮',
  chat: '对话框',
  wallpaper: '壁纸',
  layout: '布局',
}

function emit() {
  const snapshot = {
    themes: themes.map((theme) => ({ ...theme })),
    activeGlobalId,
    activePlugins: [...activePlugins],
    active: getActiveSummary(),
  }
  for (const listener of [...listeners]) listener(snapshot)
}

function getActiveSummary() {
  const result = { plugins: [] }
  for (const pluginId of [...activePlugins]) {
    const theme = themes.find((candidate) => candidate.plugin_id === pluginId)
    if (theme) {
      result.plugins.push({
        id: theme.id,
        name: theme.name,
        layer: theme.layer,
        order: theme.order,
      })
    }
  }
  const globalTheme = themes.find((theme) => theme.id === activeGlobalId) || BUILTIN
  result.global = { id: globalTheme.id, name: globalTheme.name }
  return result
}

export function getThemeState() {
  return {
    themes: themes.map((theme) => ({ ...theme })),
    activeGlobalId,
    activePlugins: [...activePlugins],
    active: getActiveSummary(),
  }
}

export function subscribeTheme(listener) {
  listeners.add(listener)
  return () => listeners.delete(listener)
}

function variablesToCss(variables) {
  if (!variables) return ''
  return Object.entries(variables)
    .filter(([name, value]) => name && value != null)
    .map(([name, value]) => `${name}:${value};`)
    .join('')
}

const PRELOAD_TIMEOUT_MS = 2500
const TIMED_OUT = Symbol('preload-timeout')
function withPreloadTimeout(promise) {
  return Promise.race([
    promise,
    new Promise((resolve) => {
      setTimeout(() => resolve(TIMED_OUT), PRELOAD_TIMEOUT_MS)
    }),
  ])
}

async function preloadHostColors() {
  const startedAt = performance.now()
  try {
    const response = await withPreloadTimeout(rpcSoft('core.theme.colors.get', {}, null))
    if (response === TIMED_OUT) {
      probe('theme.preload', 'timeout', {
        ms: Math.round(performance.now() - startedAt),
        fallback: true,
      })
      hostColors = {
        light: { ...HOST_COLORS_FALLBACK.light },
        dark: { ...HOST_COLORS_FALLBACK.dark },
      }
      hostColorsLoaded = true
    } else {
      const colors = response && response.colors
      if (colors && typeof colors === 'object') {
        hostColors = {
          light: typeof colors.light === 'object' ? colors.light : {},
          dark: typeof colors.dark === 'object' ? colors.dark : {},
        }
        hostColorsLoaded = true
        probe('theme.hostColors', 'hit', {
          ms: Math.round(performance.now() - startedAt),
          light: !!hostColors.light,
          dark: !!hostColors.dark,
        })
      } else {
        hostColors = {
          light: { ...HOST_COLORS_FALLBACK.light },
          dark: { ...HOST_COLORS_FALLBACK.dark },
        }
        hostColorsLoaded = true
        probe('theme.hostColors', 'empty', {
          ms: Math.round(performance.now() - startedAt),
          res: response,
        })
      }
    }
  } catch {
    hostColors = {
      light: { ...HOST_COLORS_FALLBACK.light },
      dark: { ...HOST_COLORS_FALLBACK.dark },
    }
    hostColorsLoaded = true
    probe('theme.hostColors', 'error', { ms: Math.round(performance.now() - startedAt) })
  }
}

async function renderPlugins() {
  if (hostColorsLoaded) {
    setPluginCSS(
      HOST_THEME_PLUGIN_ID,
      variablesToCss(hostColors.light),
      variablesToCss(hostColors.dark),
      '',
    )
  }

  const enabledThemes = themes
    .filter((theme) => activePlugins.has(theme.plugin_id) && !theme.builtin)
    .sort(
      (first, second) =>
        first.order - second.order || first.plugin_id.localeCompare(second.plugin_id),
    )

  for (const styleElement of document.querySelectorAll("[id^='yoruprism-theme-plugin-']")) {
    const pluginId = styleElement.id.replace('yoruprism-theme-plugin-', '')
    if (pluginId === HOST_THEME_PLUGIN_ID) continue
    if (styleElement.textContent && styleElement.textContent.trim().length > 10) {
      continue
    }
    styleElement.remove()
  }

  for (const theme of enabledThemes) {
    let cached = null
    try {
      cached = JSON.parse(localStorage.getItem(`yoruprism:${theme.plugin_id}:css-tokens`) || 'null')
    } catch {
      cached = null
    }
    const lightTokens =
      cached && cached.light && Object.keys(cached.light).length ? cached.light : null
    const darkTokens = cached && cached.dark ? cached.dark : {}
    if (lightTokens) {
      setPluginCSS(theme.plugin_id, variablesToCss(lightTokens), variablesToCss(darkTokens), '')
      probe('theme.render', 'cache-hit', { p: theme.plugin_id })
      continue
    }
    probe('theme.render', 'cache-miss', { p: theme.plugin_id })
    const liveResponse = await rpcSoft(
      'core.plugin.rpc',
      {
        plugin_id: theme.plugin_id,
        method: 'theme.getEffective',
        params: {},
      },
      null,
    )
    const pluginResponse = liveResponse && liveResponse.response
    const liveResult = pluginResponse && pluginResponse.result
    const liveLight = liveResult && typeof liveResult.light === 'object' ? liveResult.light : null
    const liveDark = liveResult && typeof liveResult.dark === 'object' ? liveResult.dark : null
    if (
      (liveLight && Object.keys(liveLight).length) ||
      (liveDark && Object.keys(liveDark).length)
    ) {
      setPluginCSS(
        theme.plugin_id,
        variablesToCss(liveLight || {}),
        variablesToCss(liveDark || {}),
        '',
      )
      continue
    }
  }
}

function setPluginCSS(pluginId, lightVariables, darkVariables, customCss = '') {
  const elementId = `yoruprism-theme-plugin-${pluginId}`
  const css = `\n:root{${lightVariables}}\nhtml[data-theme="dark"]{${darkVariables}}\n${customCss}\n`
  let styleElement = document.getElementById(elementId)
  if (css.trim() || lightVariables || darkVariables) {
    if (!styleElement) {
      styleElement = document.createElement('style')
      styleElement.id = elementId
      document.head.appendChild(styleElement)
    }
    styleElement.textContent = css
  } else if (styleElement) {
    styleElement.remove()
  }
}

let resourceDirCache = null
async function getResourceDir() {
  if (resourceDirCache) return resourceDirCache
  try {
    const response = await rpcSoft('core.host.resources.dir', {}, null)
    if (response && response.dir) {
      resourceDirCache = response.dir
    }
  } catch {}
  return resourceDirCache
}

async function readResourceImage(relativePath, mime) {
  const resourceDir = await getResourceDir()
  if (!resourceDir || !relativePath) {
    probe('theme.bg', 'no-resdir', { rel: relativePath })
    return null
  }
  try {
    const response = await rpcSoft(
      'core.host.filesystem.read_bytes',
      { path: resourceDir + '/' + relativePath },
      null,
    )
    if (response && response.content) {
      const mediaType = mime || 'image/png'
      probe('theme.bg', 'read-ok', { rel: relativePath, len: response.content.length })
      return 'data:' + mediaType + ';base64,' + response.content
    }
    probe('theme.bg', 'read-empty', { rel: relativePath })
  } catch (error) {
    probe('theme.bg', 'read-error', String((error && error.message) || error))
  }
  return null
}

async function restoreBackground() {
  try {
    const rawSnapshot = localStorage.getItem('yoruprism:theme-color-changer:bg-snapshot')
    if (!rawSnapshot) {
      probe('theme.bg', 'no-snapshot', {})
      return
    }
    const snapshot = JSON.parse(rawSnapshot)
    const existingOverlay = document.getElementById('yoruprism-bg-overlay')
    const opacityPercent = Math.max(0, Math.min(100, Number(snapshot && snapshot.opacity) || 0))
    const overlayOpacity = String((100 - opacityPercent) / 100)
    if (snapshot && snapshot.kind === 'image-file' && snapshot.rel) {
      const imageUrl = await readResourceImage(snapshot.rel, snapshot.mime)
      if (imageUrl) {
        if (existingOverlay) existingOverlay.remove()
        const overlay = document.createElement('div')
        overlay.id = 'yoruprism-bg-overlay'
        overlay.style.cssText =
          "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none;background:#000;background-image:url('" +
          imageUrl +
          "');background-position:center;background-size:cover;background-repeat:no-repeat"
        overlay.style.opacity = overlayOpacity
        document.body.appendChild(overlay)
        probe('theme.bg', 'restored-image-file', {
          rel: snapshot.rel,
          opacity: Number(snapshot.opacity) || 0,
        })
        return
      }
      probe('theme.bg', 'image-file-missing', { rel: snapshot.rel })
      return
    }
    if (
      snapshot &&
      snapshot.kind === 'image' &&
      snapshot.content &&
      snapshot.content.indexOf('data:image/') === 0
    ) {
      if (existingOverlay) existingOverlay.remove()
      const overlay = document.createElement('div')
      overlay.id = 'yoruprism-bg-overlay'
      overlay.style.cssText =
        "position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none;background:#000;background-image:url('" +
        snapshot.content +
        "');background-position:center;background-size:cover;background-repeat:no-repeat"
      overlay.style.opacity = overlayOpacity
      document.body.appendChild(overlay)
      probe('theme.bg', 'restored-image', { opacity: Number(snapshot.opacity) || 0 })
      return
    }
    if (!snapshot || snapshot.kind !== 'css' || !snapshot.content) {
      probe('theme.bg', 'skip', {
        kind: snapshot && snapshot.kind,
        hasContent: !!snapshot && !!snapshot.content,
      })
      return
    }
    if (existingOverlay) existingOverlay.remove()
    const overlay = document.createElement('div')
    overlay.id = 'yoruprism-bg-overlay'
    overlay.style.cssText =
      'position:fixed;left:0;top:0;right:0;bottom:0;z-index:0;pointer-events:none'
    overlay.style.opacity = overlayOpacity
    overlay.innerHTML = snapshot.content
    document.body.appendChild(overlay)
    probe('theme.bg', 'restored', { kind: snapshot.kind, opacity: Number(snapshot.opacity) || 0 })
  } catch (error) {
    probe('theme.bg', 'error', String((error && error.message) || error))
  }
}

export async function setPluginActive(pluginId, active) {
  if (active) {
    activePlugins.add(pluginId)
  } else {
    activePlugins.delete(pluginId)
  }
  if (!active && pluginId !== 'default') {
    metaCache.delete(pluginId)
  }
  await renderPlugins()
  rpcSoft('core.config.set', { activePlugins: [...activePlugins] }, null)
  localStorage.setItem('yoruprism-active-plugins', JSON.stringify([...activePlugins]))
  emit()
  return true
}

export async function applyTheme(id) {
  const target = themes.find((theme) => theme.id === id) || (id === 'default' ? BUILTIN : null)
  if (!target) return false
  activeGlobalId = target.id
  activePlugins = new Set([BUILTIN_PLUGIN_NS])
  metaCache.clear()
  try {
    await renderPlugins()
  } catch (error) {
    console.warn('[yoruprism/theme] 应用主题失败，回退内置', error)
  }
  rpcSoft('core.config.set', { uiTheme: id }, null)
  localStorage.setItem('yoruprism-ui-theme', id)
  emit()
  return true
}

export async function setHostThemeColors(light, dark) {
  const result = await rpcSoft('core.theme.colors.set', { light, dark }, null)
  if (result) {
    hostColors = { light: light || {}, dark: dark || {} }
    hostColorsLoaded = true
    await renderPlugins()
    emit()
  }
  return result
}

export async function getHostThemeColors() {
  if (!hostColorsLoaded) {
    await preloadHostColors()
  }
  return { light: { ...hostColors.light }, dark: { ...hostColors.dark } }
}

const BUNDLE_STAMP = 'yoruprism-bundle@' + __BUILD_TIMESTAMP__

function describeLayerElement(element) {
  if (!element) return null
  const styles = window.getComputedStyle(element)
  return {
    node: element.nodeName.toLowerCase(),
    id: element.id || '',
    cls: (typeof element.className === 'string' && element.className) || '',
    pos: styles.position,
    z: styles.zIndex,
    op: styles.opacity,
    pointer: styles.pointerEvents,
    bg: styles.backgroundColor,
  }
}
function findCoverCandidates() {
  const viewportWidth = window.innerWidth
  const viewportHeight = window.innerHeight
  const candidates = []
  const elements = document.body ? document.body.getElementsByTagName('*') : []
  let scanned = 0
  for (let index = 0; index < elements.length && scanned < 4000; index++, scanned++) {
    const element = elements[index]
    const styles = window.getComputedStyle(element)
    if (styles.position !== 'fixed' && styles.position !== 'absolute') continue
    const rect = element.getBoundingClientRect()
    if (rect.width < viewportWidth * 0.8 || rect.height < viewportHeight * 0.8) continue
    if (parseFloat(styles.opacity || '1') === 0) continue
    const colorMatch = (styles.backgroundColor || '').match(/rgba?\(([^)]+)\)/)
    let backgroundAlpha = 1
    if (colorMatch) {
      const channels = colorMatch[1].split(',').map((channel) => parseFloat(channel))
      if (channels.length === 4) backgroundAlpha = channels[3]
      else if (channels[3] === undefined && !styles.backgroundImage) backgroundAlpha = 1
    }
    if (backgroundAlpha < 0.05 && !styles.backgroundImage) continue
    const hasBackgroundImage = styles.backgroundImage && styles.backgroundImage !== 'none'
    if (backgroundAlpha < 0.05 && !hasBackgroundImage) continue
    candidates.push({
      node: element.nodeName.toLowerCase(),
      id: element.id || '',
      cls: (typeof element.className === 'string' && element.className) || '',
      pos: styles.position,
      z: styles.zIndex,
      op: styles.opacity,
      bg: styles.backgroundColor,
      bgImg: hasBackgroundImage,
      cover: `${Math.round(rect.width)}x${Math.round(rect.height)}`,
    })
    if (candidates.length >= 12) break
  }
  return candidates.sort((first, second) => Number(second.z) - Number(first.z))
}
function dumpLayers(tag) {
  try {
    const centerX = Math.floor(window.innerWidth / 2)
    const centerY = Math.floor(window.innerHeight / 2)
    const topElement = document.elementFromPoint(centerX, centerY)
    const chain = []
    let node = topElement
    let depth = 0
    while (node && depth++ < 14) {
      chain.push(describeLayerElement(node))
      node = node.parentElement
    }
    const bodyChildren = Array.from(document.body.children)
      .map(describeLayerElement)
      .filter(Boolean)
    const payload = {
      win: { w: window.innerWidth, h: window.innerHeight },
      centerTop: describeLayerElement(topElement),
      centerChain: chain,
      tlTop: describeLayerElement(document.elementFromPoint(2, 2)),
      bodyChildren: bodyChildren,
      coverCandidates: findCoverCandidates(),
    }
    probe('theme.layer', tag, payload)
  } catch (error) {
    probe('theme.layer', 'error', String((error && error.message) || error))
  }
}

export async function initThemes() {
  probe('kernel', 'bundle-version', { stamp: BUNDLE_STAMP })
  probe('theme.init', 'start', {})
  dumpLayers('before')
  const [themesResponse, configResponse] = await Promise.all([
    rpcSoft('core.ui.themes.list', {}, null),
    rpcSoft('core.config.get', {}, null),
  ])
  const themeList = (
    themesResponse && Array.isArray(themesResponse.themes) ? themesResponse.themes : []
  ).filter((theme) => theme && theme.id)
  themes = [BUILTIN, ...themeList]

  const localPluginsJson = localStorage.getItem('yoruprism-active-plugins')
  const storedPlugins =
    configResponse && configResponse.config && configResponse.config.activePlugins
  if (storedPlugins !== undefined && storedPlugins !== null && Array.isArray(storedPlugins)) {
    activePlugins = new Set(storedPlugins)
  } else if (localPluginsJson) {
    try {
      activePlugins = new Set(JSON.parse(localPluginsJson))
    } catch {}
  }
  probe('theme.init', 'config', {
    themes: themeList.map((theme) => theme.id),
    active: [...activePlugins],
  })

  const localThemeId = localStorage.getItem('yoruprism-ui-theme')
  const storedGlobalId =
    (configResponse && configResponse.config && configResponse.config.uiTheme) || localThemeId
  if (storedGlobalId && themes.some((theme) => theme.id === storedGlobalId)) {
    activeGlobalId = storedGlobalId
  }

  activePlugins.add(BUILTIN_PLUGIN_NS)

  for (const theme of themes) {
    if (theme.id && theme.id !== BUILTIN_PLUGIN_NS && !activePlugins.has(theme.id)) {
      try {
        const cached = localStorage.getItem(`yoruprism:${theme.id}:css-tokens`)
        if (cached && JSON.parse(cached).light) activePlugins.add(theme.id)
      } catch {}
    }
  }

  probe('theme.init', 'render-start', {})
  preloadHostColors()
    .then(() => {
      renderPlugins()
      emit()
    })
    .catch(() => {})
  await renderPlugins()
  probe('theme.init', 'render-done', {})
  await restoreBackground()
  probe('theme.init', 'bg-done', {})
  dumpLayers('after')
  window.removeEventListener('yoruprism:plugins-changed', onPluginsChangedLayer)
  window.addEventListener('yoruprism:plugins-changed', onPluginsChangedLayer)
  probe('theme.init', 'end', { active: [...activePlugins] })
  emit()
  return getThemeState()
}

function onPluginsChangedLayer() {
  setTimeout(() => dumpLayers('plugin-changed'), 60)
  setTimeout(() => dumpLayers('plugin-changed-late'), 600)
}

export async function reloadThemes() {
  try {
    const themesResponse = await rpcSoft('core.ui.themes.list', {}, null)
    const themeList = (
      themesResponse && Array.isArray(themesResponse.themes) ? themesResponse.themes : []
    ).filter((theme) => theme && theme.id)
    themes = [BUILTIN, ...themeList]
    for (const pluginId of [...activePlugins]) {
      if (pluginId !== 'default' && !themes.some((theme) => theme.plugin_id === pluginId)) {
        activePlugins.delete(pluginId)
      }
    }
    if (activeGlobalId !== 'default' && !themes.some((theme) => theme.id === activeGlobalId)) {
      activeGlobalId = 'default'
    }
    metaCache.clear()
    await preloadHostColors()
    await renderPlugins()
    emit()
  } catch (error) {
    console.warn('[yoruprism/theme] 刷新主题清单失败', error)
  }
}

export function getThemesByLayer() {
  const groups = { default: [BUILTIN] }
  for (const theme of themes) {
    if (theme.builtin) continue
    const layer = theme.layer || 'default'
    if (!groups[layer]) groups[layer] = []
    groups[layer].push(theme)
  }
  return groups
}

export async function getLayerList() {
  try {
    const response = await rpcSoft('core.ui.themes.layers.list', {}, null)
    return response && Array.isArray(response.layers) ? response.layers : [DEFAULT_LAYER]
  } catch {
    return [DEFAULT_LAYER]
  }
}

export function getActivePluginList() {
  return themes
    .filter((theme) => activePlugins.has(theme.plugin_id) && !theme.builtin)
    .sort(
      (first, second) =>
        first.order - second.order || first.plugin_id.localeCompare(second.plugin_id),
    )
}

export function addThemeFromPlugin(declaration) {
  if (!declaration || !declaration.plugin_id) return false
  const exists = themes.some((theme) => theme.plugin_id === declaration.plugin_id)
  if (exists) return false
  themes.push({
    id: declaration.id || declaration.plugin_id,
    plugin_id: declaration.plugin_id,
    name: declaration.name || declaration.plugin_id,
    description: declaration.description,
    builtin: false,
    layer: declaration.layer || DEFAULT_LAYER,
    order: declaration.order || 0,
    tokens: declaration.tokens || {},
    css: declaration.css || '',
  })
  return true
}

const hookElements = new Map()

export async function registerHook(pluginId, elementType, parentSelector, content) {
  const response = await rpcSoft(
    'core.ui.hook.register',
    {
      plugin_id: pluginId,
      element_type: elementType,
      parent_selector: parentSelector,
      content: content,
    },
    null,
  )
  const token = (response && response.token) || ''
  if (token) {
    renderHookElement(token, pluginId, elementType, parentSelector, content)
  }
  return token
}

export async function unregisterHook(token) {
  const element = hookElements.get(token)
  if (element) {
    element.remove()
    hookElements.delete(token)
  }
  const response = await rpcSoft('core.ui.hook.unregister', { token }, null)
  return (response && response.found) === true
}

export async function listHooks() {
  const response = await rpcSoft('core.ui.hook.list', {}, null)
  return (response && response.hooks) || []
}

export async function syncHooks() {
  try {
    const hooks = await listHooks()
    for (const [token, element] of hookElements) {
      const existing = hooks.find((hook) => hook.token === token)
      if (!existing) {
        element.remove()
        hookElements.delete(token)
      }
    }
    for (const hook of hooks) {
      if (!hookElements.has(hook.token)) {
        renderHookElement(
          hook.token,
          hook.plugin_id,
          hook.element_type,
          hook.parent_selector,
          hook.content,
        )
      }
    }
  } catch (error) {
    console.warn('[yoruprism/hook] syncHooks 失败', error)
  }
}

function renderHookElement(token, pluginId, elementType, parentSelector, content) {
  try {
    let existing = document.querySelector(`[data-hook-token="${token}"]`)
    if (existing) {
      existing.remove()
    }
    const parent = document.querySelector(parentSelector)
    if (!parent) {
      console.warn(`[yoruprism/hook] 父节点未找到: ${parentSelector}`)
      return
    }
    const wrapper = document.createElement('span')
    wrapper.setAttribute('data-hook-token', token)
    wrapper.setAttribute('data-hook-plugin', pluginId)
    wrapper.setAttribute('data-hook-type', elementType)
    wrapper.innerHTML = content
    parent.appendChild(wrapper)
    hookElements.set(token, wrapper)
  } catch (error) {
    console.warn(`[yoruprism/hook] 渲染失败 token=${token}`, error)
  }
}

export const unloadPluginHooks = async (pluginId) => {
  const tokens = []
  for (const [token, element] of hookElements) {
    const elementPluginId = element.getAttribute('data-hook-plugin')
    if (elementPluginId === pluginId) {
      element.remove()
      hookElements.delete(token)
      tokens.push(token)
    }
  }
  for (const token of tokens) {
    try {
      await rpcSoft('core.ui.hook.unregister', { token }, null)
    } catch {}
  }
}
