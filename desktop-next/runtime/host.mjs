import { Context } from 'cordis'
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

const STATE_NAMES = ['等待依赖', '加载中', '运行中', '失败', '已卸载', '卸载中', '更新中']

export async function createHost({ pluginsDir, dataDir, onUiState, onEvent, pluginConfig = {} }) {
  const ctx = new Context()
  fs.mkdirSync(dataDir, { recursive: true })
  const stateFile = path.join(dataDir, 'plugins.json')

  let wanted = {}
  try {
    wanted = JSON.parse(fs.readFileSync(stateFile, 'utf8'))
  } catch {
    wanted = {}
  }

  const modeFile = path.join(dataDir, 'ui-mode.json')
  let currentMode = 'light'
  try {
    const savedMode = JSON.parse(fs.readFileSync(modeFile, 'utf8'))
    if (savedMode === 'dark' || savedMode === 'light') currentMode = savedMode
  } catch {}

  const entries = new Map()
  for (const dirent of fs.readdirSync(pluginsDir, { withFileTypes: true })) {
    if (!dirent.isDirectory()) continue
    const dir = path.join(pluginsDir, dirent.name)
    const entryFile = path.join(dir, 'index.mjs')
    if (!fs.existsSync(entryFile)) continue
    let pkg = {}
    try {
      pkg = JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8'))
    } catch {}
    entries.set(dirent.name, {
      id: dirent.name,
      name: pkg.name || dirent.name,
      version: pkg.version || '0.0.0',
      description: pkg.description || '',
      dir,
      entryFile,
      component: null,
      fiber: null,
      error: null,
    })
  }
  const ids = [...entries.keys()].sort()

  const settle = (ms = 40) => new Promise((resolve) => setTimeout(resolve, ms))
  const notify = (type, payload = {}) => onEvent?.({ type, ...payload })
  const log = (...args) => console.log('[host]', ...args)

  const uiState = () => {
    const themeSvc = ctx.get('theme')
    const ui = ctx.get('ui')
    const appearance = ctx.get('appearance')
    const llm = ctx.get('llm')
    const memory = ctx.get('memory')
    const prompts = ctx.get('prompts')
    const tts = ctx.get('tts')
    return {
      theme: themeSvc ? themeSvc.vars() : {},
      slots: ui ? ui.slots() : {},
      appearance: appearance ? appearance.view() : null,
      llm: llm?.view ? llm.view() : null,
      memory: memory?.view ? memory.view() : null,
      prompts: prompts?.view ? prompts.view() : null,
      tts: tts?.view ? tts.view() : null,
    }
  }

  const defaultConfigFor = (id) => {
    if (id === 'session-store') return { file: path.join(dataDir, 'sessions.json'), cid: 'default' }
    if (id === 'ui-bridge') return { onState: () => onUiState?.(uiState()) }
    if (id === 'theme') return { dataDir, mode: currentMode }
    if (id === 'llm-deepseek') return { dataDir }
    if (id === 'prompts') return { dataDir }
    if (id === 'tts') return { dataDir, onState: () => onUiState?.(uiState()) }
    if (id === 'vector-memory') {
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

  const configFor = (id) => ({ ...defaultConfigFor(id), ...pluginConfig[id] })

  async function load(id) {
    const entry = entries.get(id)
    if (!entry) throw new Error(`未知插件：${id}`)
    try {
      if (!entry.component) {
        const mod = await import(pathToFileURL(entry.entryFile).href)
        if (!mod.default) throw new Error('index.mjs 缺少默认导出的 Cordis 组件')
        entry.component = mod.default
      }
      entry.error = null
      entry.fiber = ctx.use(entry.component, configFor(id))
      log(`挂载 ${id}（@yoruprism/${id} v${entry.version}）`)
    } catch (err) {
      entry.error = err
      entry.fiber = null
      console.error(`[host] 挂载 ${id} 失败：`, err)
    }
  }

  async function unload(id) {
    const entry = entries.get(id)
    if (!entry) throw new Error(`未知插件：${id}`)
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
      plugins: ids.map((id) => {
        const entry = entries.get(id)
        const state = entry.fiber ? entry.fiber.state : entry.error ? 3 : 4
        return {
          id,
          name: entry.name,
          version: entry.version,
          description: entry.description,
          wanted: wanted[id] !== false,
          state,
          stateName: STATE_NAMES[state] ?? String(state),
        }
      }),
    }
  }

  async function toggle(id, enabled) {
    const entry = entries.get(id)
    if (!entry) throw new Error(`未知插件：${id}`)
    wanted[id] = !!enabled
    fs.writeFileSync(stateFile, JSON.stringify(wanted, null, 2), 'utf8')
    if (enabled) {
      if (!entry.fiber) await load(id)
    } else {
      await unload(id)
    }
    await settle(120)
    onUiState?.(uiState())
    notify('plugins.changed')
    log(`${enabled ? '启用' : '停用'} ${id} → ${summary()}`)
    return status()
  }

  function summary() {
    const st = status()
    const running = st.plugins.filter((p) => p.state === 2).length
    const waiting = st.plugins.filter((p) => p.wanted && p.state === 0).map((p) => p.id)
    const failed = st.plugins.filter((p) => p.state === 3).map((p) => p.id)
    return (
      `运行中 ${running} / ${st.plugins.length}` +
      (waiting.length ? `；等待依赖 ${waiting.join(',')}` : '') +
      (failed.length ? `；失败 ${failed.join(',')}` : '') +
      `；UI 槽位 ${Object.keys(st.slots).sort().join(',') || '无'}` +
      `；主色 ${st.theme['--accent'] || '默认(CSS)'}` +
      `；模式 ${st.mode}` +
      `；记忆 ${st.memory ? `${st.memory.stats.total} 条` : '插件未开'}` +
      `；语音 ${st.tts ? (st.tts.enabled ? `开启（${st.tts.engines.find((e) => e.id === st.tts.activeEngine)?.name || st.tts.activeEngine}，${st.tts.stats.files} 个音频）` : '已关闭') : '插件未开'}`
    )
  }

  function setMode(mode) {
    currentMode = mode === 'dark' ? 'dark' : 'light'
    try {
      fs.writeFileSync(modeFile, JSON.stringify(currentMode), 'utf8')
    } catch {}
    const appearance = ctx.get('appearance')
    if (appearance?.setMode) appearance.setMode(currentMode)
    onUiState?.(uiState())
    log(`模式切换 → ${currentMode}`)
    return status()
  }

  function llmConfigure(patch = {}) {
    const svc = ctx.get('llm')
    if (!svc?.configure) throw new Error('llm-deepseek 插件未运行：请先在插件管理里开启')
    const view = svc.configure(patch)
    onUiState?.(uiState())
    log(`模型配置更新 → 模式 ${view.mode}；模型 ${view.model}；Base ${view.baseUrl}；Key ${view.hasKey ? `${view.keyHint}（${view.keySource}）` : '无'}`)
    return { ok: true, view, status: status() }
  }

  async function llmTest() {
    const svc = ctx.get('llm')
    if (!svc?.test) throw new Error('llm-deepseek 插件未运行：请先在插件管理里开启')
    const res = await svc.test()
    log(`模型连接测试 → ${res.ok ? '成功' : '失败'}（${res.latencyMs}ms）${res.error ? '：' + res.error : ''}`)
    return res
  }

  const PROMPTS_METHODS = ['list', 'get', 'render', 'set', 'reset', 'resetAll']
  const PROMPTS_READONLY = ['list', 'get', 'render']

  async function promptsInvoke(method, args = []) {
    const svc = ctx.get('prompts')
    if (!svc) throw new Error('prompts 插件未运行：请先在插件管理里开启')
    if (!PROMPTS_METHODS.includes(method)) throw new Error(`未知提示词操作：${method}`)
    const list = Array.isArray(args) ? args : []
    const result = await svc[method](...list)
    if (!PROMPTS_READONLY.includes(method)) {
      onUiState?.(uiState())
      const brief = method === 'set' ? `${String(list[0] ?? '')}（${String(list[1] ?? '').length} 字）` : String(list[0] ?? '')
      log(`提示词操作 ${method}(${brief})；已自定义 ${ctx.get('prompts')?.view?.().customized ?? '?'} 条`)
    }
    return { ok: true, result, status: status() }
  }

  const MEMORY_METHODS = ['listAll', 'search', 'probe', 'write', 'delete', 'setImportance', 'maintain', 'clearAll', 'updateSettings']
  const MEMORY_READONLY = ['listAll', 'search', 'probe']

  async function memoryInvoke(method, args = []) {
    const svc = ctx.get('memory')
    if (!svc) throw new Error('vector-memory 插件未运行：请先在插件管理里开启')
    if (!MEMORY_METHODS.includes(method)) throw new Error(`未知记忆操作：${method}`)
    const list = Array.isArray(args) ? args : []
    const result = await svc[method](...list)
    if (!MEMORY_READONLY.includes(method)) {
      onUiState?.(uiState())
      const brief = method === 'search' ? '' : `；当前 ${ctx.get('memory')?.view?.().stats?.total ?? '?'} 条`
      log(`记忆操作 ${method}(${list.map((a) => (typeof a === 'object' ? JSON.stringify(a).slice(0, 60) : String(a).slice(0, 40))).join(', ')})${brief}`)
    }
    return { ok: true, result, status: status() }
  }

  const TTS_METHODS = ['view', 'updateSettings', 'upsertEngine', 'removeEngine', 'setActiveEngine', 'startModel', 'stopModel', 'speak', 'audioUrl', 'clearAudio']
  const TTS_READONLY = ['view', 'audioUrl']

  async function ttsInvoke(method, args = []) {
    const svc = ctx.get('tts')
    if (!svc) throw new Error('tts 插件未运行：请先在插件管理里开启')
    if (!TTS_METHODS.includes(method)) throw new Error(`未知语音操作：${method}`)
    const list = Array.isArray(args) ? args : []
    const result = await svc[method](...list)
    if (!TTS_READONLY.includes(method)) {
      onUiState?.(uiState())
      const brief = list.map((a) => (typeof a === 'object' && a !== null ? JSON.stringify(a).slice(0, 60) : String(a).slice(0, 30))).join(', ')
      log(`语音操作 ${method}(${brief})`)
    }
    return { ok: true, result, status: status() }
  }

  const APPEARANCE_METHODS = ['setAccent', 'setColor', 'resetColors', 'setBackground', 'clearBackground']

  function appearanceInvoke(method, args = []) {
    const svc = ctx.get('appearance')
    if (!svc) throw new Error('主题插件未运行：请先在插件管理里开启 theme')
    if (!APPEARANCE_METHODS.includes(method)) throw new Error(`未知主题操作：${method}`)
    const result = svc[method](...(Array.isArray(args) ? args : []))
    onUiState?.(uiState())
    log(`主题操作 ${method}(${(Array.isArray(args) ? args : []).map((a) => String(a).slice(0, 40)).join(', ')})`)
    return { ok: true, result, status: status() }
  }

  async function chatSend(text) {
    const chat = ctx.get('chat')
    if (!chat) {
      throw new Error('agent-loop 未运行：请确认 llm-deepseek / session-store / tools-shell 都已开启')
    }
    log(`chat.send ← 「${String(text ?? '').slice(0, 40)}」`)
    const reply = await chat.send(text)
    const steps = reply.steps?.map((s) => `${s.tool}`).join(',') || '无'
    log(`chat.send → 已回复（工具步骤：${steps}${reply.voice?.audio ? `；语音：${reply.voice.spoken?.slice(0, 20) ?? '有'}` : ''}）`)
    return reply
  }

  function history() {
    const session = ctx.get('session')
    return session ? session.history() : []
  }

  function uiAction(payload) {
    log(`ui.action ← ${payload?.action ?? '(空)'}`)
    ctx.emit('ui.action', payload ?? {})
    return { ok: true }
  }

  async function dispose() {
    log('运行时关闭')
    for (const entry of entries.values()) {
      if (entry.fiber) {
        await entry.fiber.dispose()
        entry.fiber = null
      }
    }
  }

  log(`运行时启动（Cordis 4）· 插件目录 ${ids.length} 个：${ids.join(', ')}`)
  for (const id of ids) {
    if (wanted[id] !== false) await load(id)
  }
  await settle(80)
  onUiState?.(uiState())
  log(`装配完成：${summary()}`)

  return { ctx, status, toggle, chatSend, history, uiAction, setMode, appearanceInvoke, llmConfigure, llmTest, memoryInvoke, promptsInvoke, ttsInvoke, dispose }
}
