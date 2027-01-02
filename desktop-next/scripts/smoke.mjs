import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createHost } from '../runtime/host.mjs'
import {
  decayFactor,
  lexicalOverlap,
  lexicalTokens,
  MemoryType,
} from '../plugins/vector-memory/engine.mjs'
import { analyzeAudio, parseWav, pcmToWav } from '../plugins/tts/audio.mjs'
import { runMemorySmoke } from './memory-smoke.mjs'

const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..')
fs.mkdirSync(path.join(root, '.tmp'), { recursive: true })
const dataDir = fs.mkdtempSync(path.join(root, '.tmp', 'host-smoke-'))

let failed = 0
let passed = 0
let skipped = 0
const skip = (label) => {
  skipped++
  console.log('SKIP  ' + label)
}
const check = (label, condition, detail = '') => {
  console.log(`${condition ? 'PASS' : 'FAIL'}  ${label}${detail ? '  -> ' + detail : ''}`)
  if (!condition) failed++
  else passed++
}
const indexPlugins = (status) =>
  Object.fromEntries(status.plugins.map((plugin) => [plugin.id, plugin]))
const uiStates = []
const openHost = (hostDataDir) =>
  createHost({
    pluginsDir: path.join(root, 'plugins'),
    dataDir: hostDataDir,
    onUiState: (state) => uiStates.push(state),
  })

function makeSinePcm({
  sampleRate = 32000,
  channels = 1,
  bitDepth = 16,
  ms = 500,
  freq = 440,
} = {}) {
  const bytesPerSample = bitDepth / 8
  const frames = Math.round((sampleRate * ms) / 1000)
  const buffer = Buffer.alloc(frames * channels * bytesPerSample)
  if (bitDepth === 16) {
    for (let frame = 0; frame < frames; frame++) {
      const sample = Math.round(Math.sin((2 * Math.PI * freq * frame) / sampleRate) * 6000)
      for (let channel = 0; channel < channels; channel++)
        buffer.writeInt16LE(sample, (frame * channels + channel) * 2)
    }
  }
  return buffer
}
const fakeWorkerDir = fs.mkdtempSync(path.join(root, '.tmp', 'fake-worker-'))
process.env.YORUPRISM_TTS_PYTHON = process.execPath
process.env.YORUPRISM_TTS_WORKER = path.join(root, 'scripts', 'fake-genie-worker.cjs')
process.env.YORUPRISM_FAKE_WORKER_DIR = fakeWorkerDir
const workerLogFile = path.join(fakeWorkerDir, 'worker.log')
const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const waitFor = async (predicate, timeoutMs = 8000, intervalMs = 40) => {
  const startedAt = Date.now()
  while (Date.now() - startedAt < timeoutMs) {
    if (await predicate()) return true
    await sleep(intervalMs)
  }
  return false
}
const setFakeControl = (control) =>
  fs.writeFileSync(path.join(fakeWorkerDir, 'control.json'), JSON.stringify(control || {}), 'utf8')
const resetWorkerLog = () => fs.writeFileSync(workerLogFile, '', 'utf8')
const readWorkerLog = () => {
  try {
    return fs
      .readFileSync(workerLogFile, 'utf8')
      .split(/\r?\n/)
      .filter(Boolean)
      .map((line) => JSON.parse(line))
  } catch {
    return []
  }
}

const engineTestDir = path.join(dataDir, 'engine-contracts')
fs.mkdirSync(engineTestDir, { recursive: true })
await runMemorySmoke({ directory: engineTestDir, check })

let host = await openHost(dataDir)
const appearanceRpc = (method, args) => host.appearanceInvoke(method, args)
const throws = (operation) => {
  try {
    operation()
    return false
  } catch {
    return true
  }
}
const rejects = async (operation) => {
  try {
    await operation()
    return false
  } catch {
    return true
  }
}

let hostStatus = host.status()
let pluginIndex = indexPlugins(hostStatus)
check(
  '9 个插件全部扫到',
  hostStatus.plugins.length === 9,
  hostStatus.plugins.map((plugin) => plugin.id).join(','),
)
check(
  'agent-loop 运行中',
  pluginIndex['agent-loop'].state === 2,
  `state=${pluginIndex['agent-loop'].stateName}`,
)
check(
  'theme 插件已提供 appearance 视图（默认浅色 / 默认主色）',
  hostStatus.appearance?.mode === 'light' && hostStatus.appearance?.accent === '#009faa',
  JSON.stringify(
    hostStatus.appearance && {
      mode: hostStatus.appearance.mode,
      accent: hostStatus.appearance.accent,
    },
  ),
)
check(
  '默认调色板已写成 CSS 变量',
  hostStatus.theme['--accent'] === '#009faa' &&
    hostStatus.theme['--bg'] === '#f3f3f3' &&
    /^rgba\(255, 255, 255, 0\.78\)$/.test(hostStatus.theme['--bg-card'] || ''),
  JSON.stringify(hostStatus.theme),
)
check(
  '主题插件不再注册全局徽标（workspace.header 为空）',
  !(hostStatus.slots['workspace.header'] ?? []).length,
  JSON.stringify(hostStatus.slots['workspace.header']),
)
check('llm 处于离线演示模式', hostStatus.llmMode === 'mock', String(hostStatus.llmMode))

const reply = await host.chatSend('帮我执行 node --version')
check('回复来自工具结果', /v\d+\.\d+\.\d+/.test(reply.content), reply.content.slice(0, 80))
check(
  '记录了 1 次 shell_exec 调用',
  reply.steps?.length === 1,
  (reply.steps || []).map((step) => step.tool).join(','),
)
const history = host.history()
check(
  '历史已落库：user + assistant 两条',
  history.length === 2 && history[0].role === 'user' && history[1].role === 'assistant',
)
const markdownReply = await host.chatSend('来段 markdown 排版演示')
check(
  'mock 能返回 markdown 示例（标题 / 代码块 / 表格）',
  markdownReply.content.includes('### ') &&
    markdownReply.content.includes('```') &&
    markdownReply.content.includes('| 能力 |'),
)

let clickCount = 0
const stopUiAction = host.ctx.on('ui.action', (payload) => {
  if (payload?.action === 'probe:click') clickCount++
})
const disposeProbe = host.ctx.get('ui').register('chat.composer.actions', {
  id: 'probe:btn',
  type: 'button',
  text: 'probe',
  action: 'probe:click',
})
host.uiAction({ action: 'probe:click', id: 'probe:btn' })
check('ui.action 事件回到订阅者', clickCount === 1, `clicks=${clickCount}`)
check(
  '临时按钮出现在槽位里',
  (host.status().slots['chat.composer.actions'] ?? []).some((node) => node.id === 'probe:btn'),
)
disposeProbe()
stopUiAction()
check('disposer 调用后按钮与槽位清空', !host.status().slots['chat.composer.actions'])

hostStatus = appearanceRpc('setAccent', ['#7C3AED']).status
check(
  'setAccent 生效并规范化为小写',
  hostStatus.appearance.accent === '#7c3aed' && hostStatus.theme['--accent'] === '#7c3aed',
  hostStatus.theme['--accent'],
)
check('改色后不再产生槽位节点', !(hostStatus.slots['workspace.header'] ?? []).length)
check(
  '非法颜色被拒绝',
  throws(() => appearanceRpc('setAccent', ['red'])),
)
check(
  '未知颜色项被拒绝',
  throws(() => appearanceRpc('setColor', ['light', 'nope', '#112233'])),
)
check(
  '未知主题操作被拒绝',
  throws(() => appearanceRpc('setFoo', [])),
)

hostStatus = appearanceRpc('setColor', ['light', 'bg', '#eef2ff']).status
check(
  '改浅色页面背景生效',
  hostStatus.theme['--bg'] === '#eef2ff' && hostStatus.appearance.light.bg === '#eef2ff',
  hostStatus.theme['--bg'],
)
check('深色默认值未被误改', hostStatus.appearance.dark.bg === '#202020')

