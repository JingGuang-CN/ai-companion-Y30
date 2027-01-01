// vector-memory（向量记忆插件）——对齐安卓端 vmem + MemoryEngine 的口径：
// - 本地 bge-small-zh-v1.5（ONNX，512 维）做嵌入，不联网
// - 写入：embedding → ACTIVE；检索：Sim≥0.55，S=Sim×w_m×T 粗排 + 词面重合重排，DORMANT×0.3
// - 命中即加权：confirmHit（+0.02/条，hitCount+1，刷新 touchedAt，DORMANT 唤醒）
// - 维护：每 30 分钟推进三态 + 冷却衰减 + 回收过期 OVER；也可手动 maintain()
// - 对话接入（agent-loop 通过 ctx.get('memory') 软依赖调用）：
//     recallForTurn(userText) → 命中则返回「已知相关记忆：…」注入文本并确认命中
//     ingestReply(replyText) → 摘除并写入 %W^…^W% 意图刻录，返回干净正文
//     afterReply({userText, history}) → 真实模型模式下的即时事实提取 + 每 N 轮总结（mock 不发请求）
// - 持久化：{dataDir}/memory/memories.json（含 base64 向量）、{dataDir}/memory/settings.json
import fs from 'node:fs'
import path from 'node:path'
import { Embedder, resolveModelDir } from './embedder.mjs'
import { INJECT_SIM_THRESHOLD, MemoryEngine, MemorySource, MemoryType } from './engine.mjs'

const ANCHOR_RE = /%W\^([\s\S]*?)\^W%/g

// prompts 插件不可用时的兜底（正式文本在 plugins/prompts 的内置目录里，可被用户自定义）
const FB_INJECT = (memories, userText) => `已知相关记忆：\n${memories}\n\n${userText}`
const FB_EXTRACT = (userText) =>
  `从下面用户说的话里提炼值得长期记住的稳定事实/偏好，输出严格 JSON 数组：[{"content":"第三人称陈述（主语用用户）","type":0|1|2,"importance":0~1}]，没有就输出 []。\n\n用户说的话：\n${userText}`
const FB_SUMMARIZE = (transcript) =>
  `阅读下面的对话，提炼值得长期记住的稳定事实、偏好与重要事件，输出严格 JSON 数组：[{"content":"第三人称陈述（主语用用户）","type":0|1|2,"importance":0~1}]，没有就输出 []。\n\n对话：\n${transcript}`

// 插件自带提示词（只读）：记忆刻录协议的语法 %W^…^W% 与本插件 ANCHOR_RE 绑定，由插件拥有
const ANCHOR_PROMPT = `## 长期记忆刻录

当用户明确希望你长期记住某条信息（身份、职业、偏好、习惯、重要事实）时，在回复正文里加入标记：%W^第三人称陈述^W% 。
- 陈述以「用户」作主语，例如：%W^用户是一名学生^W% 。
- 标记会被系统摘除并写入长期记忆，用户看不到它，你也无需解释标记本身。
- 一次最多两条；寒暄、一次性请求和临时信息不要刻录。`

const clamp = (v, lo, hi, dflt) => {
  const n = Number(v)
  return Number.isFinite(n) ? Math.min(hi, Math.max(lo, n)) : dflt
}

/** 解析 AI 返回中的 JSON 数组；容错截取 [ ... ]。 */
function parseDrafts(reply) {
  const s = String(reply ?? '')
  const start = s.indexOf('[')
  const end = s.lastIndexOf(']')
  if (start < 0 || end <= start) return []
  try {
    const arr = JSON.parse(s.slice(start, end + 1))
    if (!Array.isArray(arr)) return []
    return arr
      .map((o) => ({
        content: String(o?.content ?? '').trim(),
        type: clamp(o?.type, 0, 2, 0),
        importance: clamp(o?.importance, 0, 1, 0.5),
      }))
      .filter((d) => d.content)
  } catch {
    return []
  }
}

