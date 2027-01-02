// 契约冒烟测试（不需要 Electron，纯 node 跑）：
// 1) 六个插件全部挂上：agent-loop 激活；theme 改主题色并挂摘要徽标
// 2) 对话 + 工具调用 + 落库（原有链路不回退）
// 3) ui.action 通路：临时注册按钮 → 点击事件回传宿主 → 卸载即清
// 4) 主题插件：改主题色 / 按模式改色 / 校验坏值 / 切模式换调色板
// 5) 主题插件：设置背景图片（复制到 .data/theme）+ 坏格式拒绝
// 6) 持久化：dispose 后重建 host，颜色、模式、背景图全部恢复
// 7) 清理：移除背景 / 恢复默认颜色
// 8) 依赖传播：tools-shell 卸载 → agent-loop 等待依赖；theme 卸载 → 主题回退；ui-bridge 卸载 → theme 等待依赖
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { createHost } from '../runtime/host.mjs'
import { decayT, lexicalOverlap, lexicalTokens, MemoryType } from '../plugins/vector-memory/engine.mjs'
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
const check = (label, cond, extra = '') => {
  console.log(`${cond ? 'PASS' : 'FAIL'}  ${label}${extra ? '  -> ' + extra : ''}`)
  if (!cond) failed++
  else passed++
}
const byId = (s) => Object.fromEntries(s.plugins.map((p) => [p.id, p]))
const uiStates = []
const openHost = (dir) =>
  createHost({
    pluginsDir: path.join(root, 'plugins'),
    dataDir: dir,
    onUiState: (state) => uiStates.push(state),
  })

// ── 假 Genie-TTS 服务端：用于验证 HTTP 客户端、格式适配、缓存、404 重试与错误信息 ──
function makeSinePcm({ sampleRate = 32000, channels = 1, bitDepth = 16, ms = 500, freq = 440 } = {}) {
  const bytes = bitDepth / 8
  const frames = Math.round((sampleRate * ms) / 1000)
  const buf = Buffer.alloc(frames * channels * bytes)
  if (bitDepth === 16) {
    for (let i = 0; i < frames; i++) {
      const v = Math.round(Math.sin((2 * Math.PI * freq * i) / sampleRate) * 6000)
      for (let c = 0; c < channels; c++) buf.writeInt16LE(v, (i * channels + c) * 2)
    }
  }
  return buf
}
// ── 假 Python worker（scripts/fake-genie-worker.cjs，用 node 跑）：验证本机进程模式的状态机/协议/音频落盘 ──
const fakeDir = fs.mkdtempSync(path.join(root, '.tmp', 'fake-worker-'))
process.env.Y30_TTS_PYTHON = process.execPath
process.env.Y30_TTS_WORKER = path.join(root, 'scripts', 'fake-genie-worker.cjs')
process.env.Y30_FAKE_WORKER_DIR = fakeDir
const workerLogFile = path.join(fakeDir, 'worker.log')
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const waitFor = async (fn, ms = 8000, step = 40) => {
  const t0 = Date.now()
  while (Date.now() - t0 < ms) {
    if (await fn()) return true
    await sleep(step)
  }
  return false
}
const setFakeControl = (obj) => fs.writeFileSync(path.join(fakeDir, 'control.json'), JSON.stringify(obj || {}), 'utf8')
const resetWorkerLog = () => fs.writeFileSync(workerLogFile, '', 'utf8')
const readWorkerLog = () => {
  try {
    return fs.readFileSync(workerLogFile, 'utf8').split(/\r?\n/).filter(Boolean).map((l) => JSON.parse(l))
  } catch {
    return []
  }
}

const engineTestDir = path.join(dataDir, 'engine-contracts')
fs.mkdirSync(engineTestDir, { recursive: true })
await runMemorySmoke({ directory: engineTestDir, check })

let host = await openHost(dataDir)
const ap = (method, args) => host.appearanceInvoke(method, args)
const throws = (fn) => {
  try {
    fn()
    return false
  } catch {
    return true
  }
}
const rejects = async (fn) => {
  try {
    await fn()
    return false
  } catch {
    return true
  }
}

// 1) 启动
let st = host.status()
let p = byId(st)
check('9 个插件全部扫到', st.plugins.length === 9, st.plugins.map((x) => x.id).join(','))
check('agent-loop 运行中', p['agent-loop'].state === 2, `state=${p['agent-loop'].stateName}`)
check('theme 插件已提供 appearance 视图（默认浅色 / 默认主色）', st.appearance?.mode === 'light' && st.appearance?.accent === '#009faa', JSON.stringify(st.appearance && { mode: st.appearance.mode, accent: st.appearance.accent }))
check('默认调色板已写成 CSS 变量', st.theme['--accent'] === '#009faa' && st.theme['--bg'] === '#f3f3f3' && /^rgba\(255, 255, 255, 0\.78\)$/.test(st.theme['--bg-card'] || ''), JSON.stringify(st.theme))
check('主题插件不再注册全局徽标（workspace.header 为空）', !(st.slots['workspace.header'] ?? []).length, JSON.stringify(st.slots['workspace.header']))
check('llm 处于离线演示模式', st.llmMode === 'mock', String(st.llmMode))

// 2) 对话 + 工具调用
const reply = await host.chatSend('帮我执行 node --version')
check('回复来自工具结果', /v22\./.test(reply.content), reply.content.slice(0, 80))
check('记录了 1 次 shell_exec 调用', reply.steps?.length === 1, (reply.steps || []).map((s) => s.tool).join(','))
const hist = host.history()
check('历史已落库：user + assistant 两条', hist.length === 2 && hist[0].role === 'user' && hist[1].role === 'assistant')
const mdReply = await host.chatSend('来段 markdown 排版演示')
check('mock 能返回 markdown 示例（标题 / 代码块 / 表格）', mdReply.content.includes('### ') && mdReply.content.includes('```') && mdReply.content.includes('| 能力 |'))

// 3) ui.action 通路
let clicks = 0
const offAction = host.ctx.on('ui.action', (payload) => {
  if (payload?.action === 'probe:click') clicks++
})
const disposeProbe = host.ctx.get('ui').register('chat.composer.actions', {
  id: 'probe:btn',
  type: 'button',
  text: 'probe',
  action: 'probe:click',
})
host.uiAction({ action: 'probe:click', id: 'probe:btn' })
check('ui.action 事件回到订阅者', clicks === 1, `clicks=${clicks}`)
check('临时按钮出现在槽位里', (host.status().slots['chat.composer.actions'] ?? []).some((n) => n.id === 'probe:btn'))
disposeProbe()
offAction()
check('disposer 调用后按钮与槽位清空', !host.status().slots['chat.composer.actions'])

// 4) 主题颜色：改主色 / 校验 / 按模式改色 / 切模式
st = ap('setAccent', ['#7C3AED']).status
check('setAccent 生效并规范化为小写', st.appearance.accent === '#7c3aed' && st.theme['--accent'] === '#7c3aed', st.theme['--accent'])
check('改色后不再产生槽位节点', !(st.slots['workspace.header'] ?? []).length)
check('非法颜色被拒绝', throws(() => ap('setAccent', ['red'])))
check('未知颜色项被拒绝', throws(() => ap('setColor', ['light', 'nope', '#112233'])))
check('未知主题操作被拒绝', throws(() => ap('setFoo', [])))