hostStatus = host.setMode('dark')
check(
  '切深色：模式落盘且调色板整体换为深色',
  hostStatus.mode === 'dark' &&
    hostStatus.appearance.mode === 'dark' &&
    hostStatus.theme['--bg'] === '#202020' &&
    hostStatus.theme['--accent'] === '#7c3aed',
  hostStatus.theme['--bg'],
)
hostStatus = appearanceRpc('setColor', ['dark', 'text', '#f5f5f5']).status
check(
  '改深色正文文字生效',
  hostStatus.theme['--text'] === '#f5f5f5' && hostStatus.appearance.dark.text === '#f5f5f5',
)
hostStatus = host.setMode('light')
check(
  '切回浅色：前半段改动仍在',
  hostStatus.mode === 'light' &&
    hostStatus.theme['--bg'] === '#eef2ff' &&
    hostStatus.theme['--text'] === '#1a1a1a',
  `${hostStatus.theme['--bg']} / ${hostStatus.theme['--text']}`,
)

const sampleImagePath = path.join(root, '.tmp', 'bg-sample.png')
fs.writeFileSync(
  sampleImagePath,
  Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
    'base64',
  ),
)
const invalidSamplePath = path.join(root, '.tmp', 'bg-sample.txt')
fs.writeFileSync(invalidSamplePath, 'not an image')
hostStatus = appearanceRpc('setBackground', [sampleImagePath]).status
const backgroundName = hostStatus.appearance.background
check(
  '背景图已复制进 .data/theme 并生成 file:// URL',
  !!backgroundName &&
    /^bg-\d+\.png$/.test(backgroundName) &&
    /^file:\/\/.*bg-\d+\.png$/.test(hostStatus.appearance.backgroundUrl || '') &&
    fs.existsSync(path.join(dataDir, 'theme', backgroundName)),
  String(backgroundName),
)
check('设置背景图后 appearance 记录背景文件名', hostStatus.appearance.background === backgroundName)
check(
  '非图片格式被拒绝',
  throws(() => appearanceRpc('setBackground', [invalidSamplePath])),
)
check(
  '不存在的文件被拒绝',
  throws(() => appearanceRpc('setBackground', [path.join(root, '.tmp', 'no-such.png')])),
)

await new Promise((resolve) => setTimeout(resolve, 260))
await host.dispose()
const themeJsonData = JSON.parse(fs.readFileSync(path.join(dataDir, 'theme', 'theme.json'), 'utf8'))
check(
  'theme.json 已落盘',
  themeJsonData.accent === '#7c3aed' &&
    themeJsonData.light.bg === '#eef2ff' &&
    themeJsonData.dark.text === '#f5f5f5' &&
    themeJsonData.background === backgroundName,
  JSON.stringify({ a: themeJsonData.accent, bg: themeJsonData.background }),
)

host = await openHost(dataDir)
hostStatus = host.status()
check(
  '重启后模式与颜色恢复',
  hostStatus.mode === 'light' &&
    hostStatus.appearance.accent === '#7c3aed' &&
    hostStatus.appearance.light.bg === '#eef2ff' &&
    hostStatus.appearance.dark.text === '#f5f5f5',
)
check(
  '重启后 CSS 变量已按存档应用',
  hostStatus.theme['--accent'] === '#7c3aed' && hostStatus.theme['--bg'] === '#eef2ff',
)
check(
  '重启后背景图恢复',
  !!hostStatus.appearance.backgroundUrl &&
    hostStatus.appearance.backgroundUrl.endsWith(backgroundName),
)

hostStatus = appearanceRpc('clearBackground', []).status
check(
  '移除背景后外观回到无背景',
  hostStatus.appearance.backgroundUrl === null && hostStatus.appearance.background === null,
)
check(
  '移除背景后背景字段清空',
  hostStatus.appearance.background === null && !(hostStatus.slots['workspace.header'] ?? []).length,
)
hostStatus = appearanceRpc('resetColors', []).status
check(
  '恢复默认颜色：主色 / 两套调色板全部回默认',
  hostStatus.appearance.accent === '#009faa' &&
    hostStatus.appearance.light.bg === '#f3f3f3' &&
    hostStatus.appearance.dark.text === '#e0e0e0' &&
    hostStatus.theme['--accent'] === '#009faa' &&
    hostStatus.theme['--bg'] === '#f3f3f3',
)

let llmView = host.status().llm
check(
  '默认无 Key → 离线演示模式',
  llmView?.mode === 'mock' &&
    llmView?.hasKey === false &&
    llmView?.model === 'deepseek-chat' &&
    llmView?.baseUrl === 'https://api.deepseek.com',
  JSON.stringify(llmView && { mode: llmView.mode, model: llmView.model }),
)
const mockTestResult = await host.llmTest()
check(
  'mock 模式测试连接给出明确原因',
  mockTestResult.ok === false && /未配置 API Key/.test(mockTestResult.error || ''),
  mockTestResult.error,
)
let llmResult = host.llmConfigure({
  apiKey: 'sk-test-1234567890',
  model: 'deepseek-mock',
  baseUrl: 'https://api.example.com/v1/',
})
check(
  '保存 Key 后切到真实接口模式',
  llmResult.view.mode === 'deepseek' &&
    llmResult.view.hasKey === true &&
    llmResult.view.model === 'deepseek-mock' &&
    llmResult.view.baseUrl === 'https://api.example.com/v1',
  JSON.stringify({
    mode: llmResult.view.mode,
    base: llmResult.view.baseUrl,
    model: llmResult.view.model,
  }),
)
check(
  '界面视图只拿到掩码，不含明文 Key',
  !JSON.stringify(llmResult.view).includes('sk-test-1234567890') &&
    llmResult.view.keyHint === 'sk-…7890',
  llmResult.view.keyHint,
)
check(
  '配置已落盘 .data/llm.json',
  JSON.parse(fs.readFileSync(path.join(dataDir, 'llm.json'), 'utf8')).apiKey ===
    'sk-test-1234567890',
)
check(
  '非法 Base URL 被拒绝',
  throws(() => host.llmConfigure({ baseUrl: 'ftp://x' })),
)
check(
  '非法模型名被拒绝',
  throws(() => host.llmConfigure({ model: 'bad model name' })),
)
check(
  '过短 API Key 被拒绝',
  throws(() => host.llmConfigure({ apiKey: 'abc' })),
)
host.llmConfigure({ baseUrl: 'http://127.0.0.1:1/v1' })
const badTestResult = await host.llmTest()
check(
  '测试连接遇到不可达接口返回失败而非崩溃',
  badTestResult.ok === false &&
    !!badTestResult.error &&
    typeof badTestResult.latencyMs === 'number',
  badTestResult.error,
)
host.llmConfigure({ baseUrl: 'https://api.example.com/v1', model: 'deepseek-mock' })
check(
  '清空 model / baseUrl 回落默认值',
  host.llmConfigure({ model: '', baseUrl: '' }).view.baseUrl === 'https://api.deepseek.com' &&
    host.llmConfigure({ model: 'deepseek-mock', baseUrl: 'https://api.example.com/v1' }).view
      .model === 'deepseek-mock',
)

await host.dispose()
host = await openHost(dataDir)
llmView = host.status().llm
check(
  '重启后模型配置恢复（Key / 模型 / Base URL）',
  llmView?.mode === 'deepseek' &&
    llmView?.hasKey === true &&
    llmView?.model === 'deepseek-mock' &&
    llmView?.baseUrl === 'https://api.example.com/v1' &&
    llmView?.keyHint === 'sk-…7890',
  JSON.stringify({ mode: llmView?.mode, model: llmView?.model }),
)
llmResult = host.llmConfigure({ apiKey: '' })
check(
  '清除 Key → 回到离线演示模式',
  llmResult.view.mode === 'mock' &&
    llmResult.view.hasKey === false &&
    !JSON.parse(fs.readFileSync(path.join(dataDir, 'llm.json'), 'utf8')).apiKey,
)
llmResult = host.llmConfigure({ model: '', baseUrl: '' })
check(
  '清空模型配置后回到默认值',
  llmResult.view.model === 'deepseek-chat' && llmResult.view.baseUrl === 'https://api.deepseek.com',
)

const memoryService = host.ctx.get('memory')
check(
  'memory 服务已提供（recallForTurn / ingestReply）',
  !!memoryService &&
    typeof memoryService.recallForTurn === 'function' &&
    typeof memoryService.ingestReply === 'function',
)
let memoryView = host.status().memory
check(
  '记忆视图：启用 + 初始 0 条',
  !!memoryView && memoryView.enabled === true && memoryView.stats.total === 0,
  JSON.stringify(memoryView && memoryView.stats),
)
const embedderWarmed = await memoryService.warmup()
const hasModel = !!memoryView.modelDir
if (hasModel)
  check(
    '本地 bge-small-zh 嵌入模型就绪',
    embedderWarmed === true && host.status().memory.ready === true,
  )
