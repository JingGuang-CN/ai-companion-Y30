import { Context } from 'cordis'
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

const STATE_NAMES = ['等待依赖', '加载中', '运行中', '失败', '已卸载', '卸载中', '更新中']

export async function createHost({ pluginsDir, dataDir, onUiState, onEvent, pluginConfig = {} }) {
  const ctx = new Context()
  fs.mkdirSync(dataDir, { recursive: true })
  const stateFile = path.join(dataDir, 'plugins.json')

  let wantedPlugins = {}
  try {
    wantedPlugins = JSON.parse(fs.readFileSync(stateFile, 'utf8'))
  } catch {
    wantedPlugins = {}
  }

  const modeFile = path.join(dataDir, 'ui-mode.json')
  let currentMode = 'light'
  try {
    const savedMode = JSON.parse(fs.readFileSync(modeFile, 'utf8'))
    if (savedMode === 'dark' || savedMode === 'light') currentMode = savedMode
  } catch {}

  const pluginEntries = new Map()
  for (const directoryEntry of fs.readdirSync(pluginsDir, { withFileTypes: true })) {
    if (!directoryEntry.isDirectory()) continue
    const pluginDir = path.join(pluginsDir, directoryEntry.name)
    const entryFilePath = path.join(pluginDir, 'index.mjs')
    if (!fs.existsSync(entryFilePath)) continue
    let packageJson = {}
    try {
      packageJson = JSON.parse(fs.readFileSync(path.join(pluginDir, 'package.json'), 'utf8'))
    } catch {}
    pluginEntries.set(directoryEntry.name, {
      id: directoryEntry.name,
      name: packageJson.name || directoryEntry.name,
      version: packageJson.version || '0.0.0',
      description: packageJson.description || '',
      dir: pluginDir,
      entryFile: entryFilePath,
      component: null,
      fiber: null,
      error: null,
    })
  }
  const pluginIds = [...pluginEntries.keys()].sort()

  const wait = (ms = 40) => new Promise((resolve) => setTimeout(resolve, ms))
  const notify = (type, payload = {}) => onEvent?.({ type, ...payload })
  const log = (...args) => console.log('[host]', ...args)

  const uiState = () => {
    const themeService = ctx.get('theme')
    const uiService = ctx.get('ui')
    const appearanceService = ctx.get('appearance')
    const llmService = ctx.get('llm')
    const memoryService = ctx.get('memory')
    const promptsService = ctx.get('prompts')
    const ttsService = ctx.get('tts')
    return {
      theme: themeService ? themeService.vars() : {},
      slots: uiService ? uiService.slots() : {},
      appearance: appearanceService ? appearanceService.view() : null,
      llm: llmService?.view ? llmService.view() : null,
      memory: memoryService?.view ? memoryService.view() : null,
      prompts: promptsService?.view ? promptsService.view() : null,
      tts: ttsService?.view ? ttsService.view() : null,
    }
  }

  const defaultConfigFor = (pluginId) => {
    if (pluginId === 'session-store')
      return { file: path.join(dataDir, 'sessions.json'), cid: 'default' }
    if (pluginId === 'ui-bridge') return { onState: () => onUiState?.(uiState()) }
    if (pluginId === 'theme') return { dataDir, mode: currentMode }
    if (pluginId === 'llm-deepseek') return { dataDir }
    if (pluginId === 'prompts') return { dataDir }
    if (pluginId === 'tts') return { dataDir, onState: () => onUiState?.(uiState()) }
    if (pluginId === 'vector-memory') {
      return {
        dataDir,
        modelDirs: [
          path.resolve(pluginsDir, '..', 'models', 'vmem'),
          path.resolve(pluginsDir, '..', '..', 'android', 'app', 'src', 'main', 'assets', 'vmem'),
        ],
      }
    }
    return {}
  }

  const configFor = (pluginId) => ({ ...defaultConfigFor(pluginId), ...pluginConfig[pluginId] })

  async function load(pluginId) {
    const entry = pluginEntries.get(pluginId)
    if (!entry) throw new Error(`未知插件：${pluginId}`)
    try {
      if (!entry.component) {
        const module = await import(pathToFileURL(entry.entryFile).href)
        if (!module.default) throw new Error('index.mjs 缺少默认导出的 Cordis 组件')
        entry.component = module.default
      }
      entry.error = null
      entry.fiber = ctx.use(entry.component, configFor(pluginId))
      log(`挂载 ${pluginId}（@yoruprism/${pluginId} v${entry.version}）`)
    } catch (error) {
      entry.error = error
      entry.fiber = null
      console.error(`[host] 挂载 ${pluginId} 失败：`, error)
    }
  }

  async function unload(pluginId) {
    const entry = pluginEntries.get(pluginId)
    if (!entry) throw new Error(`未知插件：${pluginId}`)
    if (entry.fiber) {
      await entry.fiber.dispose()
      entry.fiber = null
    }
    entry.error = null
  }

  function status() {
    return {
      ...uiState(),
      mode: currentMode,
      llmMode: ctx.get('llm')?.mode ?? null,
      plugins: pluginIds.map((pluginId) => {
        const entry = pluginEntries.get(pluginId)
        const state = entry.fiber ? entry.fiber.state : entry.error ? 3 : 4
        return {
          id: pluginId,
          name: entry.name,
          version: entry.version,
          description: entry.description,
          wanted: wantedPlugins[pluginId] !== false,
          state,
          stateName: STATE_NAMES[state] ?? String(state),
        }
      }),
    }
  }

  async function toggle(pluginId, enabled) {
    const entry = pluginEntries.get(pluginId)
    if (!entry) throw new Error(`未知插件：${pluginId}`)
    wantedPlugins[pluginId] = !!enabled
    fs.writeFileSync(stateFile, JSON.stringify(wantedPlugins, null, 2), 'utf8')
    if (enabled) {
      if (!entry.fiber) await load(pluginId)
    } else {
      await unload(pluginId)
    }
    await wait(120)
    onUiState?.(uiState())
    notify('plugins.changed')
    log(`${enabled ? '启用' : '停用'} ${pluginId} → ${summary()}`)
    return status()
  }

  function summary() {
    const currentStatus = status()
    const running = currentStatus.plugins.filter((plugin) => plugin.state === 2).length
    const waiting = currentStatus.plugins
      .filter((plugin) => plugin.wanted && plugin.state === 0)
      .map((plugin) => plugin.id)
    const failed = currentStatus.plugins
      .filter((plugin) => plugin.state === 3)
      .map((plugin) => plugin.id)
    return (
      `运行中 ${running} / ${currentStatus.plugins.length}` +
      (waiting.length ? `；等待依赖 ${waiting.join(',')}` : '') +
      (failed.length ? `；失败 ${failed.join(',')}` : '') +
      `；UI 槽位 ${Object.keys(currentStatus.slots).sort().join(',') || '无'}` +
      `；主色 ${currentStatus.theme['--accent'] || '默认(CSS)'}` +
      `；模式 ${currentStatus.mode}` +
      `；记忆 ${currentStatus.memory ? `${currentStatus.memory.stats.total} 条` : '插件未开'}` +
      `；语音 ${currentStatus.tts ? (currentStatus.tts.enabled ? `开启（${currentStatus.tts.engines.find((engine) => engine.id === currentStatus.tts.activeEngine)?.name || currentStatus.tts.activeEngine}，${currentStatus.tts.stats.files} 个音频）` : '已关闭') : '插件未开'}`
    )
  }

  function setMode(mode) {
    currentMode = mode === 'dark' ? 'dark' : 'light'
    try {
      fs.writeFileSync(modeFile, JSON.stringify(currentMode), 'utf8')
    } catch {}
    const appearanceService = ctx.get('appearance')
    if (appearanceService?.setMode) appearanceService.setMode(currentMode)
    onUiState?.(uiState())
    log(`模式切换 → ${currentMode}`)
    return status()
  }

  function llmConfigure(patch = {}) {
    const llmService = ctx.get('llm')
    if (!llmService?.configure) throw new Error('llm-deepseek 插件未运行：请先在插件管理里开启')
    const view = llmService.configure(patch)
    onUiState?.(uiState())
    log(
      `模型配置更新 → 模式 ${view.mode}；模型 ${view.model}；Base ${view.baseUrl}；Key ${view.hasKey ? `${view.keyHint}（${view.keySource}）` : '无'}`,
    )
    return { ok: true, view, status: status() }
  }

  async function llmTest() {
    const llmService = ctx.get('llm')
    if (!llmService?.test) throw new Error('llm-deepseek 插件未运行：请先在插件管理里开启')
    const result = await llmService.test()
    log(
      `模型连接测试 → ${result.ok ? '成功' : '失败'}（${result.latencyMs}ms）${result.error ? '：' + result.error : ''}`,
    )
    return result
  }

  const PROMPTS_METHODS = ['list', 'get', 'render', 'set', 'reset', 'resetAll']
  const PROMPTS_READONLY = ['list', 'get', 'render']

  async function promptsInvoke(method, args = []) {
    const promptsService = ctx.get('prompts')
    if (!promptsService) throw new Error('prompts 插件未运行：请先在插件管理里开启')
    if (!PROMPTS_METHODS.includes(method)) throw new Error(`未知提示词操作：${method}`)
    const invokeArgs = Array.isArray(args) ? args : []
    const result = await promptsService[method](...invokeArgs)
    if (!PROMPTS_READONLY.includes(method)) {
      onUiState?.(uiState())
      const brief =
        method === 'set'
          ? `${String(invokeArgs[0] ?? '')}（${String(invokeArgs[1] ?? '').length} 字）`
          : String(invokeArgs[0] ?? '')
      log(
        `提示词操作 ${method}(${brief})；已自定义 ${ctx.get('prompts')?.view?.().customized ?? '?'} 条`,
      )
    }
    return { ok: true, result, status: status() }
  }

  const MEMORY_METHODS = [
    'listAll',
    'search',
    'probe',
    'write',
    'delete',
    'setImportance',
    'maintain',
    'clearAll',
    'updateSettings',
  ]
  const MEMORY_READONLY = ['listAll', 'search', 'probe']

  async function memoryInvoke(method, args = []) {
    const memoryService = ctx.get('memory')
    if (!memoryService) throw new Error('vector-memory 插件未运行：请先在插件管理里开启')
    if (!MEMORY_METHODS.includes(method)) throw new Error(`未知记忆操作：${method}`)
    const invokeArgs = Array.isArray(args) ? args : []
    const result = await memoryService[method](...invokeArgs)
    if (!MEMORY_READONLY.includes(method)) {
      onUiState?.(uiState())
      const brief =
        method === 'search' ? '' : `；当前 ${ctx.get('memory')?.view?.().stats?.total ?? '?'} 条`
      log(
        `记忆操作 ${method}(${invokeArgs.map((argument) => (typeof argument === 'object' ? JSON.stringify(argument).slice(0, 60) : String(argument).slice(0, 40))).join(', ')})${brief}`,
      )
    }
    return { ok: true, result, status: status() }
  }

  const TTS_METHODS = [
    'view',
    'updateSettings',
    'upsertEngine',
    'removeEngine',
    'setActiveEngine',
    'startModel',
    'stopModel',
    'speak',
    'audioUrl',
    'clearAudio',
  ]
  const TTS_READONLY = ['view', 'audioUrl']

  async function ttsInvoke(method, args = []) {
    const ttsService = ctx.get('tts')
    if (!ttsService) throw new Error('tts 插件未运行：请先在插件管理里开启')
    if (!TTS_METHODS.includes(method)) throw new Error(`未知语音操作：${method}`)
    const invokeArgs = Array.isArray(args) ? args : []
    const result = await ttsService[method](...invokeArgs)
    if (!TTS_READONLY.includes(method)) {
      onUiState?.(uiState())
      const brief = invokeArgs
        .map((argument) =>
          typeof argument === 'object' && argument !== null
            ? JSON.stringify(argument).slice(0, 60)
            : String(argument).slice(0, 30),
        )
        .join(', ')
      log(`语音操作 ${method}(${brief})`)
    }
    return { ok: true, result, status: status() }
  }

  const APPEARANCE_METHODS = [
    'setAccent',
    'setColor',
    'resetColors',
    'setBackground',
    'clearBackground',
  ]

  function appearanceInvoke(method, args = []) {
    const appearanceService = ctx.get('appearance')
    if (!appearanceService) throw new Error('主题插件未运行：请先在插件管理里开启 theme')
    if (!APPEARANCE_METHODS.includes(method)) throw new Error(`未知主题操作：${method}`)
    const invokeArgs = Array.isArray(args) ? args : []
    const result = appearanceService[method](...invokeArgs)
    onUiState?.(uiState())
    log(
      `主题操作 ${method}(${invokeArgs.map((argument) => String(argument).slice(0, 40)).join(', ')})`,
    )
    return { ok: true, result, status: status() }
  }

  async function chatSend(text) {
    const chatService = ctx.get('chat')
    if (!chatService) {
      throw new Error(
        'agent-loop 未运行：请确认 llm-deepseek / session-store / tools-shell 都已开启',
      )
    }
    log(`chat.send ← 「${String(text ?? '').slice(0, 40)}」`)
    const reply = await chatService.send(text)
    const steps = reply.steps?.map((step) => `${step.tool}`).join(',') || '无'
    log(
      `chat.send → 已回复（工具步骤：${steps}${reply.voice?.audio ? `；语音：${reply.voice.spoken?.slice(0, 20) ?? '有'}` : ''}）`,
    )
    return reply
  }

  function history() {
    const sessionService = ctx.get('session')
    return sessionService ? sessionService.history() : []
  }

  function uiAction(payload) {
    log(`ui.action ← ${payload?.action ?? '(空)'}`)
    ctx.emit('ui.action', payload ?? {})
    return { ok: true }
  }

  async function dispose() {
    log('运行时关闭')
    for (const entry of pluginEntries.values()) {
      if (entry.fiber) {
        await entry.fiber.dispose()
        entry.fiber = null
      }
    }
  }

  log(`运行时启动（Cordis 4）· 插件目录 ${pluginIds.length} 个：${pluginIds.join(', ')}`)
  for (const pluginId of pluginIds) {
    if (wantedPlugins[pluginId] !== false) await load(pluginId)
  }
  await wait(80)
  onUiState?.(uiState())
  log(`装配完成：${summary()}`)

  return {
    ctx,
    status,
    toggle,
    chatSend,
    history,
    uiAction,
    setMode,
    appearanceInvoke,
    llmConfigure,
    llmTest,
    memoryInvoke,
    promptsInvoke,
    ttsInvoke,
    dispose,
  }
}