st = ap('setColor', ['light', 'bg', '#eef2ff']).status
check('改浅色页面背景生效', st.theme['--bg'] === '#eef2ff' && st.appearance.light.bg === '#eef2ff', st.theme['--bg'])
check('深色默认值未被误改', st.appearance.dark.bg === '#202020')

st = host.setMode('dark')
check('切深色：模式落盘且调色板整体换为深色', st.mode === 'dark' && st.appearance.mode === 'dark' && st.theme['--bg'] === '#202020' && st.theme['--accent'] === '#7c3aed', st.theme['--bg'])
st = ap('setColor', ['dark', 'text', '#f5f5f5']).status
check('改深色正文文字生效', st.theme['--text'] === '#f5f5f5' && st.appearance.dark.text === '#f5f5f5')
st = host.setMode('light')
check('切回浅色：前半段改动仍在', st.mode === 'light' && st.theme['--bg'] === '#eef2ff' && st.theme['--text'] === '#1a1a1a', `${st.theme['--bg']} / ${st.theme['--text']}`)

// 5) 背景图片
const sample = path.join(root, '.tmp', 'bg-sample.png')
fs.writeFileSync(sample, Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==', 'base64'))
const badSample = path.join(root, '.tmp', 'bg-sample.txt')
fs.writeFileSync(badSample, 'not an image')
st = ap('setBackground', [sample]).status
const bgName = st.appearance.background
check('背景图已复制进 .data/theme 并生成 file:// URL', !!bgName && /^bg-\d+\.png$/.test(bgName) && /^file:\/\/.*bg-\d+\.png$/.test(st.appearance.backgroundUrl || '') && fs.existsSync(path.join(dataDir, 'theme', bgName)), String(bgName))
check('设置背景图后 appearance 记录背景文件名', st.appearance.background === bgName)
check('非图片格式被拒绝', throws(() => ap('setBackground', [badSample])))
check('不存在的文件被拒绝', throws(() => ap('setBackground', [path.join(root, '.tmp', 'no-such.png')])))

// 6) 持久化：重建 host 后恢复
await new Promise((r) => setTimeout(r, 260))
await host.dispose()
const themeJson = JSON.parse(fs.readFileSync(path.join(dataDir, 'theme', 'theme.json'), 'utf8'))
check('theme.json 已落盘', themeJson.accent === '#7c3aed' && themeJson.light.bg === '#eef2ff' && themeJson.dark.text === '#f5f5f5' && themeJson.background === bgName, JSON.stringify({ a: themeJson.accent, bg: themeJson.background }))

host = await openHost(dataDir)
st = host.status()
check('重启后模式与颜色恢复', st.mode === 'light' && st.appearance.accent === '#7c3aed' && st.appearance.light.bg === '#eef2ff' && st.appearance.dark.text === '#f5f5f5')
check('重启后 CSS 变量已按存档应用', st.theme['--accent'] === '#7c3aed' && st.theme['--bg'] === '#eef2ff')
check('重启后背景图恢复', !!st.appearance.backgroundUrl && st.appearance.backgroundUrl.endsWith(bgName))

// 7) 清理：移除背景 / 恢复默认颜色
st = ap('clearBackground', []).status
check('移除背景后外观回到无背景', st.appearance.backgroundUrl === null && st.appearance.background === null)
check('移除背景后背景字段清空', st.appearance.background === null && !(st.slots['workspace.header'] ?? []).length)
st = ap('resetColors', []).status
check('恢复默认颜色：主色 / 两套调色板全部回默认', st.appearance.accent === '#009faa' && st.appearance.light.bg === '#f3f3f3' && st.appearance.dark.text === '#e0e0e0' && st.theme['--accent'] === '#009faa' && st.theme['--bg'] === '#f3f3f3')

// 8) 模型 API 对接（llm-deepseek）
let lv = host.status().llm
check('默认无 Key → 离线演示模式', lv?.mode === 'mock' && lv?.hasKey === false && lv?.model === 'deepseek-chat' && lv?.baseUrl === 'https://api.deepseek.com', JSON.stringify(lv && { mode: lv.mode, model: lv.model }))
const mockTest = await host.llmTest()
check('mock 模式测试连接给出明确原因', mockTest.ok === false && /未配置 API Key/.test(mockTest.error || ''), mockTest.error)
let llmRes = host.llmConfigure({ apiKey: 'sk-test-1234567890', model: 'deepseek-mock', baseUrl: 'https://api.example.com/v1/' })
check('保存 Key 后切到真实接口模式', llmRes.view.mode === 'deepseek' && llmRes.view.hasKey === true && llmRes.view.model === 'deepseek-mock' && llmRes.view.baseUrl === 'https://api.example.com/v1', JSON.stringify({ mode: llmRes.view.mode, base: llmRes.view.baseUrl, model: llmRes.view.model }))
check('界面视图只拿到掩码，不含明文 Key', !JSON.stringify(llmRes.view).includes('sk-test-1234567890') && llmRes.view.keyHint === 'sk-…7890', llmRes.view.keyHint)
check('配置已落盘 .data/llm.json', JSON.parse(fs.readFileSync(path.join(dataDir, 'llm.json'), 'utf8')).apiKey === 'sk-test-1234567890')
check('非法 Base URL 被拒绝', throws(() => host.llmConfigure({ baseUrl: 'ftp://x' })))
check('非法模型名被拒绝', throws(() => host.llmConfigure({ model: 'bad model name' })))
check('过短 API Key 被拒绝', throws(() => host.llmConfigure({ apiKey: 'abc' })))
host.llmConfigure({ baseUrl: 'http://127.0.0.1:1/v1' })
const badTest = await host.llmTest()
check('测试连接遇到不可达接口返回失败而非崩溃', badTest.ok === false && !!badTest.error && typeof badTest.latencyMs === 'number', badTest.error)
host.llmConfigure({ baseUrl: 'https://api.example.com/v1', model: 'deepseek-mock' })
check('清空 model / baseUrl 回落默认值', host.llmConfigure({ model: '', baseUrl: '' }).view.baseUrl === 'https://api.deepseek.com' && host.llmConfigure({ model: 'deepseek-mock', baseUrl: 'https://api.example.com/v1' }).view.model === 'deepseek-mock')

await host.dispose()
host = await openHost(dataDir)
lv = host.status().llm
check('重启后模型配置恢复（Key / 模型 / Base URL）', lv?.mode === 'deepseek' && lv?.hasKey === true && lv?.model === 'deepseek-mock' && lv?.baseUrl === 'https://api.example.com/v1' && lv?.keyHint === 'sk-…7890', JSON.stringify({ mode: lv?.mode, model: lv?.model }))
llmRes = host.llmConfigure({ apiKey: '' })
check('清除 Key → 回到离线演示模式', llmRes.view.mode === 'mock' && llmRes.view.hasKey === false && !JSON.parse(fs.readFileSync(path.join(dataDir, 'llm.json'), 'utf8')).apiKey)
llmRes = host.llmConfigure({ model: '', baseUrl: '' })
check('清空模型配置后回到默认值', llmRes.view.model === 'deepseek-chat' && llmRes.view.baseUrl === 'https://api.deepseek.com')

// 9) 向量记忆（vector-memory）
const memSvc = host.ctx.get('memory')
check('memory 服务已提供（recallForTurn / ingestReply）', !!memSvc && typeof memSvc.recallForTurn === 'function' && typeof memSvc.ingestReply === 'function')
let mst = host.status().memory
check('记忆视图：启用 + 初始 0 条', !!mst && mst.enabled === true && mst.stats.total === 0, JSON.stringify(mst && mst.stats))
const warmed = await memSvc.warmup()
const modelPresent = !!mst.modelDir
if (modelPresent) check('本地 bge-small-zh 嵌入模型就绪', warmed === true && host.status().memory.ready === true)
else check('缺少模型时预热返回 false，并明确报告未就绪及错误', warmed === false && host.status().memory.ready === false && !!host.status().memory.error)
if (warmed) {
  const in1 = await host.memoryInvoke('write', [{ content: '用户有低血压，常居上海', type: 0, importance: 0.85 }])
  const in2 = await host.memoryInvoke('write', [{ content: '用户喜欢喝美式咖啡', type: 1, importance: 0.7 }])
  const in3 = await host.memoryInvoke('write', [{ content: '用户最近在练音游 Phigros', type: 2, importance: 0.45 }])
  const id1 = in1.result?.id, id2 = in2.result?.id, id3 = in3.result?.id
  check('写入三条记忆（真实 embedding）成功', id1 > 0 && id2 > 0 && id3 > 0, `${id1},${id2},${id3}`)
  check('记忆计数 3 条且均为活跃', host.status().memory.stats.total === 3 && host.status().memory.stats.active === 3, JSON.stringify(host.status().memory.stats))
  const hitRes = await host.memoryInvoke('search', ['我是不是低血压啊', 5])
  const hit = hitRes.result?.[0]
  check('检索命中低血压记忆（Sim ≥ 0.55，带 sim/score）', !!hit && hit.content.includes('低血压') && hit.sim >= 0.55 && typeof hit.score === 'number', hit ? `${hit.content} sim=${hit.sim.toFixed(3)} score=${hit.score.toFixed(3)}` : 'none')
  check('不相关查询不误召回（天气）', (await host.memoryInvoke('search', ['今天天气怎么样', 5])).result.length === 0)
  const beforeHit = host.ctx.get('memory').listAll().find((x) => x.id === id1)
  await host.chatSend('我低血压怎么办')
  await new Promise((r) => setTimeout(r, 200))
  const afterHit = host.ctx.get('memory').listAll().find((x) => x.id === id1)
  check('对话命中：确认命中（hitCount+1、imp+0.02）', afterHit.hitCount === beforeHit.hitCount + 1 && Math.abs(afterHit.imp - (0.85 + 0.02)) < 1e-4, `hit=${afterHit.hitCount} imp=${afterHit.imp.toFixed(3)}`)
  await host.chatSend('今天天气真不错')
  await new Promise((r) => setTimeout(r, 200))
  check('无关对话不再涨命中', host.ctx.get('memory').listAll().find((x) => x.id === id1).hitCount === afterHit.hitCount)
  const cleaned = memSvc.ingestReply('好呀，%W^用户喜欢猫^W% 记住了')
  check('意图刻录锚点被摘除，只留干净正文', !cleaned.includes('%W^') && cleaned.includes('好呀') && cleaned.includes('记住了'), JSON.stringify(cleaned))
  await new Promise((r) => setTimeout(r, 400))
  const anchorMem = host.ctx.get('memory').listAll().find((x) => x.content === '用户喜欢猫')
  check('锚点异步写入为「偏好 w=0.7 来源对话」', !!anchorMem && anchorMem.type === 1 && Math.abs(anchorMem.imp - 0.7) < 1e-4 && anchorMem.source === 0 && host.status().memory.stats.total === 4, anchorMem ? `#${anchorMem.id} type=${anchorMem.type} imp=${anchorMem.imp}` : 'none')
  const stOff = (await host.memoryInvoke('updateSettings', [{ enabled: false }])).result
  check('停用记忆：视图 enabled=false', stOff.enabled === false)
  check('停用后检索返回空', (await host.memoryInvoke('search', ['我是不是低血压啊', 5])).result.length === 0)
  await host.chatSend('我低血压怎么办')
  await new Promise((r) => setTimeout(r, 200))
  check('停用后对话不再确认命中', host.ctx.get('memory').listAll().find((x) => x.id === id1).hitCount === afterHit.hitCount)
  await host.memoryInvoke('updateSettings', [{ enabled: true }])
  await host.memoryInvoke('setImportance', [id2, 0.33])
  check('手动改权重生效', Math.abs(host.ctx.get('memory').listAll().find((x) => x.id === id2).imp - 0.33) < 1e-4)
  const mt = await host.memoryInvoke('maintain', [])
  check('立即维护返回 {decayed,recycled,total}', typeof mt.result?.decayed === 'number' && typeof mt.result?.recycled === 'number' && mt.result.total === 4)
  await host.memoryInvoke('delete', [id3])
  check('删除记忆后剩 3 条', host.status().memory.stats.total === 3)
  await host.memoryInvoke('clearAll', [])
  check('清空全部记忆', host.status().memory.stats.total === 0)

  // 管理检索 probe：记忆页不设 0.55 阈值，短词也能看到 Top 候选；对话注入仍走严格 search
  await host.memoryInvoke('write', [{ content: '用户是一名学生', type: 0, importance: 0.7 }])
  check('严格检索（对话口径）：查询「职业」低于 0.55 仍返回空', (await host.memoryInvoke('search', ['职业', 5])).result.length === 0)
  const probed = await host.memoryInvoke('probe', ['职业', 5])
  const probedStu = probed.result.find((h) => h.content.includes('学生'))
  check('管理检索 probe：「职业」不再空，学生进入候选且标注不可注入', probed.result.length >= 1 && !!probedStu && probedStu.injectable === false && probedStu.sim < 0.55, probed.result.map((h) => `${h.content.slice(0, 6)}:${h.sim.toFixed(2)}${h.injectable ? '✓' : ''}`).join(' | '))
  const probedWord = await host.memoryInvoke('probe', ['学生', 5])
  const topWord = probedWord.result[0]
  check('管理检索 probe：「学生」字面+语义命中置顶，Sim≥0.55 且标可注入', !!topWord && topWord.content.includes('学生') && topWord.sim >= 0.55 && topWord.injectable === true && topWord.literal === true, topWord ? `${topWord.content} sim=${topWord.sim.toFixed(3)} injectable=${topWord.injectable} literal=${topWord.literal}` : 'none')
  await host.memoryInvoke('clearAll', [])
  check('清理 probe 测试数据后恢复 0 条', host.status().memory.stats.total === 0)

} else {
  skip('真实 embedding 的记忆集成场景：' + (modelPresent ? '模型加载失败（就绪检查已记为失败）' : '未提供本地 model.onnx / tokenizer.json'))
  const unavailableWrite = await host.memoryInvoke('write', [{ content: '缺少模型时不应写入', type: 0 }])
  check('模型不可用时写入明确失败，不留下空向量记忆', unavailableWrite.result?.ok === false && unavailableWrite.result?.id === -1 && host.status().memory.stats.total === 0)
  check('模型不可用时检索与管理检索均返回空集合', (await host.memoryInvoke('search', ['低血压', 5])).result.length === 0 && (await host.memoryInvoke('probe', ['低血压', 5])).result.length === 0)
  check('模型不可用不阻断离线对话', /离线演示/.test((await host.chatSend('你好')).content))
}

check('decayT：事实半衰期 180 天 → 0.5', Math.abs(decayT(MemoryType.FACT, 180 * 86400 * 1000) - 0.5) < 1e-6)
check('decayT：事件半衰期 1 小时 → 0.5', Math.abs(decayT(MemoryType.EVENT, 3600 * 1000) - 0.5) < 1e-6)
check('词面重合：Phigros 整词命中', lexicalOverlap(lexicalTokens('phigros 音游'), '用户最近在练音游 Phigros') > 0)

// 10) 提示词中心（prompts）：内置可自定义 + 插件自带只读汇总
let pst = host.status().prompts
check('提示词视图：共 10 条（5 内置 + 5 插件只读），初始 0 自定义', !!pst && pst.total === 10 && pst.customized === 0 && pst.readonly === 5, JSON.stringify(pst))
const plist = (await host.promptsInvoke('list', [])).result
const pbk = Object.fromEntries(plist.map((p) => [p.key, p]))
check('内置可编辑提示词齐全（agent.system / agent.tools / memory.*）', ['agent.system', 'agent.tools', 'memory.inject', 'memory.extract_fact', 'memory.summarize'].every((k) => pbk[k] && pbk[k].source === 'builtin' && pbk[k].readonly === false))
check('插件自带提示词只读汇总（tool.shell_exec / memory.anchor / tts.*）', pbk['tool.shell_exec']?.readonly === true && pbk['tool.shell_exec']?.plugin === 'tools-shell' && pbk['memory.anchor']?.readonly === true && pbk['memory.anchor']?.plugin === 'vector-memory' && pbk['memory.anchor'].text.includes('%W^') && pbk['tts.voice_hint']?.readonly === true && pbk['tts.voice_hint']?.plugin === 'tts' && pbk['tts.voice_hint'].text.includes('<tts>') && pbk['tts.forced_voice']?.readonly === true && pbk['tts.spoken_phrase']?.readonly === true && pbk['tts.spoken_phrase'].vars.includes('user_text'))
check('工具调用规则提示词含 shell_exec / Windows / 超时要点', /shell_exec/.test(pbk['agent.tools'].text) && /Windows/.test(pbk['agent.tools'].text) && /超时/.test(pbk['agent.tools'].text))
check('工具 description 直接来自只读提示词（展示=生效）', host.ctx.get('tools').list().find((t) => t.name === 'shell_exec').description === pbk['tool.shell_exec'].text)
const shaBefore = pbk['agent.system'].text
const setRes = await host.promptsInvoke('set', ['agent.system', '你是测试助手，回答只用一句话。'])
check('自定义内置提示词：视图更新并标已自定义', setRes.result?.customized === true && setRes.status?.prompts?.customized === 1 && setRes.status?.prompts?.total === 10)
check('覆盖写入 .data/prompts/prompts.json', JSON.parse(fs.readFileSync(path.join(dataDir, 'prompts', 'prompts.json'), 'utf8')).overrides['agent.system'] === '你是测试助手，回答只用一句话。')
check('插件只读提示词拒绝修改', await rejects(() => host.promptsInvoke('set', ['tool.shell_exec', 'hack'])))
check('未知提示词与未知操作被拒绝', (await rejects(() => host.promptsInvoke('set', ['nope.key', 'x']))) && (await rejects(() => host.promptsInvoke('setAll', []))))
const rendered = host.ctx.get('prompts').render('memory.inject', { memories: '- A', user_text: '问题Q' })
check('render 替换模板变量', rendered.includes('- A') && rendered.includes('问题Q') && !rendered.includes('{{'))

if (warmed) {
  // 自定义 memory.inject 真正接到对话注入链路：置空 → 命中但不注入不确认；改回 → 确认恢复
  await host.memoryInvoke('write', [{ content: '用户有低血压，常居上海', type: 0, importance: 0.85 }])
  const idNew = host.ctx.get('memory').listAll()[0].id
  await host.promptsInvoke('set', ['memory.inject', ''])
  await host.chatSend('我低血压怎么办')
  await new Promise((r) => setTimeout(r, 220))
  check('memory.inject 置空后：命中但不注入、不确认（hitCount 仍 0）', host.ctx.get('memory').listAll().find((x) => x.id === idNew).hitCount === 0)
  await host.promptsInvoke('set', ['memory.inject', '【自定义记忆模板】{{memories}}｜{{user_text}}'])
  await host.chatSend('我低血压怎么办')
  await new Promise((r) => setTimeout(r, 220))
  check('恢复自定义模板后：命中重新确认（hitCount=1）', host.ctx.get('memory').listAll().find((x) => x.id === idNew).hitCount === 1)
  await host.promptsInvoke('reset', ['memory.inject'])
} else {
  skip('memory.inject 的真实向量命中集成场景：未就绪的嵌入模型；模板渲染与持久化仍正常校验')
}
await host.promptsInvoke('reset', ['agent.system'])
check('reset 后恢复默认、已自定义归零', (await host.promptsInvoke('get', ['agent.system'])).result === shaBefore && host.status().prompts.customized === 0)

// 持久化 + resetAll
await host.promptsInvoke('set', ['agent.system', '临时覆盖 A'])
await host.promptsInvoke('set', ['memory.summarize', '临时覆盖 B'])
await host.dispose()
host = await openHost(dataDir)
check('重启后提示词覆盖恢复（2 条已自定义，只读提示词重新注册）', host.status().prompts.customized === 2 && host.status().prompts.readonly === 5 && (await host.promptsInvoke('get', ['agent.system'])).result === '临时覆盖 A')
const ra = await host.promptsInvoke('resetAll', [])
check('全部恢复默认 → 0 条自定义且文本回默认', ra.result?.reset === 2 && host.status().prompts.customized === 0 && (await host.promptsInvoke('get', ['agent.system'])).result === shaBefore)
await host.memoryInvoke('clearAll', [])
check('清理提示词集成测试的记忆', host.status().memory.stats.total === 0)

// 10.5) 语音合成（tts）：本机 Python worker（scripts/fake-genie-worker.cjs 同协议假 worker）+ 启动/关闭状态机 + 音频适配 + 对话接线
{
  // ---- 音频适配纯函数（多采样率 / 声道 / 位深 / 额外 chunk；保留裸 PCM 补头与 MP3/OGG/FLAC 魔数能力）----
  const pcm32 = makeSinePcm({ sampleRate: 32000, channels: 1, bitDepth: 16, ms: 500 })
  const wrapped = analyzeAudio(pcm32, { sampleRate: 32000, channels: 1, bitDepth: 16 }, 'auto')
  check('裸 PCM 自动补 WAV 头：32kHz/mono/16bit → 500ms', wrapped.source === 'pcm' && wrapped.container === 'wav' && wrapped.sampleRate === 32000 && wrapped.channels === 1 && wrapped.bitsPerSample === 16 && wrapped.durationMs === 500 && wrapped.buffer.toString('ascii', 0, 4) === 'RIFF' && wrapped.buffer.toString('ascii', 8, 12) === 'WAVE', `${wrapped.container} ${wrapped.sampleRate}Hz/${wrapped.channels}ch ${wrapped.durationMs}ms`)
  const back = parseWav(wrapped.buffer)
  check('补头后的 WAV 能被 parseWav 原样读回（fmt/data 一致）', !!back && back.formatTag === 1 && back.sampleRate === 32000 && back.channels === 1 && back.bitsPerSample === 16 && back.dataSize === pcm32.length)
  const wav44 = pcmToWav(makeSinePcm({ sampleRate: 44100, channels: 2, bitDepth: 16, ms: 400 }), { sampleRate: 44100, channels: 2, bitDepth: 16 })
  const a44 = analyzeAudio(wav44, {}, 'auto')
  check('带 WAV 头直接识别：44.1kHz/stereo → 400ms 原样透传', a44.source === 'wav' && a44.sampleRate === 44100 && a44.channels === 2 && a44.durationMs === 400 && a44.buffer === wav44)
  const a8 = analyzeAudio(pcmToWav(Buffer.alloc(8000), { sampleRate: 8000, channels: 1, bitDepth: 8 }), {}, 'auto')
  check('8kHz / 8bit / 单声道 WAV 解析正确（1s）', a8.sampleRate === 8000 && a8.bitsPerSample === 8 && a8.durationMs === 1000)
  const a48 = analyzeAudio(pcmToWav(Buffer.alloc(48000 * 2 * 2 * 0.5), { sampleRate: 48000, channels: 2, bitDepth: 16 }), {}, 'wav')
  check('48kHz / 16bit / 立体声 WAV 解析正确（500ms）', a48.sampleRate === 48000 && a48.channels === 2 && a48.durationMs === 500)
  const a24 = analyzeAudio(pcmToWav(Buffer.alloc(24000 * 3), { sampleRate: 24000, channels: 1, bitDepth: 24 }), {}, 'auto')
  check('24bit 位深的 fmt 字段与时长正确（1s）', a24.bitsPerSample === 24 && a24.durationMs === 1000 && a24.sampleRate === 24000)
  const fmtChunk = Buffer.alloc(24)
  fmtChunk.write('fmt ', 0, 'ascii')
  fmtChunk.writeUInt32LE(16, 4)
  fmtChunk.writeUInt16LE(1, 8)
  fmtChunk.writeUInt16LE(1, 10)
  fmtChunk.writeUInt32LE(22050, 12)
  fmtChunk.writeUInt32LE(44100, 16)
  fmtChunk.writeUInt16LE(2, 20)
  fmtChunk.writeUInt16LE(16, 22)
  const listChunk = Buffer.concat([Buffer.from('LIST', 'ascii'), Buffer.alloc(4), Buffer.from('INFO', 'ascii')])
  listChunk.writeUInt32LE(4, 4)
  const data = Buffer.alloc(22050 * 2)
  const dataChunk = Buffer.alloc(8)
  dataChunk.write('data', 0, 'ascii')
  dataChunk.writeUInt32LE(data.length, 4)
  const bodyBuf = Buffer.concat([Buffer.from('WAVE', 'ascii'), listChunk, fmtChunk, dataChunk, data])
  const riffHead = Buffer.alloc(8)
  riffHead.write('RIFF', 0, 'ascii')
  riffHead.writeUInt32LE(bodyBuf.length, 4)
  const ac = analyzeAudio(Buffer.concat([riffHead, bodyBuf]), {}, 'auto')
  check('WAV 带额外 LIST chunk（22.05kHz mono 1s）也能解析', ac.source === 'wav' && ac.sampleRate === 22050 && ac.durationMs === 1000, `${ac.sampleRate}Hz ${ac.durationMs}ms`)
  const mp3 = Buffer.concat([Buffer.from([0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 0]), Buffer.from([0xff, 0xfb, 0x90, 0x64]), Buffer.alloc(16000)])
  const am = analyzeAudio(mp3, {}, 'auto')
  check('MP3 帧头识别：44.1kHz/stereo + CBR 时长估算', am.container === 'mp3' && am.ext === 'mp3' && am.mime === 'audio/mpeg' && am.sampleRate === 44100 && am.channels === 2 && am.durationMs > 500, `${am.container} ${am.sampleRate}Hz ${am.channels}ch ${am.durationMs}ms`)
  const ogg = analyzeAudio(Buffer.concat([Buffer.from('OggS', 'ascii'), Buffer.alloc(24)]), {}, 'auto')
  const flac = analyzeAudio(Buffer.concat([Buffer.from('fLaC', 'ascii'), Buffer.alloc(30)]), {}, 'auto')
  check('OGG / FLAC 魔数识别为原样透传格式', ogg.container === 'ogg' && ogg.ext === 'ogg' && ogg.mime === 'audio/ogg' && flac.container === 'flac' && flac.ext === 'flac' && flac.mime === 'audio/flac')
  check('HTTP 200 却返回 JSON 文本 → 识别为错误', throws(() => analyzeAudio(Buffer.from('{"detail":"not audio"}'), {}, 'auto')))
  check('声明 WAV 但没有 RIFF 头 → 报错', throws(() => analyzeAudio(makeSinePcm({ ms: 50 }), {}, 'wav')))
}

// ---- 预热：应用启动即 spawn Python 并 import（不 load_character）----
const ttsReady = await waitFor(() => host.status().tts?.python?.state === 'ready', 5000)
let tv = host.status().tts
check('tts 插件运行中', byId(host.status())['tts']?.state === 2, byId(host.status())['tts']?.stateName)
check('应用启动即完成 Python 预热（ready，记录解释器与运行时版本）', ttsReady && tv?.python?.state === 'ready' && tv.python.interpreter === process.execPath && tv.python.genieTts === 'fake-worker-1.0' && tv.python.prewarmMs === 0, JSON.stringify({ st: tv?.python?.state, exe: tv?.python?.interpreter }))
check('预热不加载模型：model 仍为 unloaded / not busy', tv?.model?.state === 'unloaded' && tv?.model?.busy === false && tv?.defaults?.loadedMatches === false, JSON.stringify(tv?.model))
check('tts 默认视图：开启 / 概率 0.3 / 不自动播放 / 1× / 默认 Yuki 引擎（Chinese + 模型目录 + 参考音频）', tv?.enabled === true && tv?.voiceProb === 0.3 && tv?.autoPlay === false && tv?.playbackRate === 1 && tv?.engines?.length === 1 && tv.engines[0].id === 'yuki' && tv.engines[0].language === 'Chinese' && /genie-tts/.test(tv.engines[0].modelDir) && /yuki_high\.wav$/.test(tv.engines[0].refAudioPath) && tv.engines[0].refAudioText.includes('娜塔莎'), JSON.stringify(tv?.engines?.[0]))
check('预热阶段 worker 没收到任何 load 命令', readWorkerLog().length === 0, JSON.stringify(readWorkerLog()))

// ---- 未启动模型：朗读被拒绝；关闭是空操作 ----
check('未启动模型：speak 被拒绝（提示先点「启动TTS」）', await (async () => { try { await host.ttsInvoke('speak', ['你好']); return false } catch (err) { return /尚未启动|启动TTS/.test(String(err?.message || err)) } })())
check('未启动模型：关闭TTS 是空操作（状态仍 unloaded）', (await host.ttsInvoke('stopModel', [])).result?.model?.state === 'unloaded')

// ---- 引擎配置校验（本地进程版去掉 HTTP 地址/格式；语言只认 Chinese/English/Japanese）----
const engBase = { id: 'ok', name: '测试引擎', character: 'YUKI', language: 'Chinese', modelDir: 'D:\\m', refAudioPath: 'D:\\r.wav', refAudioText: '文本' }
check('非法引擎 ID / 空名称被拒绝', (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engBase, id: 'Bad ID!', name: 'x' }]))) && (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engBase, name: '' }]))))
check('旧语言值 Hybrid-Chinese-English 被拒绝并提示支持范围', await (async () => { try { await host.ttsInvoke('upsertEngine', [{ ...engBase, language: 'Hybrid-Chinese-English' }]); return false } catch (err) { return /语言只支持/.test(String(err?.message || err)) } })())
check('空模型目录 / 空参考音频 / 空参考文本被拒绝', (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engBase, modelDir: '' }]))) && (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engBase, refAudioPath: '' }]))) && (await rejects(() => host.ttsInvoke('upsertEngine', [{ ...engBase, refAudioText: '' }]))))
check('未知语音操作被拒绝', await rejects(() => host.ttsInvoke('nope', [])))