else
  check(
    '缺少模型时预热返回 false，并明确报告未就绪及错误',
    embedderWarmed === false &&
      host.status().memory.ready === false &&
      !!host.status().memory.error,
  )
if (embedderWarmed) {
  const firstWrite = await host.memoryInvoke('write', [
    { content: '用户有低血压，常居上海', type: 0, importance: 0.85 },
  ])
  const secondWrite = await host.memoryInvoke('write', [
    { content: '用户喜欢喝美式咖啡', type: 1, importance: 0.7 },
  ])
  const thirdWrite = await host.memoryInvoke('write', [
    { content: '用户最近在练音游 Phigros', type: 2, importance: 0.45 },
  ])
  const firstId = firstWrite.result?.id,
    secondId = secondWrite.result?.id,
    thirdId = thirdWrite.result?.id
  check(
    '写入三条记忆（真实 embedding）成功',
    firstId > 0 && secondId > 0 && thirdId > 0,
    `${firstId},${secondId},${thirdId}`,
  )
  check(
    '记忆计数 3 条且均为活跃',
    host.status().memory.stats.total === 3 && host.status().memory.stats.active === 3,
    JSON.stringify(host.status().memory.stats),
  )
  const hitResult = await host.memoryInvoke('search', ['我是不是低血压啊', 5])
  const topHit = hitResult.result?.[0]
  check(
    '检索命中低血压记忆（Sim ≥ 0.55，带 sim/score）',
    !!topHit &&
      topHit.content.includes('低血压') &&
      topHit.sim >= 0.55 &&
      typeof topHit.score === 'number',
    topHit
      ? `${topHit.content} sim=${topHit.sim.toFixed(3)} score=${topHit.score.toFixed(3)}`
      : 'none',
  )
  check(
    '不相关查询不误召回（天气）',
    (await host.memoryInvoke('search', ['今天天气怎么样', 5])).result.length === 0,
  )
  const beforeHitEntry = host.ctx
    .get('memory')
    .listAll()
    .find((entry) => entry.id === firstId)
  await host.chatSend('我低血压怎么办')
  await new Promise((resolve) => setTimeout(resolve, 200))
  const afterHitEntry = host.ctx
    .get('memory')
    .listAll()
    .find((entry) => entry.id === firstId)
  check(
    '对话命中：确认命中（hitCount+1、imp+0.02）',
    afterHitEntry.hitCount === beforeHitEntry.hitCount + 1 &&
      Math.abs(afterHitEntry.imp - (0.85 + 0.02)) < 1e-4,
    `hit=${afterHitEntry.hitCount} imp=${afterHitEntry.imp.toFixed(3)}`,
  )
  await host.chatSend('今天天气真不错')
  await new Promise((resolve) => setTimeout(resolve, 200))
  check(
    '无关对话不再涨命中',
    host.ctx
      .get('memory')
      .listAll()
      .find((entry) => entry.id === firstId).hitCount === afterHitEntry.hitCount,
  )
  const cleanedReply = memoryService.ingestReply('好呀，%W^用户喜欢猫^W% 记住了')
  check(
    '意图刻录锚点被摘除，只留干净正文',
    !cleanedReply.includes('%W^') &&
      cleanedReply.includes('好呀') &&
      cleanedReply.includes('记住了'),
    JSON.stringify(cleanedReply),
  )
  await new Promise((resolve) => setTimeout(resolve, 400))
  const anchorMemory = host.ctx
    .get('memory')
    .listAll()
    .find((entry) => entry.content === '用户喜欢猫')
  check(
    '锚点异步写入为「偏好 w=0.7 来源对话」',
    !!anchorMemory &&
      anchorMemory.type === 1 &&
      Math.abs(anchorMemory.imp - 0.7) < 1e-4 &&
      anchorMemory.source === 0 &&
      host.status().memory.stats.total === 4,
    anchorMemory ? `#${anchorMemory.id} type=${anchorMemory.type} imp=${anchorMemory.imp}` : 'none',
  )
  const disabledMemoryView = (await host.memoryInvoke('updateSettings', [{ enabled: false }]))
    .result
  check('停用记忆：视图 enabled=false', disabledMemoryView.enabled === false)
  check(
    '停用后检索返回空',
    (await host.memoryInvoke('search', ['我是不是低血压啊', 5])).result.length === 0,
  )
  await host.chatSend('我低血压怎么办')
  await new Promise((resolve) => setTimeout(resolve, 200))
  check(
    '停用后对话不再确认命中',
    host.ctx
      .get('memory')
      .listAll()
      .find((entry) => entry.id === firstId).hitCount === afterHitEntry.hitCount,
  )
  await host.memoryInvoke('updateSettings', [{ enabled: true }])
  await host.memoryInvoke('setImportance', [secondId, 0.33])
  check(
    '手动改权重生效',
    Math.abs(
      host.ctx
        .get('memory')
        .listAll()
        .find((entry) => entry.id === secondId).imp - 0.33,
    ) < 1e-4,
  )
  const maintainResult = await host.memoryInvoke('maintain', [])
  check(
    '立即维护返回 {decayed,recycled,total}',
    typeof maintainResult.result?.decayed === 'number' &&
      typeof maintainResult.result?.recycled === 'number' &&
      maintainResult.result.total === 4,
  )
  await host.memoryInvoke('delete', [thirdId])
  check('删除记忆后剩 3 条', host.status().memory.stats.total === 3)
  await host.memoryInvoke('clearAll', [])
  check('清空全部记忆', host.status().memory.stats.total === 0)

  await host.memoryInvoke('write', [{ content: '用户是一名学生', type: 0, importance: 0.7 }])
  check(
    '严格检索（对话口径）：查询「职业」低于 0.55 仍返回空',
    (await host.memoryInvoke('search', ['职业', 5])).result.length === 0,
  )
  const probeResult = await host.memoryInvoke('probe', ['职业', 5])
  const studentProbe = probeResult.result.find((hit) => hit.content.includes('学生'))
  check(
    '管理检索 probe：「职业」不再空，学生进入候选且标注不可注入',
    probeResult.result.length >= 1 &&
      !!studentProbe &&
      studentProbe.injectable === false &&
      studentProbe.sim < 0.55,
    probeResult.result
      .map((hit) => `${hit.content.slice(0, 6)}:${hit.sim.toFixed(2)}${hit.injectable ? '✓' : ''}`)
      .join(' | '),
  )
  const wordProbe = await host.memoryInvoke('probe', ['学生', 5])
  const topWordHit = wordProbe.result[0]
  check(
    '管理检索 probe：「学生」字面+语义命中置顶，Sim≥0.55 且标可注入',
    !!topWordHit &&
      topWordHit.content.includes('学生') &&
      topWordHit.sim >= 0.55 &&
      topWordHit.injectable === true &&
      topWordHit.literal === true,
    topWordHit
      ? `${topWordHit.content} sim=${topWordHit.sim.toFixed(3)} injectable=${topWordHit.injectable} literal=${topWordHit.literal}`
      : 'none',
  )
  await host.memoryInvoke('clearAll', [])
  check('清理 probe 测试数据后恢复 0 条', host.status().memory.stats.total === 0)
} else {
  skip(
    '真实 embedding 的记忆集成场景：' +
      (hasModel ? '模型加载失败（就绪检查已记为失败）' : '未提供本地 model.onnx / tokenizer.json'),
  )
  const unavailableWriteResult = await host.memoryInvoke('write', [
    { content: '缺少模型时不应写入', type: 0 },
  ])
  check(
    '模型不可用时写入明确失败，不留下空向量记忆',
    unavailableWriteResult.result?.ok === false &&
      unavailableWriteResult.result?.id === -1 &&
      host.status().memory.stats.total === 0,
  )
  check(
    '模型不可用时检索与管理检索均返回空集合',
    (await host.memoryInvoke('search', ['低血压', 5])).result.length === 0 &&
      (await host.memoryInvoke('probe', ['低血压', 5])).result.length === 0,
  )
  check('模型不可用不阻断离线对话', /离线演示/.test((await host.chatSend('你好')).content))
}

check(
  'decayFactor：事实半衰期 180 天 → 0.5',
  Math.abs(decayFactor(MemoryType.FACT, 180 * 86400 * 1000) - 0.5) < 1e-6,
)
check(
  'decayFactor：事件半衰期 1 小时 → 0.5',
  Math.abs(decayFactor(MemoryType.EVENT, 3600 * 1000) - 0.5) < 1e-6,
)
check(
  '词面重合：Phigros 整词命中',
  lexicalOverlap(lexicalTokens('phigros 音游'), '用户最近在练音游 Phigros') > 0,
)

