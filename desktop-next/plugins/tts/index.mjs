// tts（语音合成插件）：本机 Python 常驻 worker 直接跑 genie_tts（进程内调用，不走 HTTP）。
// - 应用启动即预热：spawn python → import onnxruntime → import genie_tts（不 load_character），完成后推 python 状态
// - 「启动TTS」：load_character + set_reference_audio（模型进入内存）；「关闭TTS」：卸载角色 + 清参考音频缓存 + gc（释放内存）
// - 启动/关闭过渡中（starting / stopping）两次输入都忽略：不排队、不打断（服务层 guard + UI 按钮禁用）
// - 引擎可扩展：.data/tts/settings.json 的 engines 列表（角色 / 语言 / 模型目录 / 参考音频），可新增、切换、删除
// - 对话接入（agent-loop 软依赖）：voiceHint / forcedHint / wantsVoice / stripMarkup / pickSpokenPhrase / speak
// - 音频：worker 写 WAV 到 .data/tts/tmp/worker-out.wav，Node 侧解析（audio.mjs）后落 .data/tts/audio/tts_*.wav 并缓存
// - 持久化：{dataDir}/tts/settings.json
import fs from 'node:fs'
import path from 'node:path'
import crypto from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { analyzeAudio, mimeOfFile } from './audio.mjs'
import {
  defaultEngines,
  defaultGenieDataDir,
  discoverPython,
  ENGINE_LANGUAGES,
  engineFingerprint,
  GenieWorker,
  normalizeEngine,
} from './genie.mjs'

const TTS_TAG_RE = /<tts>\s*([\s\S]*?)\s*<\/tts>/gi
const AUDIO_FILE_RE = /^tts_[a-z0-9_]+\.(wav|mp3|ogg|flac)$/i
const MAX_AUDIO_FILES = 200
const MAX_ENGINES = 12
const LOAD_TIMEOUT_MS = 240000 // 首次 load_character（含 fp16→fp32 转换）可能很慢
const UNLOAD_TIMEOUT_MS = 60000
const TTS_TIMEOUT_MS = 240000 // 首次合成要提取参考音频特征（hubert）+ 推理

// 插件自带提示词（只读）：<tts> 语法与本插件 TTS_TAG_RE 绑定，所以由插件拥有；prompts 不在时走这里的内置兜底
const VOICE_HINT = `## 语音消息能力

你具备语音消息能力：当你觉得某句话很适合“开口说”而不是“打字”时，把这句话原样用 <tts>…</tts> 包起来即可（例如：<tts>好呀，我在呢</tts>）。App 会把 <tts> 里的内容合成成一条独立语音气泡发出，展示文本里不会出现这个标签，你也无需解释它本身。
- 一次回复最多一段 <tts>；只包真正要说出口的口语短句（一般不超过 40 字），不要把长段正文、列表或代码包进去。
- 输出约束：不要输出任何思考 / 推理 / 内心独白过程；除 <tts> 外不要用其他标签或标记包裹输出。`
const FORCED_HINT = `【本轮强制】你必须把想说给用户听的那一句话用 <tts> 包起来，作为本轮的语音消息（内容你自选），其余内容照常打字。`
const SPOKEN_HINT = `你在和用户聊天。现在请用一句口语、自然、简短（不超过 40 字）的话回应用户刚才的消息，这句话会作为语音消息发出。只输出这一句话本身，不要引号、不要解释、不要 <tts> 标签。

用户刚才说：{{user_text}}
你刚才的文字回复：{{reply_text}}`

const clamp = (v, lo, hi, dflt) => {
  const n = Number(v)
  return Number.isFinite(n) ? Math.min(hi, Math.max(lo, n)) : dflt
}
const fillVars = (tpl, vars = {}) =>
  String(tpl ?? '').replace(/\{\{\s*([A-Za-z0-9_]+)\s*\}\}/g, (_m, k) => (vars[k] === undefined || vars[k] === null ? '' : String(vars[k])))

function baseSettings() {
  return {
    enabled: true,
    voiceProb: 0.3,
    autoPlay: false,
    playbackRate: 1,
    activeEngine: 'yuki',
    engines: defaultEngines(),
    pythonExe: '',
    genieDataDir: defaultGenieDataDir(),
  }
}