// ---- 启动TTS：过渡中忽略「启动TTS」「关闭TTS」的输入 ----
setFakeControl({ loadDelayMs: 260 })
resetWorkerLog()
const startP = host.ttsInvoke('startModel', [])
await sleep(40)
const duringStart = host.status().tts
const ignoredStart = await host.ttsInvoke('startModel', [])
const ignoredClose = await host.ttsInvoke('stopModel', [])
check('启动中状态：model.state=starting / busy=true', duringStart?.model?.state === 'starting' && duringStart?.model?.busy === true, JSON.stringify(duringStart?.model))
check('启动中收到的「启动TTS」被忽略（立即返回、状态仍 starting）', ignoredStart.result?.model?.state === 'starting')
check('启动中收到的「关闭TTS」被忽略（立即返回、状态仍 starting、不打断）', ignoredClose.result?.model?.state === 'starting')
const started = (await startP).result
const startLog = readWorkerLog()
check('启动TTS 完成：model=loaded，记录引擎与加载耗时', started?.model?.state === 'loaded' && started.model.engineId === 'yuki' && started.model.engineName.includes('Yuki') && started.model.loadMs >= 200 && started.defaults.loadedMatches === true, JSON.stringify(started?.model))
check('过渡中忽略生效：worker 只收到 1 次 load、0 次 unload', startLog.filter((x) => x.cmd === 'load').length === 1 && startLog.every((x) => x.cmd !== 'unload'), JSON.stringify(startLog))
const loadCmd = startLog.find((x) => x.cmd === 'load')
check('load 命令带上引擎配置（角色 / 语言 / 参考音频文本）', loadCmd?.character === 'YUKI' && loadCmd?.language === 'Chinese' && loadCmd?.text.includes('娜塔莎'))
check('已加载同配置时再点「启动TTS」是空操作（不重复 load）', await (async () => { const r = await host.ttsInvoke('startModel', []); return r.result?.model?.state === 'loaded' && readWorkerLog().filter((x) => x.cmd === 'load').length === 1 })())
setFakeControl({})