let promptsView = host.status().prompts
check(
  '提示词视图：共 10 条（5 内置 + 5 插件只读），初始 0 自定义',
  !!promptsView &&
    promptsView.total === 10 &&
    promptsView.customized === 0 &&
    promptsView.readonly === 5,
  JSON.stringify(promptsView),
)
const promptList = (await host.promptsInvoke('list', [])).result
const promptsByKey = Object.fromEntries(promptList.map((prompt) => [prompt.key, prompt]))
check(
  '内置可编辑提示词齐全（agent.system / agent.tools / memory.*）',
  ['agent.system', 'agent.tools', 'memory.inject', 'memory.extract_fact', 'memory.summarize'].every(
    (key) =>
      promptsByKey[key] &&
      promptsByKey[key].source === 'builtin' &&
      promptsByKey[key].readonly === false,
  ),
)
check(
  '插件自带提示词只读汇总（tool.shell_exec / memory.anchor / tts.*）',
  promptsByKey['tool.shell_exec']?.readonly === true &&
    promptsByKey['tool.shell_exec']?.plugin === 'tools-shell' &&
    promptsByKey['memory.anchor']?.readonly === true &&
    promptsByKey['memory.anchor']?.plugin === 'vector-memory' &&
    promptsByKey['memory.anchor'].text.includes('%W^') &&
    promptsByKey['tts.voice_hint']?.readonly === true &&
    promptsByKey['tts.voice_hint']?.plugin === 'tts' &&
    promptsByKey['tts.voice_hint'].text.includes('<tts>') &&
    promptsByKey['tts.forced_voice']?.readonly === true &&
    promptsByKey['tts.spoken_phrase']?.readonly === true &&
    promptsByKey['tts.spoken_phrase'].vars.includes('user_text'),
)
check(
  '工具调用规则提示词含 shell_exec / Windows / 超时要点',
  /shell_exec/.test(promptsByKey['agent.tools'].text) &&
    /Windows/.test(promptsByKey['agent.tools'].text) &&
    /超时/.test(promptsByKey['agent.tools'].text),
)
check(
  '工具 description 直接来自只读提示词（展示=生效）',
  host.ctx
    .get('tools')
    .list()
    .find((toolDefinition) => toolDefinition.name === 'shell_exec').description ===
    promptsByKey['tool.shell_exec'].text,
)
const systemPromptBefore = promptsByKey['agent.system'].text
const setResult = await host.promptsInvoke('set', [
  'agent.system',
  '你是测试助手，回答只用一句话。',
])
check(
  '自定义内置提示词：视图更新并标已自定义',
  setResult.result?.customized === true &&
    setResult.status?.prompts?.customized === 1 &&
    setResult.status?.prompts?.total === 10,
)
check(
  '覆盖写入 .data/prompts/prompts.json',
  JSON.parse(fs.readFileSync(path.join(dataDir, 'prompts', 'prompts.json'), 'utf8')).overrides[
    'agent.system'
  ] === '你是测试助手，回答只用一句话。',
)
check(
  '插件只读提示词拒绝修改',
  await rejects(() => host.promptsInvoke('set', ['tool.shell_exec', 'hack'])),
)
check(
  '未知提示词与未知操作被拒绝',
  (await rejects(() => host.promptsInvoke('set', ['nope.key', 'x']))) &&
    (await rejects(() => host.promptsInvoke('setAll', []))),
)
const renderedTemplate = host.ctx
  .get('prompts')
  .render('memory.inject', { memories: '- A', user_text: '问题Q' })
check(
  'render 替换模板变量',
  renderedTemplate.includes('- A') &&
    renderedTemplate.includes('问题Q') &&
    !renderedTemplate.includes('{{'),
)

if (embedderWarmed) {
  await host.memoryInvoke('write', [
    { content: '用户有低血压，常居上海', type: 0, importance: 0.85 },
  ])
  const newMemoryId = host.ctx.get('memory').listAll()[0].id
  await host.promptsInvoke('set', ['memory.inject', ''])
  await host.chatSend('我低血压怎么办')
  await new Promise((resolve) => setTimeout(resolve, 220))
  check(
    'memory.inject 置空后：命中但不注入、不确认（hitCount 仍 0）',
    host.ctx
      .get('memory')
      .listAll()
      .find((entry) => entry.id === newMemoryId).hitCount === 0,
  )
  await host.promptsInvoke('set', [
    'memory.inject',
    '【自定义记忆模板】{{memories}}｜{{user_text}}',
  ])
  await host.chatSend('我低血压怎么办')
  await new Promise((resolve) => setTimeout(resolve, 220))
  check(
    '恢复自定义模板后：命中重新确认（hitCount=1）',
    host.ctx
      .get('memory')
      .listAll()
      .find((entry) => entry.id === newMemoryId).hitCount === 1,
  )
  await host.promptsInvoke('reset', ['memory.inject'])
} else {
  skip('memory.inject 的真实向量命中集成场景：未就绪的嵌入模型；模板渲染与持久化仍正常校验')
}
await host.promptsInvoke('reset', ['agent.system'])
check(
  'reset 后恢复默认、已自定义归零',
  (await host.promptsInvoke('get', ['agent.system'])).result === systemPromptBefore &&
    host.status().prompts.customized === 0,
)

await host.promptsInvoke('set', ['agent.system', '临时覆盖 A'])
await host.promptsInvoke('set', ['memory.summarize', '临时覆盖 B'])
await host.dispose()
host = await openHost(dataDir)
check(
  '重启后提示词覆盖恢复（2 条已自定义，只读提示词重新注册）',
  host.status().prompts.customized === 2 &&
    host.status().prompts.readonly === 5 &&
    (await host.promptsInvoke('get', ['agent.system'])).result === '临时覆盖 A',
)
const resetAllResult = await host.promptsInvoke('resetAll', [])
check(
  '全部恢复默认 → 0 条自定义且文本回默认',
  resetAllResult.result?.reset === 2 &&
    host.status().prompts.customized === 0 &&
    (await host.promptsInvoke('get', ['agent.system'])).result === systemPromptBefore,
)
await host.memoryInvoke('clearAll', [])
check('清理提示词集成测试的记忆', host.status().memory.stats.total === 0)