export default {
  name: 'vector-memory',
  apply(ctx, config = {}) {
    const dataDir = config.dataDir || '.data'
    const memDir = path.join(dataDir, 'memory')
    const settingsFile = path.join(memDir, 'settings.json')
    const log = (...args) => console.log('[vector-memory]', ...args)

    // 插件自带提示词（只读）：prompts 可用时注册；prompts 卸载/重载会自动跟着来去
    ctx.inject(['prompts'], (scoped) => {
      scoped.effect(
        () =>
          scoped.prompts.register({
            key: 'memory.anchor',
            group: '记忆',
            title: '长期记忆刻录协议（%W^…^W%）',
            note: 'vector-memory 自带：告诉模型何时以及如何输出 %W^…^W% 刻录标记；语法与插件正则绑定，只读。',
            text: ANCHOR_PROMPT,
            plugin: 'vector-memory',
          }),
        'vector-memory:prompt',
      )
    })

    const settings = {
      enabled: true,
      autoExtract: true,
      injectTop: 5,
      summaryEvery: 50,
      summaryTop: 50,
      turnCount: 0,
    }
    try {
      Object.assign(settings, JSON.parse(fs.readFileSync(settingsFile, 'utf8')))
    } catch {}

    const saveSettings = () => {
      try {
        fs.mkdirSync(memDir, { recursive: true })
        fs.writeFileSync(settingsFile, JSON.stringify(settings, null, 2), 'utf8')
      } catch (err) {
        console.error('[vector-memory] 写 settings.json 失败：', err)
      }
    }

    const modelDir = resolveModelDir(config.modelDirs || [])
    const embedder = new Embedder(modelDir)
    const engine = new MemoryEngine({ file: path.join(memDir, 'memories.json'), embedder })

    // 后台预热嵌入模型（失败会记在 embedder.error，view() 可见，调用时返回 null 不抛）
    embedder
      .init()
      .then((ok) => {
        if (ok) log(`嵌入模型已加载（${modelDir}）；当前记忆 ${engine.items.length} 条`)
      })
      .catch(() => {})

    // 周期维护：每 30 分钟推进三态 + 冷却衰减 + 回收过期 OVER
    const timer = setInterval(() => {
      try {
        const r = engine.maintain()
        if (r.decayed || r.recycled) log(`周期维护：冷却衰减 ${r.decayed} 条，回收过期 ${r.recycled} 条，共 ${r.total} 条`)
      } catch (err) {
        console.warn('[vector-memory] 周期维护异常（忽略）：', err?.message || err)
      }
    }, 30 * 60 * 1000)
    timer.unref?.()

    async function askLlmJson(prompt) {
      const llm = ctx.get('llm')
      if (!llm || llm.mode !== 'deepseek') return []
      try {
        const res = await llm.chat([{ role: 'user', content: prompt }], { tools: [] })
        return parseDrafts(res?.content || '')
      } catch (err) {
        console.warn('[vector-memory] 记忆提炼失败（忽略）：', err?.message || err)
        return []
      }
    }

    async function extractFacts(userText) {
      const text = String(userText ?? '').trim()
      if (!text) return 0
      const prompts = ctx.get('prompts')
      const prompt = prompts?.render ? prompts.render('memory.extract_fact', { user_text: text }) : FB_EXTRACT(text)
      if (!String(prompt).trim()) return 0
      const drafts = await askLlmJson(prompt)
      let wrote = 0
      for (const d of drafts) {
        const id = await engine.write({ content: d.content, type: d.type, importance: d.importance, source: MemorySource.CHAT })
        if (id > 0) wrote++
      }
      if (wrote) log(`即时提取 ${wrote} 条记忆：${drafts.map((d) => d.content.slice(0, 24)).join('；')}`)
      return wrote
    }

    async function summarize(history) {
      const recent = history
        .slice(-Math.max(1, Number(settings.summaryTop) || 50))
        .map((m) => `${m.role === 'user' ? '用户' : '你'}：${String(m.content || '').replace(/\s+/g, ' ').slice(0, 200)}`)
        .join('\n')
      if (!recent.trim()) return 0
      const prompts = ctx.get('prompts')
      const prompt = prompts?.render ? prompts.render('memory.summarize', { transcript: recent }) : FB_SUMMARIZE(recent)
      if (!String(prompt).trim()) return 0
      const drafts = await askLlmJson(prompt)
      let wrote = 0
      for (const d of drafts) {
        const id = await engine.write({ content: d.content, type: d.type, importance: d.importance, source: MemorySource.CHAT })
        if (id > 0) wrote++
      }
      if (wrote) log(`对话总结写入 ${wrote} 条记忆`)
      return wrote
    }

    const view = () => ({
      ready: embedder.ready,
      error: embedder.error ? String(embedder.error?.message || embedder.error) : null,
      modelDir: modelDir || null,
      enabled: !!settings.enabled,
      autoExtract: !!settings.autoExtract,
      stats: engine.stats(),
      thresholds: { injectSim: 0.55, hitBoost: 0.02, candidateFactor: 4 },
    })

    ctx.provide('memory', {
      view,
      warmup: () => embedder.init(),

      async search(query, topK) {
        if (!settings.enabled) return []
        const q = String(query ?? '').trim()
        if (!q) return []
        return engine.search(q, topK || settings.injectTop)
      },

      // 管理检索（记忆页的检索测试）：不设 0.55 注入门槛，返回 Top 候选并标注
      //   injectable: sim ≥ 0.55（达到对话注入线）
      //   literal:    查询词在记忆里字面出现（短词/专名直接命中，排最前）
      // 对话注入仍走 search() 的严格口径，probe 只用于人看，不参与注入。
      async probe(query, topK = 5) {
        const q = String(query ?? '').trim()
        if (!q) return []
        const k = topK > 0 ? topK : 5
        const hits = await engine.search(q, Math.max(k * 2, 10), Date.now(), 0)
        const needle = q.toLowerCase()
        const marked = hits.map((h) => ({
          ...h,
          literal: h.content.toLowerCase().includes(needle),
          injectable: (h.sim ?? 0) >= INJECT_SIM_THRESHOLD,
        }))
        marked.sort((a, b) => Number(b.literal) - Number(a.literal) || b.score - a.score)
        return marked.slice(0, k)
      },

      async write(input = {}) {
        const id = await engine.write({
          content: input.content,
          type: clamp(input.type, 0, 2, 0),
          importance: clamp(input.importance, 0, 1, 0.5),
          source: input.source ?? MemorySource.MANUAL,
        })
        return { id, ok: id > 0 }
      },

      listAll: () => engine.listAll(),
      delete: (id) => engine.delete(Number(id)),
      setImportance: (id, imp) => engine.setImportance(Number(id), Number(imp)),
      maintain: () => engine.maintain(),
      clearAll: () => engine.clear(),

      updateSettings(patch = {}) {
        if ('enabled' in patch) settings.enabled = !!patch.enabled
        if ('autoExtract' in patch) settings.autoExtract = !!patch.autoExtract
        saveSettings()
        return view()
      },

      /** agent-loop 每轮调用：命中则返回注入文本（已确认命中加权）。 */
      async recallForTurn(userText) {
        if (!settings.enabled) return null
        const q = String(userText ?? '').trim()
        if (!q) return null
        const hits = await engine.search(q, settings.injectTop)
        if (!hits.length) return null
        const prompts = ctx.get('prompts')
        const memoriesText = hits.map((h) => `- ${h.content}`).join('\n')
        const text = prompts?.render ? prompts.render('memory.inject', { memories: memoriesText, user_text: userText }) : FB_INJECT(memoriesText, userText)
        if (!String(text).trim()) {
          log(`命中 ${hits.length} 条记忆但 memory.inject 模板为空，本轮不注入、不确认命中`)
          return null
        }
        engine.confirmHit(hits.map((h) => h.id))
        log(`命中 ${hits.length} 条记忆（已加权 +0.02/条）：${hits.map((h) => `#${h.id} ${h.content.slice(0, 12)} sim=${h.sim.toFixed(2)}`).join('、')}`)
        return { text, hits }
      },

      /** 摘除 %W^…^W% 意图刻录并异步写入（默认按「偏好」0.7）；只返回干净正文。 */
      ingestReply(replyText) {
        const raw = String(replyText ?? '')
        const anchors = []
        let m
        ANCHOR_RE.lastIndex = 0
        while ((m = ANCHOR_RE.exec(raw))) {
          const a = m[1].trim()
          if (a) anchors.push(a)
        }
        const cleaned = raw.replace(ANCHOR_RE, '').trim()
        if (anchors.length && settings.enabled) {
          for (const a of anchors) {
            engine
              .write({ content: a, type: MemoryType.PREF, importance: 0.7, source: MemorySource.CHAT })
              .then((id) => {
                if (id > 0) log(`意图刻录 #${id}：${a.slice(0, 24)}`)
              })
              .catch((err) => console.warn('[vector-memory] 意图刻录失败：', err?.message || err))
          }
        }
        return cleaned
      },

      /** 回复落库后调用：即时事实提取（真实模型）+ 每 N 轮对话总结。 */
      async afterReply({ userText = '', history = [] } = {}) {
        if (!settings.enabled) return
        settings.turnCount = (Number(settings.turnCount) || 0) + 1
        saveSettings()
        if (settings.autoExtract) {
          try {
            await extractFacts(userText)
          } catch (err) {
            console.warn('[vector-memory] 即时提取异常（忽略）：', err?.message || err)
          }
        }
        const every = Number(settings.summaryEvery) || 0
        if (every > 0 && settings.turnCount % every === 0) {
          try {
            await summarize(history)
          } catch (err) {
            console.warn('[vector-memory] 对话总结异常（忽略）：', err?.message || err)
          }
        }
      },
    })

    ctx.effect(() => () => clearInterval(timer), 'vector-memory:timer')
  },
}