function loadSettings(file, log) {
  const s = baseSettings()
  let raw = null
  try {
    raw = JSON.parse(fs.readFileSync(file, 'utf8'))
  } catch {
    return s
  }
  if (!raw || typeof raw !== 'object') return s
  if (typeof raw.enabled === 'boolean') s.enabled = raw.enabled
  if (typeof raw.autoPlay === 'boolean') s.autoPlay = raw.autoPlay
  s.voiceProb = clamp(raw.voiceProb, 0, 1, s.voiceProb)
  s.playbackRate = clamp(raw.playbackRate, 0.5, 2, s.playbackRate)
  if (typeof raw.pythonExe === 'string') s.pythonExe = raw.pythonExe
  if (typeof raw.genieDataDir === 'string' && raw.genieDataDir.trim()) s.genieDataDir = raw.genieDataDir.trim()
  const engines = []
  const seen = new Set()
  for (const e of Array.isArray(raw.engines) ? raw.engines : []) {
    try {
      const n = normalizeEngine(e) // 旧字段 url / format / sampleRate... 会被丢弃
      if (seen.has(n.id)) continue
      seen.add(n.id)
      engines.push(n)
      if (engines.length >= MAX_ENGINES) break
    } catch (err) {
      log(`忽略存档里的非法引擎配置：${err?.message || err}`)
    }
  }
  if (engines.length) s.engines = engines
  s.activeEngine = s.engines.some((e) => e.id === raw.activeEngine) ? raw.activeEngine : s.engines[0].id
  return s
}

function initialModelState() {
  return { state: 'unloaded', engineId: null, engineName: null, error: null, loadedAt: null, loadMs: null }
}