// ---- 合成：落盘 / 元数据 / 缓存 / 多采样率 ----
const s1 = (await host.ttsInvoke('speak', ['你好呀'])).result
check('speak：worker 合成并落盘 .data/tts/audio（tts_c_<hash>.wav）', /^tts_c_[a-f0-9]{16}\.wav$/.test(s1?.audio || '') && fs.existsSync(path.join(dataDir, 'tts', 'audio', s1.audio)) && s1.via === 'python', String(s1?.audio))
check('音频元数据：WAV / 32000Hz / mono / 16bit / 600ms', s1.container === 'wav' && s1.sampleRate === 32000 && s1.channels === 1 && s1.bitsPerSample === 16 && s1.durationMs === 600 && s1.mime === 'audio/wav' && parseWav(fs.readFileSync(path.join(dataDir, 'tts', 'audio', s1.audio))).sampleRate === 32000, JSON.stringify({ c: s1.container, sr: s1.sampleRate, d: s1.durationMs }))
const ttsCalls1 = readWorkerLog().filter((x) => x.cmd === 'tts').length
const s2 = (await host.ttsInvoke('speak', ['你好呀'])).result
check('同文本再次朗读命中缓存：worker 不再合成、返回同一文件', s2.cached === true && s2.audio === s1.audio && readWorkerLog().filter((x) => x.cmd === 'tts').length === ttsCalls1)
const s3 = (await host.ttsInvoke('speak', ['第二句话'])).result
check('新文本走 worker 合成一次并产出新文件', s3.audio !== s1.audio && !s3.cached && readWorkerLog().filter((x) => x.cmd === 'tts').length === ttsCalls1 + 1 && readWorkerLog().at(-1).text === '第二句话')
setFakeControl({ sampleRate: 44100, channels: 2, ms: 400 })
const sw = (await host.ttsInvoke('speak', ['四十四千赫兹'])).result
check('worker 产出 44.1kHz/stereo WAV → 原样落盘并解析元数据（400ms）', sw.container === 'wav' && sw.sampleRate === 44100 && sw.channels === 2 && sw.durationMs === 400, `${sw.sampleRate}Hz/${sw.channels}ch ${sw.durationMs}ms`)
setFakeControl({})