{
  const pcmBuffer = makeSinePcm({ sampleRate: 32000, channels: 1, bitDepth: 16, ms: 500 })
  const wrappedWav = analyzeAudio(
    pcmBuffer,
    { sampleRate: 32000, channels: 1, bitDepth: 16 },
    'auto',
  )
  check(
    '裸 PCM 自动补 WAV 头：32kHz/mono/16bit → 500ms',
    wrappedWav.source === 'pcm' &&
      wrappedWav.container === 'wav' &&
      wrappedWav.sampleRate === 32000 &&
      wrappedWav.channels === 1 &&
      wrappedWav.bitsPerSample === 16 &&
      wrappedWav.durationMs === 500 &&
      wrappedWav.buffer.toString('ascii', 0, 4) === 'RIFF' &&
      wrappedWav.buffer.toString('ascii', 8, 12) === 'WAVE',
    `${wrappedWav.container} ${wrappedWav.sampleRate}Hz/${wrappedWav.channels}ch ${wrappedWav.durationMs}ms`,
  )
  const parsedWav = parseWav(wrappedWav.buffer)
  check(
    '补头后的 WAV 能被 parseWav 原样读回（fmt/data 一致）',
    !!parsedWav &&
      parsedWav.formatTag === 1 &&
      parsedWav.sampleRate === 32000 &&
      parsedWav.channels === 1 &&
      parsedWav.bitsPerSample === 16 &&
      parsedWav.dataSize === pcmBuffer.length,
  )
  const wav44Buffer = pcmToWav(
    makeSinePcm({ sampleRate: 44100, channels: 2, bitDepth: 16, ms: 400 }),
    {
      sampleRate: 44100,
      channels: 2,
      bitDepth: 16,
    },
  )
  const wav44Info = analyzeAudio(wav44Buffer, {}, 'auto')
  check(
    '带 WAV 头直接识别：44.1kHz/stereo → 400ms 原样透传',
    wav44Info.source === 'wav' &&
      wav44Info.sampleRate === 44100 &&
      wav44Info.channels === 2 &&
      wav44Info.durationMs === 400 &&
      wav44Info.buffer === wav44Buffer,
  )
  const wav8Info = analyzeAudio(
    pcmToWav(Buffer.alloc(8000), { sampleRate: 8000, channels: 1, bitDepth: 8 }),
    {},
    'auto',
  )
  check(
    '8kHz / 8bit / 单声道 WAV 解析正确（1s）',
    wav8Info.sampleRate === 8000 && wav8Info.bitsPerSample === 8 && wav8Info.durationMs === 1000,
  )
  const wav48Info = analyzeAudio(
    pcmToWav(Buffer.alloc(48000 * 2 * 2 * 0.5), { sampleRate: 48000, channels: 2, bitDepth: 16 }),
    {},
    'wav',
  )
  check(
    '48kHz / 16bit / 立体声 WAV 解析正确（500ms）',
    wav48Info.sampleRate === 48000 && wav48Info.channels === 2 && wav48Info.durationMs === 500,
  )
  const wav24Info = analyzeAudio(
    pcmToWav(Buffer.alloc(24000 * 3), { sampleRate: 24000, channels: 1, bitDepth: 24 }),
    {},
    'auto',
  )
  check(
    '24bit 位深的 fmt 字段与时长正确（1s）',
    wav24Info.bitsPerSample === 24 &&
      wav24Info.durationMs === 1000 &&
      wav24Info.sampleRate === 24000,
  )
  const formatChunk = Buffer.alloc(24)
  formatChunk.write('fmt ', 0, 'ascii')
  formatChunk.writeUInt32LE(16, 4)
  formatChunk.writeUInt16LE(1, 8)
  formatChunk.writeUInt16LE(1, 10)
  formatChunk.writeUInt32LE(22050, 12)
  formatChunk.writeUInt32LE(44100, 16)
  formatChunk.writeUInt16LE(2, 20)
  formatChunk.writeUInt16LE(16, 22)
  const listInfoChunk = Buffer.concat([
    Buffer.from('LIST', 'ascii'),
    Buffer.alloc(4),
    Buffer.from('INFO', 'ascii'),
  ])
  listInfoChunk.writeUInt32LE(4, 4)
  const pcmData = Buffer.alloc(22050 * 2)
  const dataChunk = Buffer.alloc(8)
  dataChunk.write('data', 0, 'ascii')
  dataChunk.writeUInt32LE(pcmData.length, 4)
  const wavBody = Buffer.concat([
    Buffer.from('WAVE', 'ascii'),
    listInfoChunk,
    formatChunk,
    dataChunk,
    pcmData,
  ])
  const riffHeader = Buffer.alloc(8)
  riffHeader.write('RIFF', 0, 'ascii')
  riffHeader.writeUInt32LE(wavBody.length, 4)
  const extraChunkAudio = analyzeAudio(Buffer.concat([riffHeader, wavBody]), {}, 'auto')
  check(
    'WAV 带额外 LIST chunk（22.05kHz mono 1s）也能解析',
    extraChunkAudio.source === 'wav' &&
      extraChunkAudio.sampleRate === 22050 &&
      extraChunkAudio.durationMs === 1000,
    `${extraChunkAudio.sampleRate}Hz ${extraChunkAudio.durationMs}ms`,
  )
  const mp3Buffer = Buffer.concat([
    Buffer.from([0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 0]),
    Buffer.from([0xff, 0xfb, 0x90, 0x64]),
    Buffer.alloc(16000),
  ])
  const mp3Info = analyzeAudio(mp3Buffer, {}, 'auto')
  check(
    'MP3 帧头识别：44.1kHz/stereo + CBR 时长估算',
    mp3Info.container === 'mp3' &&
      mp3Info.ext === 'mp3' &&
      mp3Info.mime === 'audio/mpeg' &&
      mp3Info.sampleRate === 44100 &&
      mp3Info.channels === 2 &&
      mp3Info.durationMs > 500,
    `${mp3Info.container} ${mp3Info.sampleRate}Hz ${mp3Info.channels}ch ${mp3Info.durationMs}ms`,
  )
  const oggInfo = analyzeAudio(
    Buffer.concat([Buffer.from('OggS', 'ascii'), Buffer.alloc(24)]),
    {},
    'auto',
  )
  const flacInfo = analyzeAudio(
    Buffer.concat([Buffer.from('fLaC', 'ascii'), Buffer.alloc(30)]),
    {},
    'auto',
  )
  check(
    'OGG / FLAC 魔数识别为原样透传格式',
    oggInfo.container === 'ogg' &&
      oggInfo.ext === 'ogg' &&
      oggInfo.mime === 'audio/ogg' &&
      flacInfo.container === 'flac' &&
      flacInfo.ext === 'flac' &&
      flacInfo.mime === 'audio/flac',
  )
  check(
    'HTTP 200 却返回 JSON 文本 → 识别为错误',
    throws(() => analyzeAudio(Buffer.from('{"detail":"not audio"}'), {}, 'auto')),
  )
  check(
    '声明 WAV 但没有 RIFF 头 → 报错',
    throws(() => analyzeAudio(makeSinePcm({ ms: 50 }), {}, 'wav')),
  )
}

const ttsReady = await waitFor(() => host.status().tts?.python?.state === 'ready', 5000)
let ttsView = host.status().tts
check(
  'tts 插件运行中',
  indexPlugins(host.status())['tts']?.state === 2,
  indexPlugins(host.status())['tts']?.stateName,
)
check(
  '应用启动即完成 Python 预热（ready，记录解释器与运行时版本）',
  ttsReady &&
    ttsView?.python?.state === 'ready' &&
    ttsView.python.interpreter === process.execPath &&
    ttsView.python.genieTts === 'fake-worker-1.0' &&
    ttsView.python.prewarmMs === 0,
  JSON.stringify({ st: ttsView?.python?.state, exe: ttsView?.python?.interpreter }),
)
check(
  '预热不加载模型：model 仍为 unloaded / not busy',
  ttsView?.model?.state === 'unloaded' &&
    ttsView?.model?.busy === false &&
    ttsView?.defaults?.loadedMatches === false,
  JSON.stringify(ttsView?.model),
)
check(
  'tts 默认视图：开启 / 概率 0.3 / 不自动播放 / 1× / 默认 Yuki 引擎（Chinese + 模型目录 + 参考音频）',
  ttsView?.enabled === true &&
    ttsView?.voiceProb === 0.3 &&
    ttsView?.autoPlay === false &&
    ttsView?.playbackRate === 1 &&
    ttsView?.engines?.length === 1 &&
    ttsView.engines[0].id === 'yuki' &&
    ttsView.engines[0].language === 'Chinese' &&
    /genie-tts/.test(ttsView.engines[0].modelDir) &&
    /yuki_high\.wav$/.test(ttsView.engines[0].refAudioPath) &&
    ttsView.engines[0].refAudioText.includes('娜塔莎'),
  JSON.stringify(ttsView?.engines?.[0]),
)
check(
  '预热阶段 worker 没收到任何 load 命令',
  readWorkerLog().length === 0,
  JSON.stringify(readWorkerLog()),
)

check(
  '未启动模型：speak 被拒绝（提示先点「启动TTS」）',
  await (async () => {
    try {
      await host.ttsInvoke('speak', ['你好'])
      return false
    } catch (error) {
      return /尚未启动|启动TTS/.test(String(error?.message || error))
    }
  })(),
)
check(
  '未启动模型：关闭TTS 是空操作（状态仍 unloaded）',
  (await host.ttsInvoke('stopModel', [])).result?.model?.state === 'unloaded',
)

const engineBase = {
  id: 'ok',
  name: '测试引擎',
  character: 'YUKI',
  language: 'Chinese',
  modelDir: 'D:\\m',
  refAudioPath: 'D:\\r.wav',
  refAudioText: '文本',
}
check(
  '非法引擎 ID / 空名称被拒绝',
  (await rejects(() =>
    host.ttsInvoke('upsertEngine', [{ ...engineBase, id: 'Bad ID!', name: 'x' }]),
  )) && (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engineBase, name: '' }]))),
)
check(
  '旧语言值 Hybrid-Chinese-English 被拒绝并提示支持范围',
  await (async () => {
    try {
      await host.ttsInvoke('upsertEngine', [{ ...engineBase, language: 'Hybrid-Chinese-English' }])
      return false
    } catch (error) {
      return /语言只支持/.test(String(error?.message || error))
    }
  })(),
)
check(
  '空模型目录 / 空参考音频 / 空参考文本被拒绝',
  (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engineBase, modelDir: '' }]))) &&
    (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engineBase, refAudioPath: '' }]))) &&
    (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engineBase, refAudioText: '' }]))),
)
check('未知语音操作被拒绝', await rejects(() => host.ttsInvoke('nope', [])))

