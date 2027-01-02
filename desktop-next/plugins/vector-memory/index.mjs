import fs from 'node:fs'
import path from 'node:path'
import { Embedder, resolveModelDir } from './embedder.mjs'
import { INJECT_SIM_THRESHOLD, MemoryEngine, MemorySource, MemoryType } from './engine.mjs'

const ANCHOR_RE = /%W\^([\s\S]*?)\^W%/g

const FB_INJECT = (memories, userText) => `已知相关记忆：\n${memories}\n\n${userText}`
const FB_EXTRACT = (userText) =>
  `从下面用户说的话里提炼值得长期记住的稳定事实/偏好，输出严格 JSON 数组：[{"content":"第三人称陈述（主语用用户）","type":0|1|2,"importance":0~1}]，没有就输出 []。\n\n用户说的话：\n${userText}`
const FB_SUMMARIZE = (transcript) =>
  `阅读下面的对话，提炼值得长期记住的稳定事实、偏好与重要事件，输出严格 JSON 数组：[{"content":"第三人称陈述（主语用用户）","type":0|1|2,"importance":0~1}]，没有就输出 []。\n\n对话：\n${transcript}`

const ANCHOR_PROMPT = `## 长期记忆刻录

当用户明确希望你长期记住某条信息（身份、职业、偏好、习惯、重要事实）时，在回复正文里加入标记：%W^第三人称陈述^W% 。
- 陈述以「用户」作主语，例如：%W^用户是一名学生^W% 。
- 标记会被系统摘除并写入长期记忆，用户看不到它，你也无需解释标记本身。
- 一次最多两条；寒暄、一次性请求和临时信息不要刻录。`

const clamp = (value, minimum, maximum, fallback) => {
  const number = Number(value)
  return Number.isFinite(number) ? Math.min(maximum, Math.max(minimum, number)) : fallback
}

function parseDrafts(reply) {
  const text = String(reply ?? '')
  const start = text.indexOf('[')
  const end = text.lastIndexOf(']')
  if (start < 0 || end <= start) return []
  try {
    const parsed = JSON.parse(text.slice(start, end + 1))
    if (!Array.isArray(parsed)) return []
    return parsed
      .map((rawDraft) => ({
        content: String(rawDraft?.content ?? '').trim(),
        type: clamp(rawDraft?.type, 0, 2, 0),
        importance: clamp(rawDraft?.importance, 0, 1, 0.5),
      }))
      .filter((draft) => draft.content)
  } catch {
    return []
  }
}