const dataUrl = (await host.ttsInvoke('audioUrl', [s1.audio])).result
check('audioUrl 返回 data:audio/wav;base64（渲染层 Audio 可直接播）', typeof dataUrl === 'string' && dataUrl.startsWith('data:audio/wav;base64,') && Buffer.from(dataUrl.split(',')[1], 'base64').toString('ascii', 0, 4) === 'RIFF')
check('audioUrl 拒绝非法文件名 / 不存在的文件', (await rejects(() => host.ttsInvoke('audioUrl', ['../settings.json']))) && (await rejects(() => host.ttsInvoke('audioUrl', ['tts_missing.wav']))))

// ---- 对话接线：<tts> 标签剥离 → 独立语音消息落库 ----
const stripped = host.ctx.get('tts').stripMarkup('前面<tts>第一句</TTS>中间 <tts>第二句</tts> 后面')
check('stripMarkup：大小写 / 多标签剥离并合并朗读内容', stripped.spoken === '第一句，第二句' && !stripped.content.includes('<tts') && stripped.content.includes('前面') && stripped.content.includes('后面'), JSON.stringify(stripped))
resetWorkerLog()
const histBeforeVoice = host.history().length
const voiceReply = await host.chatSend('说句语音')
check('mock 回复带 <tts> 标签时被剥离成干净正文', voiceReply.content.includes('好呀') && !voiceReply.content.includes('<tts>') && !voiceReply.content.includes('</tts>'), JSON.stringify(String(voiceReply.content).slice(0, 40)))
check('独立语音消息挂到 reply.voice（audio / spoken / durationMs / engine）', !!voiceReply.voice?.audio && voiceReply.voice.spoken === '你好呀，我在这儿呢，今天也请多关照。' && voiceReply.voice.durationMs === 600 && voiceReply.voice.engineId === 'yuki' && fs.existsSync(path.join(dataDir, 'tts', 'audio', voiceReply.voice.audio)), JSON.stringify({ audio: voiceReply.voice?.audio, spoken: voiceReply.voice?.spoken }))
const histVoice = host.history()
check('语音消息随回复落库 sessions.json（history 里带 voice）', histVoice.length === histBeforeVoice + 2 && histVoice.at(-1).voice?.audio === voiceReply.voice.audio && readWorkerLog().some((x) => x.cmd === 'tts' && x.text === '你好呀，我在这儿呢，今天也请多关照。'))