setFakeControl({ loadDelayMs: 260 })
resetWorkerLog()
const startPromise = host.ttsInvoke('startModel', [])
await sleep(40)
const duringStartView = host.status().tts
const ignoredStartResult = await host.ttsInvoke('startModel', [])
const ignoredCloseResult = await host.ttsInvoke('stopModel', [])
check(
  '启动中状态：model.state=starting / busy=true',
  duringStartView?.model?.state === 'starting' && duringStartView?.model?.busy === true,
  JSON.stringify(duringStartView?.model),
)
check(
  '启动中收到的「启动TTS」被忽略（立即返回、状态仍 starting）',
  ignoredStartResult.result?.model?.state === 'starting',
)
check(
  '启动中收到的「关闭TTS」被忽略（立即返回、状态仍 starting、不打断）',
  ignoredCloseResult.result?.model?.state === 'starting',
)
const startedView = (await startPromise).result
const startWorkerLog = readWorkerLog()
check(
  '启动TTS 完成：model=loaded，记录引擎与加载耗时',
  startedView?.model?.state === 'loaded' &&
    startedView.model.engineId === 'yuki' &&
    startedView.model.engineName.includes('Yuki') &&
    startedView.model.loadMs >= 200 &&
    startedView.defaults.loadedMatches === true,
  JSON.stringify(startedView?.model),
)
check(
  '过渡中忽略生效：worker 只收到 1 次 load、0 次 unload',
  startWorkerLog.filter((entry) => entry.cmd === 'load').length === 1 &&
    startWorkerLog.every((entry) => entry.cmd !== 'unload'),
  JSON.stringify(startWorkerLog),
)
const loadCommand = startWorkerLog.find((entry) => entry.cmd === 'load')
check(
  'load 命令带上引擎配置（角色 / 语言 / 参考音频文本）',
  loadCommand?.character === 'YUKI' &&
    loadCommand?.language === 'Chinese' &&
    loadCommand?.text.includes('娜塔莎'),
)
check(
  '已加载同配置时再点「启动TTS」是空操作（不重复 load）',
  await (async () => {
    const startResult = await host.ttsInvoke('startModel', [])
    return (
      startResult.result?.model?.state === 'loaded' &&
      readWorkerLog().filter((entry) => entry.cmd === 'load').length === 1
    )
  })(),
)
setFakeControl({})

const firstSpeech = (await host.ttsInvoke('speak', ['你好呀'])).result
check(
  'speak：worker 合成并落盘 .data/tts/audio（tts_c_<hash>.wav）',
  /^tts_c_[a-f0-9]{16}\.wav$/.test(firstSpeech?.audio || '') &&
    fs.existsSync(path.join(dataDir, 'tts', 'audio', firstSpeech.audio)) &&
    firstSpeech.via === 'python',
  String(firstSpeech?.audio),
)
check(
  '音频元数据：WAV / 32000Hz / mono / 16bit / 600ms',
  firstSpeech.container === 'wav' &&
    firstSpeech.sampleRate === 32000 &&
    firstSpeech.channels === 1 &&
    firstSpeech.bitsPerSample === 16 &&
    firstSpeech.durationMs === 600 &&
    firstSpeech.mime === 'audio/wav' &&
    parseWav(fs.readFileSync(path.join(dataDir, 'tts', 'audio', firstSpeech.audio))).sampleRate ===
      32000,
  JSON.stringify({
    c: firstSpeech.container,
    sr: firstSpeech.sampleRate,
    d: firstSpeech.durationMs,
  }),
)
const ttsCallsBeforeCache = readWorkerLog().filter((entry) => entry.cmd === 'tts').length
const cachedSpeech = (await host.ttsInvoke('speak', ['你好呀'])).result
check(
  '同文本再次朗读命中缓存：worker 不再合成、返回同一文件',
  cachedSpeech.cached === true &&
    cachedSpeech.audio === firstSpeech.audio &&
    readWorkerLog().filter((entry) => entry.cmd === 'tts').length === ttsCallsBeforeCache,
)
const secondSpeech = (await host.ttsInvoke('speak', ['第二句话'])).result
check(
  '新文本走 worker 合成一次并产出新文件',
  secondSpeech.audio !== firstSpeech.audio &&
    !secondSpeech.cached &&
    readWorkerLog().filter((entry) => entry.cmd === 'tts').length === ttsCallsBeforeCache + 1 &&
    readWorkerLog().at(-1).text === '第二句话',
)
setFakeControl({ sampleRate: 44100, channels: 2, ms: 400 })
const stereoSpeech = (await host.ttsInvoke('speak', ['四十四千赫兹'])).result
check(
  'worker 产出 44.1kHz/stereo WAV → 原样落盘并解析元数据（400ms）',
  stereoSpeech.container === 'wav' &&
    stereoSpeech.sampleRate === 44100 &&
    stereoSpeech.channels === 2 &&
    stereoSpeech.durationMs === 400,
  `${stereoSpeech.sampleRate}Hz/${stereoSpeech.channels}ch ${stereoSpeech.durationMs}ms`,
)
setFakeControl({})

const audioDataUrl = (await host.ttsInvoke('audioUrl', [firstSpeech.audio])).result
check(
  'audioUrl 返回 data:audio/wav;base64（渲染层 Audio 可直接播）',
  typeof audioDataUrl === 'string' &&
    audioDataUrl.startsWith('data:audio/wav;base64,') &&
    Buffer.from(audioDataUrl.split(',')[1], 'base64').toString('ascii', 0, 4) === 'RIFF',
)
check(
  'audioUrl 拒绝非法文件名 / 不存在的文件',
  (await rejects(() => host.ttsInvoke('audioUrl', ['../settings.json']))) &&
    (await rejects(() => host.ttsInvoke('audioUrl', ['tts_missing.wav']))),
)

const strippedReply = host.ctx
  .get('tts')
  .stripMarkup('前面<tts>第一句</TTS>中间 <tts>第二句</tts> 后面')
check(
  'stripMarkup：大小写 / 多标签剥离并合并朗读内容',
  strippedReply.spoken === '第一句，第二句' &&
    !strippedReply.content.includes('<tts') &&
    strippedReply.content.includes('前面') &&
    strippedReply.content.includes('后面'),
  JSON.stringify(strippedReply),
)
resetWorkerLog()
const historyBeforeVoice = host.history().length
const voiceReply = await host.chatSend('说句语音')
check(
  'mock 回复带 <tts> 标签时被剥离成干净正文',
  voiceReply.content.includes('好呀') &&
    !voiceReply.content.includes('<tts>') &&
    !voiceReply.content.includes('</tts>'),
  JSON.stringify(String(voiceReply.content).slice(0, 40)),
)
check(
  '独立语音消息挂到 reply.voice（audio / spoken / durationMs / engine）',
  !!voiceReply.voice?.audio &&
    voiceReply.voice.spoken === '你好呀，我在这儿呢，今天也请多关照。' &&
    voiceReply.voice.durationMs === 600 &&
    voiceReply.voice.engineId === 'yuki' &&
    fs.existsSync(path.join(dataDir, 'tts', 'audio', voiceReply.voice.audio)),
  JSON.stringify({ audio: voiceReply.voice?.audio, spoken: voiceReply.voice?.spoken }),
)
const historyAfterVoice = host.history()
check(
  '语音消息随回复落库 sessions.json（history 里带 voice）',
  historyAfterVoice.length === historyBeforeVoice + 2 &&
    historyAfterVoice.at(-1).voice?.audio === voiceReply.voice.audio &&
    readWorkerLog().some(
      (entry) => entry.cmd === 'tts' && entry.text === '你好呀，我在这儿呢，今天也请多关照。',
    ),
)