export default {
  name: 'vector-memory',
  apply(ctx, config = {}) {
    const dataDir = config.dataDir || '.data'
    const memoryDir = path.join(dataDir, 'memory')
    const settingsFile = path.join(memoryDir, 'settings.json')
    const log = (...args) => console.log('[vector-memory]', ...args)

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
        fs.mkdirSync(memoryDir, { recursive: true })
        fs.writeFileSync(settingsFile, JSON.stringify(settings, null, 2), 'utf8')
      } catch (error) {
        console.error('[vector-memory] 写 settings.json 失败：', error)
      }
    }

    const modelDir = resolveModelDir(config.modelDirs || [])
    const embedder = config.embedder ?? new Embedder(modelDir)
    const engine = new MemoryEngine({ file: path.join(memoryDir, 'memories.json'), embedder })

    embedder
      .init()
      .then((loaded) => {
        if (loaded) log(`嵌入模型已加载（${modelDir}）；当前记忆 ${engine.items.length} 条`)
      })
      .catch(() => {})

    const timer = setInterval(
      () => {
        try {
          const result = engine.maintain()
          if (result.decayed || result.recycled)
            log(
              `周期维护：冷却衰减 ${result.decayed} 条，回收过期 ${result.recycled} 条，共 ${result.total} 条`,
            )
        } catch (error) {
          console.warn('[vector-memory] 周期维护异常（忽略）：', error?.message || error)
        }
      },
      30 * 60 * 1000,
    )
    timer.unref?.()

    async function askLlmJson(prompt) {
      const llmService = ctx.get('llm')
      if (!llmService || llmService.mode !== 'deepseek') return []
      try {
        const response = await llmService.chat([{ role: 'user', content: prompt }], { tools: [] })
        return parseDrafts(response?.content || '')
      } catch (error) {
        console.warn('[vector-memory] 记忆提炼失败（忽略）：', error?.message || error)
        return []
      }
    }

    async function extractFacts(userText) {
      const text = String(userText ?? '').trim()
      if (!text) return 0
      const promptsService = ctx.get('prompts')
      const prompt = promptsService?.render
        ? promptsService.render('memory.extract_fact', { user_text: text })
        : FB_EXTRACT(text)
      if (!String(prompt).trim()) return 0
      const drafts = await askLlmJson(prompt)
      let wrote = 0
      for (const draft of drafts) {
        const id = await engine.write({
          content: draft.content,
          type: draft.type,
          importance: draft.importance,
          source: MemorySource.CHAT,
        })
        if (id > 0) wrote++
      }
      if (wrote)
        log(
          `即时提取 ${wrote} 条记忆：${drafts.map((draft) => draft.content.slice(0, 24)).join('；')}`,
        )
      return wrote
    }

    async function summarize(history) {
      const recent = history
        .slice(-Math.max(1, Number(settings.summaryTop) || 50))
        .map(
          (message) =>
            `${message.role === 'user' ? '用户' : '你'}：${String(message.content || '')
              .replace(/\s+/g, ' ')
              .slice(0, 200)}`,
        )
        .join('\n')
      if (!recent.trim()) return 0
      const promptsService = ctx.get('prompts')
      const prompt = promptsService?.render
        ? promptsService.render('memory.summarize', { transcript: recent })
        : FB_SUMMARIZE(recent)
      if (!String(prompt).trim()) return 0
      const drafts = await askLlmJson(prompt)
      let wrote = 0
      for (const draft of drafts) {
        const id = await engine.write({
          content: draft.content,
          type: draft.type,
          importance: draft.importance,
          source: MemorySource.CHAT,
        })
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
        const trimmedQuery = String(query ?? '').trim()
        if (!trimmedQuery) return []
        return engine.search(trimmedQuery, topK || settings.injectTop)
      },

      async probe(query, topK = 5) {
        const trimmedQuery = String(query ?? '').trim()
        if (!trimmedQuery) return []
        const limit = topK > 0 ? topK : 5
        const hits = await engine.search(trimmedQuery, Math.max(limit * 2, 10), Date.now(), 0)
        const needle = trimmedQuery.toLowerCase()
        const marked = hits.map((hit) => ({
          ...hit,
          literal: hit.content.toLowerCase().includes(needle),
          injectable: (hit.sim ?? 0) >= INJECT_SIM_THRESHOLD,
        }))
        marked.sort(
          (first, second) =>
            Number(second.literal) - Number(first.literal) || second.score - first.score,
        )
        return marked.slice(0, limit)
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
      setImportance: (id, importance) => engine.setImportance(Number(id), Number(importance)),
      maintain: () => engine.maintain(),
      clearAll: () => engine.clear(),

      updateSettings(patch = {}) {
        if ('enabled' in patch) settings.enabled = !!patch.enabled
        if ('autoExtract' in patch) settings.autoExtract = !!patch.autoExtract
        saveSettings()
        return view()
      },

      async recallForTurn(userText) {
        if (!settings.enabled) return null
        const trimmedQuery = String(userText ?? '').trim()
        if (!trimmedQuery) return null
        const hits = await engine.search(trimmedQuery, settings.injectTop)
        if (!hits.length) return null
        const promptsService = ctx.get('prompts')
        const memoriesText = hits.map((hit) => `- ${hit.content}`).join('\n')
        const text = promptsService?.render
          ? promptsService.render('memory.inject', {
              memories: memoriesText,
              user_text: userText,
            })
          : FB_INJECT(memoriesText, userText)
        if (!String(text).trim()) {
          log(`命中 ${hits.length} 条记忆但 memory.inject 模板为空，本轮不注入、不确认命中`)
          return null
        }
        engine.confirmHit(hits.map((hit) => hit.id))
        log(
          `命中 ${hits.length} 条记忆（已加权 +0.02/条）：${hits.map((hit) => `#${hit.id} ${hit.content.slice(0, 12)} sim=${hit.sim.toFixed(2)}`).join('、')}`,
        )
        return { text, hits }
      },

      ingestReply(replyText) {
        const raw = String(replyText ?? '')
        const anchors = []
        let match
        ANCHOR_RE.lastIndex = 0
        while ((match = ANCHOR_RE.exec(raw))) {
          const anchor = match[1].trim()
          if (anchor) anchors.push(anchor)
        }
        const cleaned = raw.replace(ANCHOR_RE, '').trim()
        if (anchors.length && settings.enabled) {
          for (const anchor of anchors) {
            engine
              .write({
                content: anchor,
                type: MemoryType.PREF,
                importance: 0.7,
                source: MemorySource.CHAT,
              })
              .then((id) => {
                if (id > 0) log(`意图刻录 #${id}：${anchor.slice(0, 24)}`)
              })
              .catch((error) =>
                console.warn('[vector-memory] 意图刻录失败：', error?.message || error),
              )
          }
        }
        return cleaned
      },

      async afterReply({ userText = '', history = [] } = {}) {
        if (!settings.enabled) return
        settings.turnCount = (Number(settings.turnCount) || 0) + 1
        saveSettings()
        if (settings.autoExtract) {
          try {
            await extractFacts(userText)
          } catch (error) {
            console.warn('[vector-memory] 即时提取异常（忽略）：', error?.message || error)
          }
        }
        const summaryInterval = Number(settings.summaryEvery) || 0
        if (summaryInterval > 0 && settings.turnCount % summaryInterval === 0) {
          try {
            await summarize(history)
          } catch (error) {
            console.warn('[vector-memory] 对话总结异常（忽略）：', error?.message || error)
          }
        }
      },
    })

    ctx.effect(() => () => clearInterval(timer), 'vector-memory:timer')
  },
}