// ---- 总闸关闭：不注入提示词、不合成、<tts> 仍剥离 ----
tv = (await host.ttsInvoke('updateSettings', [{ enabled: false }])).result
check('关闭总闸：视图 enabled=false，语音提示词置空', tv.enabled === false && host.ctx.get('tts').voiceHint() === '' && host.ctx.get('tts').forcedHint() === '')
check('关闭总闸：朗读 speak 被拒绝', await rejects(() => host.ttsInvoke('speak', ['不行'])))
resetWorkerLog()
const offReply = await host.chatSend('说句语音')
check('关闭总闸：<tts> 仍被剥离但不合成（worker 零请求），模型保持 loaded', offReply.content.includes('好呀') && !offReply.content.includes('<tts>') && offReply.voice === undefined && readWorkerLog().length === 0 && host.status().tts?.model?.state === 'loaded', `worker=${JSON.stringify(readWorkerLog())}`)
await host.ttsInvoke('updateSettings', [{ enabled: true }])

// ---- 配置热改：与内存模型不一致拒绝合成；关闭→启动加载新配置（关闭过渡中同样忽略输入）----
setFakeControl({ loadDelayMs: 40 })
tv = (await host.ttsInvoke('upsertEngine', [{ id: 'yuki', name: 'Yuki（改过参考文本）', character: 'YUKI', language: 'Chinese', modelDir: tv.engines[0].modelDir, refAudioPath: tv.engines[0].refAudioPath, refAudioText: '改过的参考文本' }])).result
check('保存引擎后：loadedMatches=false（内存里仍是旧配置）', tv.model.state === 'loaded' && tv.defaults.loadedMatches === false)
check('配置已变更未重启：speak 被拒绝并说明原因', await (async () => { try { await host.ttsInvoke('speak', ['试试']); return false } catch (err) { return /关闭TTS|启动TTS|已变更/.test(String(err?.message || err)) } })())
setFakeControl({ unloadDelayMs: 220 })
resetWorkerLog()
const stopP = host.ttsInvoke('stopModel', [])
await sleep(40)
const duringStop = host.status().tts
const ignoredStart2 = await host.ttsInvoke('startModel', [])
const ignoredStop2 = await host.ttsInvoke('stopModel', [])
check('关闭中状态：model.state=stopping / busy=true；启动与再次关闭都被忽略', duringStop?.model?.state === 'stopping' && duringStop?.model?.busy === true && ignoredStart2.result?.model?.state === 'stopping' && ignoredStop2.result?.model?.state === 'stopping')
const stopped = (await stopP).result
check('关闭TTS 完成：model 回到 unloaded、loadedMatches=false', stopped?.model?.state === 'unloaded' && stopped?.model?.busy === false && stopped?.defaults?.loadedMatches === false, JSON.stringify(stopped?.model))
check('过渡中忽略生效：worker 只收到 1 次 unload、0 次 load', readWorkerLog().filter((x) => x.cmd === 'unload').length === 1 && readWorkerLog().every((x) => x.cmd !== 'load'), JSON.stringify(readWorkerLog()))
check('关闭后 speak 被拒绝（未启动）', await rejects(() => host.ttsInvoke('speak', ['不行'])))
setFakeControl({})
resetWorkerLog()
const restarted = (await host.ttsInvoke('startModel', [])).result
check('重新启动TTS 加载改后的配置：worker 收到新 refAudioText', restarted?.model?.state === 'loaded' && restarted?.defaults?.loadedMatches === true && readWorkerLog().find((x) => x.cmd === 'load')?.text === '改过的参考文本', JSON.stringify(readWorkerLog()))
await host.ttsInvoke('stopModel', [])