ttsView = (await host.ttsInvoke('updateSettings', [{ enabled: false }])).result
check(
  '关闭总闸：视图 enabled=false，语音提示词置空',
  ttsView.enabled === false &&
    host.ctx.get('tts').voiceHint() === '' &&
    host.ctx.get('tts').forcedHint() === '',
)
check('关闭总闸：朗读 speak 被拒绝', await rejects(() => host.ttsInvoke('speak', ['不行'])))
resetWorkerLog()
const offReply = await host.chatSend('说句语音')
check(
  '关闭总闸：<tts> 仍被剥离但不合成（worker 零请求），模型保持 loaded',
  offReply.content.includes('好呀') &&
    !offReply.content.includes('<tts>') &&
    offReply.voice === undefined &&
    readWorkerLog().length === 0 &&
    host.status().tts?.model?.state === 'loaded',
  `worker=${JSON.stringify(readWorkerLog())}`,
)
await host.ttsInvoke('updateSettings', [{ enabled: true }])

setFakeControl({ loadDelayMs: 40 })
ttsView = (
  await host.ttsInvoke('upsertEngine', [
    {
      id: 'yuki',
      name: 'Yuki（改过参考文本）',
      character: 'YUKI',
      language: 'Chinese',
      modelDir: ttsView.engines[0].modelDir,
      refAudioPath: ttsView.engines[0].refAudioPath,
      refAudioText: '改过的参考文本',
    },
  ])
).result
check(
  '保存引擎后：loadedMatches=false（内存里仍是旧配置）',
  ttsView.model.state === 'loaded' && ttsView.defaults.loadedMatches === false,
)
check(
  '配置已变更未重启：speak 被拒绝并说明原因',
  await (async () => {
    try {
      await host.ttsInvoke('speak', ['试试'])
      return false
    } catch (error) {
      return /关闭TTS|启动TTS|已变更/.test(String(error?.message || error))
    }
  })(),
)
setFakeControl({ unloadDelayMs: 220 })
resetWorkerLog()
const stopPromise = host.ttsInvoke('stopModel', [])
await sleep(40)
const duringStopView = host.status().tts
const ignoredStartDuringStop = await host.ttsInvoke('startModel', [])
const ignoredStopDuringStop = await host.ttsInvoke('stopModel', [])
check(
  '关闭中状态：model.state=stopping / busy=true；启动与再次关闭都被忽略',
  duringStopView?.model?.state === 'stopping' &&
    duringStopView?.model?.busy === true &&
    ignoredStartDuringStop.result?.model?.state === 'stopping' &&
    ignoredStopDuringStop.result?.model?.state === 'stopping',
)
const stoppedView = (await stopPromise).result
check(
  '关闭TTS 完成：model 回到 unloaded、loadedMatches=false',
  stoppedView?.model?.state === 'unloaded' &&
    stoppedView?.model?.busy === false &&
    stoppedView?.defaults?.loadedMatches === false,
  JSON.stringify(stoppedView?.model),
)
check(
  '过渡中忽略生效：worker 只收到 1 次 unload、0 次 load',
  readWorkerLog().filter((entry) => entry.cmd === 'unload').length === 1 &&
    readWorkerLog().every((entry) => entry.cmd !== 'load'),
  JSON.stringify(readWorkerLog()),
)
check('关闭后 speak 被拒绝（未启动）', await rejects(() => host.ttsInvoke('speak', ['不行'])))
setFakeControl({})
resetWorkerLog()
const restartedView = (await host.ttsInvoke('startModel', [])).result
check(
  '重新启动TTS 加载改后的配置：worker 收到新 refAudioText',
  restartedView?.model?.state === 'loaded' &&
    restartedView?.defaults?.loadedMatches === true &&
    readWorkerLog().find((entry) => entry.cmd === 'load')?.text === '改过的参考文本',
  JSON.stringify(readWorkerLog()),
)
await host.ttsInvoke('stopModel', [])

setFakeControl({ unloadDelayMs: 30 })
setFakeControl({ failLoad: '模型文件损坏（fake）' })
const failedStartView = (await host.ttsInvoke('startModel', [])).result
check(
  '启动失败：model.state=error 且带可读错误',
  failedStartView?.model?.state === 'error' &&
    /模型文件损坏/.test(failedStartView.model.error || ''),
  failedStartView?.model?.error,
)
check(
  '启动失败后 speak 被拒绝并带原因',
  await (async () => {
    try {
      await host.ttsInvoke('speak', ['试试'])
      return false
    } catch (error) {
      return /未就绪|模型文件损坏/.test(String(error?.message || error))
    }
  })(),
)
const resetAfterFailView = (await host.ttsInvoke('stopModel', [])).result
check(
  '失败态可「关闭TTS」复位回 unloaded',
  resetAfterFailView?.model?.state === 'unloaded',
  JSON.stringify(resetAfterFailView?.model),
)
setFakeControl({})
const recoveredView = (await host.ttsInvoke('startModel', [])).result
check(
  '清掉故障后重新启动TTS 成功',
  recoveredView?.model?.state === 'loaded' && recoveredView?.defaults?.loadedMatches === true,
)

setFakeControl({ failTts: '推理失败（fake）' })
{
  let errorMessage = ''
  try {
    await host.ttsInvoke('speak', ['这句会失败'])
  } catch (error) {
    errorMessage = String(error?.message || error)
  }
  check('worker 合成报错透传（failTts）', /推理失败/.test(errorMessage), errorMessage.slice(0, 120))
}
setFakeControl({})

ttsView = (
  await host.ttsInvoke('upsertEngine', [
    {
      id: 'alt',
      name: '备用音色',
      character: 'ALT',
      language: 'English',
      modelDir: 'D:\\models\\alt',
      refAudioPath: 'D:\\ref\\alt.wav',
      refAudioText: 'hello there',
    },
  ])
).result
check(
  '新增引擎配置落盘（本地版不再有 url/format 字段）',
  ttsView.engines.length === 2 &&
    ttsView.engines.some((engine) => engine.id === 'alt' && engine.language === 'English') &&
    !('url' in ttsView.engines[0]) &&
    JSON.parse(fs.readFileSync(path.join(dataDir, 'tts', 'settings.json'), 'utf8')).engines
      .length === 2,
)
ttsView = (await host.ttsInvoke('setActiveEngine', ['alt'])).result
check(
  '切换当前引擎 → alt（内存仍是 yuki，标记不一致）',
  ttsView.activeEngine === 'alt' &&
    ttsView.defaults.loadedMatches === false &&
    ttsView.model.state === 'loaded',
)
await host.ttsInvoke('setActiveEngine', ['yuki'])
check(
  '切回 yuki 后 loadedMatches 恢复 true（指纹未变）',
  host.status().tts?.defaults?.loadedMatches === true,
)
let hitEngineLimit = false
try {
  for (let index = 0; index < 12; index++) {
    await host.ttsInvoke('upsertEngine', [
      {
        id: `extra-${index}`,
        name: `extra ${index}`,
        character: 'X',
        language: 'Chinese',
        modelDir: 'm',
        refAudioPath: 'r',
        refAudioText: 't',
      },
    ])
  }
} catch (error) {
  hitEngineLimit = /最多保存/.test(String(error?.message || error))
}
check(
  '引擎数量上限 12 保护',
  hitEngineLimit && host.status().tts.engines.length === 12,
  `count=${host.status().tts.engines.length}`,
)
for (let index = 0; index < 12; index++) {
  try {
    await host.ttsInvoke('removeEngine', [`extra-${index}`])
  } catch {}
}
check('清理 extra 引擎 → 剩 yuki + alt', host.status().tts.engines.length === 2)
ttsView = (
  await host.ttsInvoke('updateSettings', [{ voiceProb: 1, autoPlay: true, playbackRate: 1.5 }])
).result
check(
  '设置更新：概率 1 / 自动播放开 / 播放语速 1.5× 并落盘',
  ttsView.voiceProb === 1 &&
    ttsView.autoPlay === true &&
    ttsView.playbackRate === 1.5 &&
    JSON.parse(fs.readFileSync(path.join(dataDir, 'tts', 'settings.json'), 'utf8')).playbackRate ===
      1.5,
)
check(
  'voiceProb / playbackRate 越界被拒绝',
  (await rejects(() => host.ttsInvoke('updateSettings', [{ voiceProb: 2 }]))) &&
    (await rejects(() => host.ttsInvoke('updateSettings', [{ playbackRate: 5 }]))),
)
check(
  '离线 mock 模式不抽概率闸门（voiceProb=1 仍 wantsVoice=false）',
  host.ctx.get('tts').wantsVoice() === false,
)
check(
  '离线 mock 模式补选口语不发请求（返回空串）',
  (await host.ctx.get('tts').pickSpokenPhrase({ userText: '在吗', replyText: '在' })) === '',
)
await host.ttsInvoke('updateSettings', [{ voiceProb: 0.3, autoPlay: false, playbackRate: 1 }])