export default {
  name: 'tts',
  apply(ctx, config = {}) {
    const dataDir = config.dataDir || '.data'
    const ttsDir = path.join(dataDir, 'tts')
    const audioDir = path.join(ttsDir, 'audio')
    const tmpDir = path.join(ttsDir, 'tmp')
    const tmpOut = path.join(tmpDir, 'worker-out.wav')
    const settingsFile = path.join(ttsDir, 'settings.json')
    const log = (...args) => console.log('[tts]', ...args)
    fs.mkdirSync(audioDir, { recursive: true })

    let settings = loadSettings(settingsFile, log)
    let disposed = false
    /** cacheKey → fileName（朗读 / 试听复用同一条文本的合成结果） */
    const cache = new Map()
    /** 当前 Python worker */
    let worker = null
    let prewarmPromise = null
    /** 当前已加载进内存的模型：{ engineId, fp } */
    let loaded = null

    const runtime = {
      python: {
        state: 'idle', // idle | starting | ready | error
        interpreter: '',
        version: null,
        genieTts: null,
        onnxruntime: null,
        prewarmMs: null,
        error: null,
        genieDataDir: settings.genieDataDir,
      },
      model: initialModelState(),
    }

    const notify = () => {
      if (disposed) return
      try {
        config.onState?.()
      } catch (err) {
        console.warn('[tts] onState 回调异常（忽略）：', err?.message || err)
      }
    }

    const saveSettings = () => {
      try {
        fs.mkdirSync(ttsDir, { recursive: true })
        fs.writeFileSync(settingsFile, JSON.stringify(settings, null, 2), 'utf8')
      } catch (err) {
        console.error('[tts] 写 settings.json 失败：', err)
      }
    }
    saveSettings() // 启动时把旧存档（含 url / format 等旧字段）规整写回

    let chain = Promise.resolve()
    const serialize = (task) => {
      const run = chain.then(task, task)
      chain = run.then(
        () => {},
        () => {},
      )
      return run
    }

    const activeEngine = () => settings.engines.find((e) => e.id === settings.activeEngine) || settings.engines[0]

    // ── 音频文件管理 ─────────────────────────────────────────────
    const listAudio = () => {
      let names = []
      try {
        names = fs.readdirSync(audioDir)
      } catch {
        return []
      }
      const out = []
      for (const file of names) {
        if (!AUDIO_FILE_RE.test(file)) continue
        try {
          const st = fs.statSync(path.join(audioDir, file))
          out.push({ file, bytes: st.size, mtimeMs: st.mtimeMs })
        } catch {}
      }
      return out
    }
    const dropCacheValue = (file) => {
      for (const [k, v] of cache) if (v === file) cache.delete(k)
    }
    const prune = () => {
      const files = listAudio()
      if (files.length <= MAX_AUDIO_FILES) return 0
      files.sort((a, b) => a.mtimeMs - b.mtimeMs)
      let removed = 0
      for (const f of files.slice(0, files.length - MAX_AUDIO_FILES)) {
        try {
          fs.unlinkSync(path.join(audioDir, f.file))
          dropCacheValue(f.file)
          removed++
        } catch {}
      }
      return removed
    }

    // ── Python worker 生命周期（预热 / 退出）──────────────────────
    function ensureWorker() {
      if (worker && worker.state === 'ready') return Promise.resolve(worker)
      if (prewarmPromise) return prewarmPromise
      prewarmPromise = (async () => {
        if (disposed) throw new Error('tts 插件已卸载')
        if (worker) {
          try {
            worker.kill()
          } catch {}
          worker = null
        }
        runtime.python = { ...runtime.python, state: 'starting', error: null, genieDataDir: settings.genieDataDir }
        notify()
        try {
          const overrideWorker = process.env.Y30_TTS_WORKER
          let exe = ''
          let scriptPath = ''
          if (overrideWorker) {
            // 测试 / 高级覆盖：用任意可执行文件跑同协议 worker（如 scripts/fake-genie-worker.cjs + node）
            exe = process.env.Y30_TTS_PYTHON || process.execPath
            scriptPath = overrideWorker
          } else {
            scriptPath = fileURLToPath(new URL('./genie_worker.py', import.meta.url))
            if (!fs.existsSync(settings.genieDataDir)) {
              throw new Error(`GenieData 目录不存在：${settings.genieDataDir}（在 .data/tts/settings.json 改 genieDataDir，或确认 Y10 的 genie-data 还在）`)
            }
            const found = await discoverPython({ saved: settings.pythonExe, genieDataDir: settings.genieDataDir, log })
            if (!found) {
              throw new Error('找不到装了 genie_tts + onnxruntime 的 Python 解释器（可设环境变量 Y30_GENIE_PYTHON，或在 .data/tts/settings.json 填 pythonExe）')
            }
            exe = found.exe
            if (exe !== settings.pythonExe) {
              settings.pythonExe = exe
              saveSettings()
            }
          }
          runtime.python = { ...runtime.python, interpreter: exe }
          notify()

          const w = new GenieWorker({
            pythonExe: exe,
            scriptPath,
            genieDataDir: settings.genieDataDir,
            log: (msg) => log(msg),
            onExit: (evt) => {
              if (disposed || worker !== w) return
              worker = null
              runtime.python = {
                ...runtime.python,
                state: 'error',
                interpreter: exe,
                error: `Python 进程已退出（code=${evt?.code ?? '?'}）`,
              }
              if (runtime.model.state !== 'unloaded') {
                loaded = null
                runtime.model = initialModelState()
              }
              notify()
            },
          })
          worker = w
          const ready = await w.start()
          if (worker !== w) throw new Error('Python worker 已被替换')
          runtime.python = {
            state: 'ready',
            interpreter: exe,
            version: ready.python ?? null,
            genieTts: ready.genieTts ?? null,
            onnxruntime: ready.onnxruntime ?? null,
            prewarmMs: ready.prewarmMs ?? null,
            error: null,
            genieDataDir: settings.genieDataDir,
          }
          notify()
          log(
            `Python 预热完成（${ready.prewarmMs ?? '?'}ms）：Python ${ready.python ?? '?'} · genie_tts ${ready.genieTts ?? '?'} · onnxruntime ${ready.onnxruntime ?? '?'}；解释器 ${exe}`,
          )
          return w
        } catch (err) {
          if (worker) {
            try {
              worker.kill()
            } catch {}
            worker = null
          }
          runtime.python = { ...runtime.python, state: 'error', error: String(err?.message || err) }
          notify()
          log(`Python 预热失败：${runtime.python.error}`)
          throw err
        }
      })().finally(() => {
        prewarmPromise = null
      })
      return prewarmPromise
    }

    // ── 视图 ───────────────────────────────────────────────────
    const view = () => {
      const files = listAudio()
      const active = activeEngine()
      return {
        enabled: !!settings.enabled,
        voiceProb: settings.voiceProb,
        autoPlay: !!settings.autoPlay,
        playbackRate: settings.playbackRate,
        activeEngine: settings.activeEngine,
        engines: settings.engines.map((e) => ({ ...e, active: e.id === settings.activeEngine })),
        stats: { files: files.length, bytes: files.reduce((n, f) => n + f.bytes, 0) },
        python: { ...runtime.python },
        model: {
          ...runtime.model,
          busy: runtime.model.state === 'starting' || runtime.model.state === 'stopping',
        },
        defaults: {
          preview: '你好，我是 Y30 的语音助手。',
          loadedMatches: loaded ? loaded.engineId === active.id && loaded.fp === engineFingerprint(active) : false,
        },
        languages: [...ENGINE_LANGUAGES],
      }
    }

    const metaOfFile = (file, engine, text, base) => {
      const buf = fs.readFileSync(path.join(audioDir, file))
      const info = analyzeAudio(buf, {}, 'auto')
      return {
        audio: file,
        spoken: text,
        container: info.container,
        mime: info.mime,
        sampleRate: info.sampleRate,
        channels: info.channels,
        bitsPerSample: info.bitsPerSample,
        durationMs: info.durationMs,
        bytes: buf.length,
        engineId: engine.id,
        engine: engine.name,
        ...base,
      }
    }

    async function synthesize(engine, fp, text, { cache: useCache = false } = {}) {
      return serialize(async () => {
        const t0 = Date.now()
        const key = crypto.createHash('sha1').update([fp, text].join('\u0000')).digest('hex').slice(0, 16)
        if (useCache) {
          const hit = cache.get(key)
          if (hit && fs.existsSync(path.join(audioDir, hit))) {
            return metaOfFile(hit, engine, text, { latencyMs: 0, cached: true })
          }
        }
        const w = worker
        if (!w || w.state !== 'ready') throw new Error('Python 进程未就绪：请重新「启动TTS」')
        fs.mkdirSync(tmpDir, { recursive: true })
        const res = await w.request('tts', { text, out: tmpOut }, { timeoutMs: TTS_TIMEOUT_MS })
        const raw = fs.readFileSync(tmpOut)
        const info = analyzeAudio(raw, {}, 'auto')
        const fileName = useCache ? `tts_c_${key}.${info.ext}` : `tts_${Date.now()}_${crypto.randomBytes(2).toString('hex')}.${info.ext}`
        fs.writeFileSync(path.join(audioDir, fileName), info.buffer)
        if (useCache) cache.set(key, fileName)
        prune()
        const latencyMs = Date.now() - t0
        const brief = text.length > 24 ? `${text.slice(0, 24)}…` : text
        log(
          `合成「${brief}」→ ${engine.name} · ${info.container.toUpperCase()} · ${info.sampleRate ?? '?'}Hz/${info.channels ?? '?'}ch/${info.bitsPerSample ?? '?'}bit · ` +
            `${info.durationMs ?? '?'}ms · ${(info.bytes / 1024).toFixed(0)}KB · ${latencyMs}ms（worker ${res?.ms ?? '?'}ms）`,
        )
        return {
          audio: fileName,
          spoken: text,
          container: info.container,
          mime: info.mime,
          sampleRate: info.sampleRate,
          channels: info.channels,
          bitsPerSample: info.bitsPerSample,
          durationMs: info.durationMs,
          bytes: info.bytes,
          latencyMs,
          engineId: engine.id,
          engine: engine.name,
          cached: false,
          via: 'python',
        }
      })
    }

    const promptText = (key, fallback, vars = {}) => {
      const prompts = ctx.get('prompts')
      let text = ''
      try {
        text = prompts?.render ? prompts.render(key, vars) : ''
      } catch {}
      return text && String(text).trim() ? text : fillVars(fallback, vars)
    }

    const svc = {
      /** 总闸状态（agent-loop 等软依赖直接读）；完整视图走 view()。 */
      get enabled() {
        return !!settings.enabled
      },
      view,

      updateSettings(patch = {}) {
        if ('enabled' in patch) settings.enabled = !!patch.enabled
        if ('autoPlay' in patch) settings.autoPlay = !!patch.autoPlay
        if ('voiceProb' in patch) {
          const n = Number(patch.voiceProb)
          if (!Number.isFinite(n) || n < 0 || n > 1) throw new Error('语音概率需在 0–1 之间')
          settings.voiceProb = Math.round(n * 100) / 100
        }
        if ('playbackRate' in patch) {
          const n = Number(patch.playbackRate)
          if (!Number.isFinite(n) || n < 0.5 || n > 2) throw new Error('播放语速需在 0.5–2 之间')
          settings.playbackRate = Math.round(n * 20) / 20
        }
        saveSettings()
        log(`设置更新 → 启用=${settings.enabled} 概率=${settings.voiceProb} 自动播放=${settings.autoPlay} 播放语速=${settings.playbackRate}`)
        return view()
      },

      upsertEngine(raw = {}) {
        const engine = normalizeEngine(raw)
        const idx = settings.engines.findIndex((e) => e.id === engine.id)
        if (idx < 0 && settings.engines.length >= MAX_ENGINES) throw new Error(`最多保存 ${MAX_ENGINES} 个语音引擎`)
        if (idx >= 0) settings.engines[idx] = engine
        else settings.engines.push(engine)
        saveSettings()
        const mismatch = loaded && loaded.engineId === engine.id && loaded.fp !== engineFingerprint(engine)
        log(`保存引擎 ${engine.id}（${engine.name}）→ ${engine.character} / ${engine.language} · 模型目录 ${engine.modelDir}${mismatch ? '；与内存里已加载的模型不一致，需关闭并重启 TTS' : ''}`)
        return view()
      },

      removeEngine(id) {
        const key = String(id ?? '')
        if (!settings.engines.some((e) => e.id === key)) throw new Error(`未知引擎：${key}`)
        if (settings.engines.length <= 1) throw new Error('至少保留一个语音引擎')
        settings.engines = settings.engines.filter((e) => e.id !== key)
        if (settings.activeEngine === key) settings.activeEngine = settings.engines[0].id
        saveSettings()
        log(`删除引擎 ${key}，当前引擎 ${settings.activeEngine}`)
        return view()
      },

      setActiveEngine(id) {
        const key = String(id ?? '')
        if (!settings.engines.some((e) => e.id === key)) throw new Error(`未知引擎：${key}`)
        settings.activeEngine = key
        saveSettings()
        log(`切换当前引擎 → ${key}`)
        return view()
      },

      // ── 「启动TTS」/「关闭TTS」：过渡中一律忽略输入 ─────────────────
      async startModel() {
        const cur = runtime.model.state
        if (cur === 'starting' || cur === 'stopping') {
          log(`过渡中（${cur === 'starting' ? '启动中' : '关闭中'}），忽略本次「启动TTS」`)
          return view()
        }
        const engine = activeEngine()
        const fp = engineFingerprint(engine)
        if (cur === 'loaded' && loaded && loaded.engineId === engine.id && loaded.fp === fp) {
          log(`模型已加载（${engine.name}），无需重复启动`)
          return view()
        }
        runtime.model = { state: 'starting', engineId: engine.id, engineName: engine.name, error: null, loadedAt: null, loadMs: null }
        notify()
        log(`启动TTS → 加载模型「${engine.name}」（${engine.character} / ${engine.language}）…`)
        try {
          const w = await ensureWorker()
          const t0 = Date.now()
          const res = await w.request(
            'load',
            {
              engine: {
                character: engine.character,
                language: engine.language,
                modelDir: engine.modelDir,
                refAudioPath: engine.refAudioPath,
                refAudioText: engine.refAudioText,
              },
            },
            { timeoutMs: LOAD_TIMEOUT_MS },
          )
          loaded = { engineId: engine.id, fp }
          runtime.model = {
            state: 'loaded',
            engineId: engine.id,
            engineName: engine.name,
            error: null,
            loadedAt: Date.now(),
            loadMs: Number.isFinite(Number(res?.ms)) ? Number(res.ms) : Date.now() - t0,
          }
          log(`启动TTS 完成：「${engine.name}」已载入内存（${runtime.model.loadMs}ms）；首次合成会先提取参考音频特征`)
        } catch (err) {
          loaded = null
          runtime.model = {
            state: 'error',
            engineId: engine.id,
            engineName: engine.name,
            error: String(err?.message || err),
            loadedAt: null,
            loadMs: null,
          }
          log(`启动TTS 失败：${runtime.model.error}`)
        }
        notify()
        return view()
      },

      async stopModel() {
        const cur = runtime.model.state
        if (cur === 'starting' || cur === 'stopping') {
          log(`过渡中（${cur === 'starting' ? '启动中' : '关闭中'}），忽略本次「关闭TTS」`)
          return view()
        }
        if (cur === 'unloaded' && !loaded) {
          log('TTS 模型未启动，无需关闭')
          return view()
        }
        runtime.model = { ...runtime.model, state: 'stopping', error: null }
        notify()
        log('关闭TTS → 卸载内存中的语音模型…')
        try {
          if (worker && worker.state === 'ready') {
            const res = await worker.request('unload', {}, { timeoutMs: UNLOAD_TIMEOUT_MS })
            loaded = null
            runtime.model = initialModelState()
            log(`关闭TTS 完成：已卸载模型（worker ${res?.ms ?? '?'}ms）`)
          } else {
            loaded = null
            runtime.model = initialModelState()
            log('关闭TTS：Python 未运行，仅重置状态')
          }
        } catch (err) {
          loaded = null
          runtime.model = { ...runtime.model, state: 'error', error: String(err?.message || err) }
          log(`关闭TTS 失败：${runtime.model.error}`)
        }
        notify()
        return view()
      },

      /** 朗读按钮 / 试听 / 对话语音：要求模型已加载且与当前配置一致；同文本 + 同配置命中缓存。 */
      async speak(text, opts = {}) {
        const clean = String(text ?? '')
          .replace(/\s+/g, ' ')
          .trim()
        if (!clean) throw new Error('朗读文本为空')
        if (clean.length > 800) throw new Error('朗读文本过长（最多 800 字）')
        if (!settings.enabled) throw new Error('语音总闸已关闭（在「语音」页打开后再朗读）')
        const st = runtime.model.state
        if (st !== 'loaded' || !loaded) {
          if (st === 'starting') throw new Error('TTS 模型启动中，请稍候再试')
          if (st === 'stopping') throw new Error('TTS 模型正在关闭，请稍候')
          if (st === 'error' && runtime.model.error) throw new Error(`TTS 模型未就绪：${runtime.model.error}`)
          throw new Error('TTS 模型尚未启动：请先在「语音」页点「启动TTS」')
        }
        const engine = activeEngine()
        if (loaded.engineId !== engine.id || loaded.fp !== engineFingerprint(engine)) {
          throw new Error('引擎配置或当前引擎已变更：请先「关闭TTS」，再重新「启动TTS」')
        }
        return synthesize(engine, loaded.fp, clean, { cache: opts?.cache !== false })
      },

      audioUrl(name) {
        const file = path.basename(String(name ?? ''))
        if (!AUDIO_FILE_RE.test(file)) throw new Error('非法的音频文件名')
        const full = path.join(audioDir, file)
        if (!fs.existsSync(full)) throw new Error(`音频文件不存在：${file}（可能已被清理）`)
        return `data:${mimeOfFile(file)};base64,${fs.readFileSync(full).toString('base64')}`
      },

      clearAudio() {
        let removed = 0
        let failed = 0
        let firstError = ''
        for (const f of listAudio()) {
          try {
            fs.unlinkSync(path.join(audioDir, f.file))
            removed++
            dropCacheValue(f.file)
          } catch (err) {
            failed++
            firstError = firstError || String(err?.code || err?.message || err)
          }
        }
        cache.clear()
        log(`清空语音文件：成功 ${removed} 个${failed ? `，失败 ${failed} 个（${firstError}）` : ''}`)
        return { removed, failed, error: failed ? firstError : null, stats: view().stats }
      },

      // ── 对话接入（agent-loop 软依赖）─────────────────────────────

      /** 概率闸门：仅总闸开启 + 真实模型模式 + voiceProb>0 时抽签；离线演示不抽（避免假请求/假语音）。 */
      wantsVoice() {
        if (!settings.enabled) return false
        const llm = ctx.get('llm')
        if (!llm || llm.mode !== 'deepseek') return false
        if (!(settings.voiceProb > 0)) return false
        return Math.random() < settings.voiceProb
      },

      voiceHint() {
        if (!settings.enabled) return ''
        return promptText('tts.voice_hint', VOICE_HINT)
      },

      forcedHint() {
        if (!settings.enabled) return ''
        return promptText('tts.forced_voice', FORCED_HINT)
      },

      /** 剥离 <tts>…</tts>：返回干净展示文本 + 需要朗读的内容（多段用「，」连接）。总闸关闭也剥离，标签不上屏。 */
      stripMarkup(replyText) {
        const raw = String(replyText ?? '')
        const parts = []
        TTS_TAG_RE.lastIndex = 0
        let m
        while ((m = TTS_TAG_RE.exec(raw))) {
          const s = m[1].trim()
          if (s) parts.push(s)
        }
        TTS_TAG_RE.lastIndex = 0
        const content = raw
          .replace(TTS_TAG_RE, '')
          .replace(/[ \t]+\n/g, '\n')
          .replace(/\n{3,}/g, '\n\n')
          .trim()
        return { content, spoken: parts.join('，') }
      },

      /** 真实模型下概率闸门命中但回复没有 <tts>：单独要一句口语（失败 / 离线模式返回空串）。 */
      async pickSpokenPhrase({ userText = '', replyText = '' } = {}) {
        const llm = ctx.get('llm')
        if (!llm || llm.mode !== 'deepseek') return ''
        if (!settings.enabled) return ''
        const prompt = promptText('tts.spoken_phrase', SPOKEN_HINT, { user_text: userText, reply_text: replyText })
        if (!String(prompt).trim()) return ''
        try {
          const res = await llm.chat([{ role: 'user', content: prompt }], { tools: [] })
          const cleaned = String(res?.content ?? '')
            .replace(/<tts>[\s\S]*?<\/tts>/gi, '')
            .replace(/^[\s"'“”‘’「」]+|[\s"'“”‘’「」]+$/g, '')
          const line = cleaned
            .split(/\r?\n/)
            .map((x) => x.trim())
            .find(Boolean)
          return line ? line.slice(0, 80) : ''
        } catch (err) {
          console.warn('[tts] 补选口语失败（忽略）：', err?.message || err)
          return ''
        }
      },
    }

    // 插件自带提示词（只读）；prompts 卸载/重挂时随 ctx.inject 自动来去
    ctx.inject(['prompts'], (scoped) => {
      scoped.effect(() => {
        const offs = [
          scoped.prompts.register({
            key: 'tts.voice_hint',
            group: '语音',
            title: '语音消息能力与输出约束',
            note: 'tts 插件自带：告诉模型何时以及如何用 <tts>…</tts> 标记一条语音消息；语法与插件解析正则绑定，只读。',
            text: VOICE_HINT,
            plugin: 'tts',
          }),
          scoped.prompts.register({
            key: 'tts.forced_voice',
            group: '语音',
            title: '本轮强制语音（概率闸门命中）',
            note: 'tts 插件自带：每轮按语音概率抽签命中后，追加到 system 末尾，要求本轮必须带一条 <tts> 语音消息。',
            text: FORCED_HINT,
            plugin: 'tts',
          }),
          scoped.prompts.register({
            key: 'tts.spoken_phrase',
            group: '语音',
            title: '补选口语（闸门命中但没给语音）',
            note: 'tts 插件自带：概率闸门命中但模型回复里没有 <tts> 时，单独再要一句口语；只输出这一句话。',
            text: SPOKEN_HINT,
            vars: ['user_text', 'reply_text'],
            plugin: 'tts',
          }),
        ]
        return () => {
          for (const off of offs.reverse()) {
            try {
              off?.()
            } catch {}
          }
        }
      }, 'tts:prompts')
    })

    ctx.provide('tts', svc)

    // 插件卸载 / 应用退出：停掉 Python（worker 见 shutdown / EOF 会自己卸载模型退出）
    ctx.effect(
      () => () => {
        disposed = true
        try {
          saveSettings()
        } catch {}
        const w = worker
        worker = null
        if (w) {
          try {
            w.close()
          } catch {}
        }
      },
      'tts:dispose',
    )

    // 应用启动即预热：spawn Python → import onnxruntime → import genie_tts（不 load_character）
    ensureWorker().catch(() => {})
  },
}