// ---- 启动失败可恢复（error → 关闭复位 → 重新启动成功）----
setFakeControl({ unloadDelayMs: 30 })
setFakeControl({ failLoad: '模型文件损坏（fake）' })
const failedStart = (await host.ttsInvoke('startModel', [])).result
check('启动失败：model.state=error 且带可读错误', failedStart?.model?.state === 'error' && /模型文件损坏/.test(failedStart.model.error || ''), failedStart?.model?.error)
check('启动失败后 speak 被拒绝并带原因', await (async () => { try { await host.ttsInvoke('speak', ['试试']); return false } catch (err) { return /未就绪|模型文件损坏/.test(String(err?.message || err)) } })())
const resetAfterFail = (await host.ttsInvoke('stopModel', [])).result
check('失败态可「关闭TTS」复位回 unloaded', resetAfterFail?.model?.state === 'unloaded', JSON.stringify(resetAfterFail?.model))
setFakeControl({})
const okAgain = (await host.ttsInvoke('startModel', [])).result
check('清掉故障后重新启动TTS 成功', okAgain?.model?.state === 'loaded' && okAgain?.defaults?.loadedMatches === true)

// ---- 合成失败透传 worker 错误 ----
setFakeControl({ failTts: '推理失败（fake）' })
{
  let msg = ''
  try {
    await host.ttsInvoke('speak', ['这句会失败'])
  } catch (err) {
    msg = String(err?.message || err)
  }
  check('worker 合成报错透传（failTts）', /推理失败/.test(msg), msg.slice(0, 120))
}
setFakeControl({})

// ---- 引擎列表管理 / 设置 / 持久化 ----
tv = (await host.ttsInvoke('upsertEngine', [{ id: 'alt', name: '备用音色', character: 'ALT', language: 'English', modelDir: 'D:\\models\\alt', refAudioPath: 'D:\\ref\\alt.wav', refAudioText: 'hello there' }])).result
check('新增引擎配置落盘（本地版不再有 url/format 字段）', tv.engines.length === 2 && tv.engines.some((e) => e.id === 'alt' && e.language === 'English') && !('url' in tv.engines[0]) && JSON.parse(fs.readFileSync(path.join(dataDir, 'tts', 'settings.json'), 'utf8')).engines.length === 2)
tv = (await host.ttsInvoke('setActiveEngine', ['alt'])).result
check('切换当前引擎 → alt（内存仍是 yuki，标记不一致）', tv.activeEngine === 'alt' && tv.defaults.loadedMatches === false && tv.model.state === 'loaded')
await host.ttsInvoke('setActiveEngine', ['yuki'])
check('切回 yuki 后 loadedMatches 恢复 true（指纹未变）', host.status().tts?.defaults?.loadedMatches === true)
let limitHit = false
try {
  for (let i = 0; i < 12; i++) {
    await host.ttsInvoke('upsertEngine', [{ id: `extra-${i}`, name: `extra ${i}`, character: 'X', language: 'Chinese', modelDir: 'm', refAudioPath: 'r', refAudioText: 't' }])
  }
} catch (err) {
  limitHit = /最多保存/.test(String(err?.message || err))
}
check('引擎数量上限 12 保护', limitHit && host.status().tts.engines.length === 12, `count=${host.status().tts.engines.length}`)
for (let i = 0; i < 12; i++) {
  try {
    await host.ttsInvoke('removeEngine', [`extra-${i}`])
  } catch {}
}
check('清理 extra 引擎 → 剩 yuki + alt', host.status().tts.engines.length === 2)
tv = (await host.ttsInvoke('updateSettings', [{ voiceProb: 1, autoPlay: true, playbackRate: 1.5 }])).result
check('设置更新：概率 1 / 自动播放开 / 播放语速 1.5× 并落盘', tv.voiceProb === 1 && tv.autoPlay === true && tv.playbackRate === 1.5 && JSON.parse(fs.readFileSync(path.join(dataDir, 'tts', 'settings.json'), 'utf8')).playbackRate === 1.5)
check('voiceProb / playbackRate 越界被拒绝', (await rejects(() => host.ttsInvoke('updateSettings', [{ voiceProb: 2 }]))) && (await rejects(() => host.ttsInvoke('updateSettings', [{ playbackRate: 5 }]))))
check('离线 mock 模式不抽概率闸门（voiceProb=1 仍 wantsVoice=false）', host.ctx.get('tts').wantsVoice() === false)
check('离线 mock 模式补选口语不发请求（返回空串）', (await host.ctx.get('tts').pickSpokenPhrase({ userText: '在吗', replyText: '在' })) === '')
await host.ttsInvoke('updateSettings', [{ voiceProb: 0.3, autoPlay: false, playbackRate: 1 }])