await host.dispose()
host = await openHost(dataDir)
check(
  '重启后 Python 自动重新预热就绪',
  await waitFor(() => host.status().tts?.python?.state === 'ready', 5000),
)
ttsView = host.status().tts
check(
  '重启后引擎列表 / 当前引擎恢复，模型回到 unloaded',
  ttsView.engines.length === 2 &&
    ttsView.activeEngine === 'yuki' &&
    ttsView.model.state === 'unloaded',
)
await host.ttsInvoke('removeEngine', ['alt'])
check('移除备用引擎后剩 yuki', host.status().tts.engines.length === 1)

let canDeleteAudio = true
try {
  const probeFilePath = path.join(dataDir, 'tts', 'audio', 'tts_probe_delete.wav')
  fs.writeFileSync(probeFilePath, 'x')
  fs.unlinkSync(probeFilePath)
} catch {
  canDeleteAudio = false
}
const clearResult = (await host.ttsInvoke('clearAudio', [])).result
if (canDeleteAudio) {
  check(
    'clearAudio 清空语音文件',
    clearResult.removed >= 4 && clearResult.failed === 0 && clearResult.stats.files === 0,
    `removed=${clearResult.removed}`,
  )
} else {
  check(
    'clearAudio：删除被沙箱拦截时如实返回 failed + error 与剩余数量',
    clearResult.removed === 0 &&
      clearResult.failed >= 4 &&
      !!clearResult.error &&
      clearResult.stats.files === clearResult.failed,
    `removed=${clearResult.removed} failed=${clearResult.failed} error=${clearResult.error}`,
  )
}
check(
  '清空后 speak 仍被拒绝（模型已卸载，需重新启动TTS）',
  await rejects(() => host.ttsInvoke('speak', ['你好呀'])),
)
await host.ttsInvoke('startModel', [])
resetWorkerLog()
const afterClearSpeech = (await host.ttsInvoke('speak', ['你好呀'])).result
check(
  '清空后再启动并合成仍可用（不命中旧缓存）',
  !!afterClearSpeech?.audio &&
    afterClearSpeech.cached === false &&
    fs.existsSync(path.join(dataDir, 'tts', 'audio', afterClearSpeech.audio)) &&
    readWorkerLog().some((entry) => entry.cmd === 'tts'),
)
await host.ttsInvoke('stopModel', [])

await host.toggle('tools-shell', false)
await new Promise((resolve) => setTimeout(resolve, 120))
hostStatus = host.status()
check(
  '卸载 tools-shell → agent-loop 等待依赖',
  hostStatus.plugins.find((entry) => entry.id === 'agent-loop').state === 0,
  hostStatus.plugins.find((entry) => entry.id === 'agent-loop').stateName,
)
check(
  '卸载 tools-shell → 只读提示词 tool.shell_exec 随之注销',
  hostStatus.prompts?.readonly === 4 &&
    !(await host.promptsInvoke('list', [])).result.some(
      (prompt) => prompt.key === 'tool.shell_exec',
    ),
  JSON.stringify(hostStatus.prompts),
)
check(
  '此时发消息被明确拒绝',
  await (async () => {
    try {
      await host.chatSend('还在吗')
      return false
    } catch {
      return true
    }
  })(),
)
await host.toggle('tools-shell', true)
await new Promise((resolve) => setTimeout(resolve, 120))
check(
  '重挂 tools-shell → agent-loop 自动恢复',
  host.status().plugins.find((entry) => entry.id === 'agent-loop').state === 2,
)
check(
  '重挂 tools-shell → tool.shell_exec 只读提示词回来',
  host.status().prompts?.readonly === 5 &&
    (await host.promptsInvoke('get', ['tool.shell_exec'])).result.includes('shell'),
)

await host.toggle('theme', false)
await new Promise((resolve) => setTimeout(resolve, 150))
hostStatus = host.status()
check(
  '卸载 theme → appearance 置空、CSS 变量清空',
  hostStatus.appearance === null && Object.keys(hostStatus.theme).length === 0,
  JSON.stringify({ appearance: hostStatus.appearance, theme: hostStatus.theme }),
)
await host.toggle('theme', true)
await new Promise((resolve) => setTimeout(resolve, 150))
hostStatus = host.status()
check(
  '重挂 theme → 主题自动恢复且无徽标',
  hostStatus.appearance?.accent === '#009faa' &&
    hostStatus.theme['--accent'] === '#009faa' &&
    !(hostStatus.slots['workspace.header'] ?? []).length,
)

await host.toggle('vector-memory', false)
await new Promise((resolve) => setTimeout(resolve, 220))
hostStatus = host.status()
check(
  '卸载 vector-memory → memory 视图置空，对话仍可用',
  hostStatus.memory === null && /离线演示/.test((await host.chatSend('还在吗')).content),
)
check(
  '卸载 vector-memory → memory.anchor 只读提示词注销',
  hostStatus.prompts?.readonly === 4 &&
    !(await host.promptsInvoke('list', [])).result.some((prompt) => prompt.key === 'memory.anchor'),
)
await host.toggle('vector-memory', true)
await new Promise((resolve) => setTimeout(resolve, 260))
hostStatus = host.status()
check(
  '重挂 vector-memory → 记忆视图恢复',
  hostStatus.memory?.enabled === true && hostStatus.memory?.stats.total === 0,
)
check('重挂 vector-memory → memory.anchor 只读提示词回来', hostStatus.prompts?.readonly === 5)

await host.toggle('tts', false)
await new Promise((resolve) => setTimeout(resolve, 180))
hostStatus = host.status()
check(
  '卸载 tts → 语音视图置空，三个只读提示词注销（剩 2），对话仍可用',
  hostStatus.tts === null &&
    hostStatus.prompts?.readonly === 2 &&
    /离线演示/.test((await host.chatSend('还在吗')).content),
  JSON.stringify({ tts: hostStatus.tts, readonly: hostStatus.prompts?.readonly }),
)
await host.toggle('tts', true)
await new Promise((resolve) => setTimeout(resolve, 220))
hostStatus = host.status()
check(
  '重挂 tts → 视图恢复且只读提示词自动重新注册',
  hostStatus.tts?.enabled === true &&
    hostStatus.tts?.activeEngine === 'yuki' &&
    hostStatus.prompts?.readonly === 5,
  JSON.stringify(hostStatus.prompts),
)

await host.toggle('prompts', false)
await new Promise((resolve) => setTimeout(resolve, 250))
hostStatus = host.status()
check(
  '卸载 prompts → 提示词视图置空，只读注册全部撤回，对话仍可用（走兜底提示词）',
  hostStatus.prompts === null && /离线演示/.test((await host.chatSend('还在吗')).content),
)
await host.toggle('prompts', true)
await new Promise((resolve) => setTimeout(resolve, 320))
hostStatus = host.status()
check(
  '重挂 prompts → 视图恢复且插件只读提示词自动重新注册',
  hostStatus.prompts?.total === 10 && hostStatus.prompts?.readonly === 5,
  JSON.stringify(hostStatus.prompts),
)

await host.toggle('ui-bridge', false)
await new Promise((resolve) => setTimeout(resolve, 150))
hostStatus = host.status()
check(
  '卸载 ui-bridge → theme 插件等待依赖、界面回到 CSS 默认',
  hostStatus.plugins.find((entry) => entry.id === 'theme').state === 0 &&
    hostStatus.appearance === null &&
    Object.keys(hostStatus.slots).length === 0,
)
await host.toggle('ui-bridge', true)
await new Promise((resolve) => setTimeout(resolve, 150))
hostStatus = host.status()
check(
  '重挂 ui-bridge → theme 插件自动恢复',
  hostStatus.plugins.find((entry) => entry.id === 'theme').state === 2 &&
    hostStatus.appearance?.accent === '#009faa' &&
    hostStatus.theme['--accent'] === '#009faa',
)

await host.dispose()
check(
  '全部卸载后无残留运行态',
  host.status().plugins.every((entry) => entry.state === 4),
)
check('onUiState 曾多次推送状态给渲染层', uiStates.length > 0, String(uiStates.length))

console.log(
  (failed ? '\n' + failed + ' 项失败' : '\n全部通过') +
    '（通过 ' +
    passed +
    ' 项；跳过 ' +
    skipped +
    ' 个真实模型场景）',
)
process.exitCode = failed ? 1 : 0