// 重启恢复：dispose 关闭 Python；再起 host 自动重新预热，模型需重新点启动
await host.dispose()
host = await openHost(dataDir)
check('重启后 Python 自动重新预热就绪', await waitFor(() => host.status().tts?.python?.state === 'ready', 5000))
tv = host.status().tts
check('重启后引擎列表 / 当前引擎恢复，模型回到 unloaded', tv.engines.length === 2 && tv.activeEngine === 'yuki' && tv.model.state === 'unloaded')
await host.ttsInvoke('removeEngine', ['alt'])
check('移除备用引擎后剩 yuki', host.status().tts.engines.length === 1)

// 清空音频（本机沙箱可能拦截删除：按能力断言两种诚实结果）
let canDelete = true
try {
  const probeFile = path.join(dataDir, 'tts', 'audio', 'tts_probe_delete.wav')
  fs.writeFileSync(probeFile, 'x')
  fs.unlinkSync(probeFile)
} catch {
  canDelete = false
}
const cleared = (await host.ttsInvoke('clearAudio', [])).result
if (canDelete) {
  check('clearAudio 清空语音文件', cleared.removed >= 4 && cleared.failed === 0 && cleared.stats.files === 0, `removed=${cleared.removed}`)
} else {
  check('clearAudio：删除被沙箱拦截时如实返回 failed + error 与剩余数量', cleared.removed === 0 && cleared.failed >= 4 && !!cleared.error && cleared.stats.files === cleared.failed, `removed=${cleared.removed} failed=${cleared.failed} error=${cleared.error}`)
}
check('清空后 speak 仍被拒绝（模型已卸载，需重新启动TTS）', await rejects(() => host.ttsInvoke('speak', ['你好呀'])))
await host.ttsInvoke('startModel', [])
resetWorkerLog()
const afterClear = (await host.ttsInvoke('speak', ['你好呀'])).result
check('清空后再启动并合成仍可用（不命中旧缓存）', !!afterClear?.audio && afterClear.cached === false && fs.existsSync(path.join(dataDir, 'tts', 'audio', afterClear.audio)) && readWorkerLog().some((x) => x.cmd === 'tts'))
await host.ttsInvoke('stopModel', [])


// 9) 依赖传播与卸载
await host.toggle('tools-shell', false)
await new Promise((r) => setTimeout(r, 120))
st = host.status()
check('卸载 tools-shell → agent-loop 等待依赖', st.plugins.find((x) => x.id === 'agent-loop').state === 0, st.plugins.find((x) => x.id === 'agent-loop').stateName)
check('卸载 tools-shell → 只读提示词 tool.shell_exec 随之注销', st.prompts?.readonly === 4 && !(await host.promptsInvoke('list', [])).result.some((p) => p.key === 'tool.shell_exec'), JSON.stringify(st.prompts))
check('此时发消息被明确拒绝', await (async () => { try { await host.chatSend('还在吗'); return false } catch { return true } })())
await host.toggle('tools-shell', true)
await new Promise((r) => setTimeout(r, 120))
check('重挂 tools-shell → agent-loop 自动恢复', host.status().plugins.find((x) => x.id === 'agent-loop').state === 2)
check('重挂 tools-shell → tool.shell_exec 只读提示词回来', host.status().prompts?.readonly === 5 && (await host.promptsInvoke('get', ['tool.shell_exec'])).result.includes('shell'))

await host.toggle('theme', false)
await new Promise((r) => setTimeout(r, 150))
st = host.status()
check('卸载 theme → appearance 置空、CSS 变量清空', st.appearance === null && Object.keys(st.theme).length === 0, JSON.stringify({ appearance: st.appearance, theme: st.theme }))
await host.toggle('theme', true)
await new Promise((r) => setTimeout(r, 150))
st = host.status()
check('重挂 theme → 主题自动恢复且无徽标', st.appearance?.accent === '#009faa' && st.theme['--accent'] === '#009faa' && !(st.slots['workspace.header'] ?? []).length)

await host.toggle('vector-memory', false)
await new Promise((r) => setTimeout(r, 220))
st = host.status()
check('卸载 vector-memory → memory 视图置空，对话仍可用', st.memory === null && /离线演示/.test((await host.chatSend('还在吗')).content))
check('卸载 vector-memory → memory.anchor 只读提示词注销', st.prompts?.readonly === 4 && !(await host.promptsInvoke('list', [])).result.some((p) => p.key === 'memory.anchor'))
await host.toggle('vector-memory', true)
await new Promise((r) => setTimeout(r, 260))
st = host.status()
check('重挂 vector-memory → 记忆视图恢复', st.memory?.enabled === true && st.memory?.stats.total === 0)
check('重挂 vector-memory → memory.anchor 只读提示词回来', st.prompts?.readonly === 5)

await host.toggle('tts', false)
await new Promise((r) => setTimeout(r, 180))
st = host.status()
check('卸载 tts → 语音视图置空，三个只读提示词注销（剩 2），对话仍可用', st.tts === null && st.prompts?.readonly === 2 && /离线演示/.test((await host.chatSend('还在吗')).content), JSON.stringify({ tts: st.tts, readonly: st.prompts?.readonly }))
await host.toggle('tts', true)
await new Promise((r) => setTimeout(r, 220))
st = host.status()
check('重挂 tts → 视图恢复且只读提示词自动重新注册', st.tts?.enabled === true && st.tts?.activeEngine === 'yuki' && st.prompts?.readonly === 5, JSON.stringify(st.prompts))

await host.toggle('prompts', false)
await new Promise((r) => setTimeout(r, 250))
st = host.status()
check('卸载 prompts → 提示词视图置空，只读注册全部撤回，对话仍可用（走兜底提示词）', st.prompts === null && /离线演示/.test((await host.chatSend('还在吗')).content))
await host.toggle('prompts', true)
await new Promise((r) => setTimeout(r, 320))
st = host.status()
check('重挂 prompts → 视图恢复且插件只读提示词自动重新注册', st.prompts?.total === 10 && st.prompts?.readonly === 5, JSON.stringify(st.prompts))

await host.toggle('ui-bridge', false)
await new Promise((r) => setTimeout(r, 150))
st = host.status()
check('卸载 ui-bridge → theme 插件等待依赖、界面回到 CSS 默认', st.plugins.find((x) => x.id === 'theme').state === 0 && st.appearance === null && Object.keys(st.slots).length === 0)
await host.toggle('ui-bridge', true)
await new Promise((r) => setTimeout(r, 150))
st = host.status()
check('重挂 ui-bridge → theme 插件自动恢复', st.plugins.find((x) => x.id === 'theme').state === 2 && st.appearance?.accent === '#009faa' && st.theme['--accent'] === '#009faa')

await host.dispose()
check('全部卸载后无残留运行态', host.status().plugins.every((x) => x.state === 4))
check('onUiState 曾多次推送状态给渲染层', uiStates.length > 0, String(uiStates.length))

console.log((failed ? '\n' + failed + ' 项失败' : '\n全部通过') + '（通过 ' + passed + ' 项；跳过 ' + skipped + ' 个真实模型场景）')
// 不用 process.exit：本机沙箱里硬退出偶尔卡在原生资源 teardown；设置 exitCode 后让事件循环自己收尾
process.exitCode = failed ? 1 : 0
