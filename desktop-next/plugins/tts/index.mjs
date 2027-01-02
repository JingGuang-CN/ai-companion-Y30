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
const LOAD_TIMEOUT_MS = 240000
const UNLOAD_TIMEOUT_MS = 60000
const TTS_TIMEOUT_MS = 240000

const VOICE_HINT = `## 语音消息能力

你具备语音消息能力：当你觉得某句话很适合“开口说”而不是“打字”时，把这句话原样用 <tts>…</tts> 包起来即可（例如：<tts>好呀，我在呢</tts>）。App 会把 <tts> 里的内容合成成一条独立语音气泡发出，展示文本里不会出现这个标签，你也无需解释它本身。
- 一次回复最多一段 <tts>；只包真正要说出口的口语短句（一般不超过 40 字），不要把长段正文、列表或代码包进去。
- 输出约束：不要输出任何思考 / 推理 / 内心独白过程；除 <tts> 外不要用其他标签或标记包裹输出。`
const FORCED_HINT = `【本轮强制】你必须把想说给用户听的那一句话用 <tts> 包起来，作为本轮的语音消息（内容你自选），其余内容照常打字。`
const SPOKEN_HINT = `你在和用户聊天。现在请用一句口语、自然、简短（不超过 40 字）的话回应用户刚才的消息，这句话会作为语音消息发出。只输出这一句话本身，不要引号、不要解释、不要 <tts> 标签。

用户刚才说：{{user_text}}
你刚才的文字回复：{{reply_text}}`

const clamp = (value, minimum, maximum, fallback) => {
  const number = Number(value)
  return Number.isFinite(number) ? Math.min(maximum, Math.max(minimum, number)) : fallback
}
const fillVars = (template, variables = {}) =>
  String(template ?? '').replace(/\{\{\s*([A-Za-z0-9_]+)\s*\}\}/g, (_match, key) =>
    variables[key] === undefined || variables[key] === null ? '' : String(variables[key]),
  )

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

function loadSettings(settingsFile, log) {
  const settings = baseSettings()
  let raw = null
  try {
    raw = JSON.parse(fs.readFileSync(settingsFile, 'utf8'))
  } catch {
    return settings
  }
  if (!raw || typeof raw !== 'object') return settings
  if (typeof raw.enabled === 'boolean') settings.enabled = raw.enabled
  if (typeof raw.autoPlay === 'boolean') settings.autoPlay = raw.autoPlay
  settings.voiceProb = clamp(raw.voiceProb, 0, 1, settings.voiceProb)
  settings.playbackRate = clamp(raw.playbackRate, 0.5, 2, settings.playbackRate)
  if (typeof raw.pythonExe === 'string') settings.pythonExe = raw.pythonExe
  if (typeof raw.genieDataDir === 'string' && raw.genieDataDir.trim())
    settings.genieDataDir = raw.genieDataDir.trim()
  const validEngines = []
  const seenIds = new Set()
  for (const savedEngine of Array.isArray(raw.engines) ? raw.engines : []) {
    try {
      const normalizedEngine = normalizeEngine(savedEngine)
      if (seenIds.has(normalizedEngine.id)) continue
      seenIds.add(normalizedEngine.id)
      validEngines.push(normalizedEngine)
      if (validEngines.length >= MAX_ENGINES) break
    } catch (error) {
      log(`忽略存档里的非法引擎配置：${error?.message || error}`)
    }
  }
  if (validEngines.length) settings.engines = validEngines
  settings.activeEngine = settings.engines.some((engine) => engine.id === raw.activeEngine)
    ? raw.activeEngine
    : settings.engines[0].id
  return settings
}

function initialModelState() {
  return {
    state: 'unloaded',
    engineId: null,
    engineName: null,
    error: null,
    loadedAt: null,
    loadMs: null,
  }
}

export default {
  name: 'tts',
  apply(ctx, config = {}) {
    const dataDir = config.dataDir || '.data'
    const ttsDir = path.join(dataDir, 'tts')
    const audioDir = path.join(ttsDir, 'audio')
    const tmpDir = path.join(ttsDir, 'tmp')
    const tmpOutputPath = path.join(tmpDir, 'worker-out.wav')
    const settingsFile = path.join(ttsDir, 'settings.json')
    const log = (...args) => console.log('[tts]', ...args)
    fs.mkdirSync(audioDir, { recursive: true })

    let settings = loadSettings(settingsFile, log)
    let disposed = false
    const audioCache = new Map()
    let worker = null
    let prewarmPromise = null
    let loadedModel = null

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
      } catch (error) {
        console.warn('[tts] onState 回调异常（忽略）：', error?.message || error)
      }
    }

    const saveSettings = () => {
      try {
        fs.mkdirSync(ttsDir, { recursive: true })
        fs.writeFileSync(settingsFile, JSON.stringify(settings, null, 2), 'utf8')
      } catch (error) {
        console.error('[tts] 写 settings.json 失败：', error)
      }
    }
    saveSettings()

    let chain = Promise.resolve()
    const serialize = (task) => {
      const run = chain.then(task, task)
      chain = run.then(
        () => {},
        () => {},
      )
      return run
    }

    const currentEngine = () =>
      settings.engines.find((engine) => engine.id === settings.activeEngine) || settings.engines[0]

    const listAudio = () => {
      let fileNames = []
      try {
        fileNames = fs.readdirSync(audioDir)
      } catch {
        return []
      }
      const audioFiles = []
      for (const file of fileNames) {
        if (!AUDIO_FILE_RE.test(file)) continue
        try {
          const stats = fs.statSync(path.join(audioDir, file))
          audioFiles.push({ file, bytes: stats.size, mtimeMs: stats.mtimeMs })
        } catch {}
      }
      return audioFiles
    }
    const dropCacheEntries = (file) => {
      for (const [cacheKey, cachedFile] of audioCache)
        if (cachedFile === file) audioCache.delete(cacheKey)
    }
    const prune = () => {
      const audioFiles = listAudio()
      if (audioFiles.length <= MAX_AUDIO_FILES) return 0
      audioFiles.sort((first, second) => first.mtimeMs - second.mtimeMs)
      let removedCount = 0
      for (const file of audioFiles.slice(0, audioFiles.length - MAX_AUDIO_FILES)) {
        try {
          fs.unlinkSync(path.join(audioDir, file.file))
          dropCacheEntries(file.file)
          removedCount++
        } catch {}
      }
      return removedCount
    }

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
        runtime.python = {
          ...runtime.python,
          state: 'starting',
          error: null,
          genieDataDir: settings.genieDataDir,
        }
        notify()
        try {
          const overrideWorkerPath = process.env.YORUPRISM_TTS_WORKER
          let pythonExe = ''
          let scriptPath = ''
          if (overrideWorkerPath) {
            pythonExe = process.env.YORUPRISM_TTS_PYTHON || process.execPath
            scriptPath = overrideWorkerPath
          } else {
            scriptPath = fileURLToPath(new URL('./genie_worker.py', import.meta.url))
            if (!fs.existsSync(settings.genieDataDir)) {
              throw new Error(
                `GenieData 目录不存在：${settings.genieDataDir}（在 .data/tts/settings.json 改 genieDataDir，或确认 Y10 的 genie-data 还在）`,
              )
            }
            const discoveredPython = await discoverPython({
              saved: settings.pythonExe,
              genieDataDir: settings.genieDataDir,
              log,
            })
            if (!discoveredPython) {
              throw new Error(
                '找不到装了 genie_tts + onnxruntime 的 Python 解释器（可设环境变量 YORUPRISM_GENIE_PYTHON，或在 .data/tts/settings.json 填 pythonExe）',
              )
            }
            pythonExe = discoveredPython.exe
            if (pythonExe !== settings.pythonExe) {
              settings.pythonExe = pythonExe
              saveSettings()
            }
          }
          runtime.python = { ...runtime.python, interpreter: pythonExe }
          notify()

          const nextWorker = new GenieWorker({
            pythonExe: pythonExe,
            scriptPath,
            genieDataDir: settings.genieDataDir,
            log: (message) => log(message),
            onExit: (event) => {
              if (disposed || worker !== nextWorker) return
              worker = null
              runtime.python = {
                ...runtime.python,
                state: 'error',
                interpreter: pythonExe,
                error: `Python 进程已退出（code=${event?.code ?? '?'}）`,
              }
              if (runtime.model.state !== 'unloaded') {
                loadedModel = null
                runtime.model = initialModelState()
              }
              notify()
            },
          })
          worker = nextWorker
          const readyInfo = await nextWorker.start()
          if (worker !== nextWorker) throw new Error('Python worker 已被替换')
          runtime.python = {
            state: 'ready',
            interpreter: pythonExe,
            version: readyInfo.python ?? null,
            genieTts: readyInfo.genieTts ?? null,
            onnxruntime: readyInfo.onnxruntime ?? null,
            prewarmMs: readyInfo.prewarmMs ?? null,
            error: null,
            genieDataDir: settings.genieDataDir,
          }
          notify()
          log(
            `Python 预热完成（${readyInfo.prewarmMs ?? '?'}ms）：Python ${readyInfo.python ?? '?'} · genie_tts ${readyInfo.genieTts ?? '?'} · onnxruntime ${readyInfo.onnxruntime ?? '?'}；解释器 ${pythonExe}`,
          )
          return nextWorker
        } catch (error) {
          if (worker) {
            try {
              worker.kill()
            } catch {}
            worker = null
          }
          runtime.python = {
            ...runtime.python,
            state: 'error',
            error: String(error?.message || error),
          }
          notify()
          log(`Python 预热失败：${runtime.python.error}`)
          throw error
        }
      })().finally(() => {
        prewarmPromise = null
      })
      return prewarmPromise
    }

    const view = () => {
      const audioFiles = listAudio()
      const activeEngine = currentEngine()
      return {
        enabled: !!settings.enabled,
        voiceProb: settings.voiceProb,
        autoPlay: !!settings.autoPlay,
        playbackRate: settings.playbackRate,
        activeEngine: settings.activeEngine,
        engines: settings.engines.map((engine) => ({
          ...engine,
          active: engine.id === settings.activeEngine,
        })),
        stats: {
          files: audioFiles.length,
          bytes: audioFiles.reduce((total, file) => total + file.bytes, 0),
        },
        python: { ...runtime.python },
        model: {
          ...runtime.model,
          busy: runtime.model.state === 'starting' || runtime.model.state === 'stopping',
        },
        defaults: {
          preview: '你好，我是 YoruPrism 的语音助手。',
          loadedMatches: loadedModel
            ? loadedModel.engineId === activeEngine.id &&
              loadedModel.fp === engineFingerprint(activeEngine)
            : false,
        },
        languages: [...ENGINE_LANGUAGES],
      }
    }

    const metaOfFile = (file, engine, text, base) => {
      const buffer = fs.readFileSync(path.join(audioDir, file))
      const audioInfo = analyzeAudio(buffer, {}, 'auto')
      return {
        audio: file,
        spoken: text,
        container: audioInfo.container,
        mime: audioInfo.mime,
        sampleRate: audioInfo.sampleRate,
        channels: audioInfo.channels,
        bitsPerSample: audioInfo.bitsPerSample,
        durationMs: audioInfo.durationMs,
        bytes: buffer.length,
        engineId: engine.id,
        engine: engine.name,
        ...base,
      }
    }

    async function synthesize(engine, fingerprint, text, { cache: useCache = false } = {}) {
      return serialize(async () => {
        const startedAt = Date.now()
        const cacheKey = crypto
          .createHash('sha1')
          .update([fingerprint, text].join('\u0000'))
          .digest('hex')
          .slice(0, 16)
        if (useCache) {
          const cachedFile = audioCache.get(cacheKey)
          if (cachedFile && fs.existsSync(path.join(audioDir, cachedFile))) {
            return metaOfFile(cachedFile, engine, text, { latencyMs: 0, cached: true })
          }
        }
        const currentWorker = worker
        if (!currentWorker || currentWorker.state !== 'ready')
          throw new Error('Python 进程未就绪：请重新「启动TTS」')
        fs.mkdirSync(tmpDir, { recursive: true })
        const response = await currentWorker.request(
          'tts',
          { text, out: tmpOutputPath },
          { timeoutMs: TTS_TIMEOUT_MS },
        )
        const rawAudio = fs.readFileSync(tmpOutputPath)
        const audioInfo = analyzeAudio(rawAudio, {}, 'auto')
        const fileName = useCache
          ? `tts_c_${cacheKey}.${audioInfo.ext}`
          : `tts_${Date.now()}_${crypto.randomBytes(2).toString('hex')}.${audioInfo.ext}`
        fs.writeFileSync(path.join(audioDir, fileName), audioInfo.buffer)
        if (useCache) audioCache.set(cacheKey, fileName)
        prune()
        const latencyMs = Date.now() - startedAt
        const brief = text.length > 24 ? `${text.slice(0, 24)}…` : text
        log(
          `合成「${brief}」→ ${engine.name} · ${audioInfo.container.toUpperCase()} · ${audioInfo.sampleRate ?? '?'}Hz/${audioInfo.channels ?? '?'}ch/${audioInfo.bitsPerSample ?? '?'}bit · ` +
            `${audioInfo.durationMs ?? '?'}ms · ${(audioInfo.bytes / 1024).toFixed(0)}KB · ${latencyMs}ms（worker ${response?.ms ?? '?'}ms）`,
        )
        return {
          audio: fileName,
          spoken: text,
          container: audioInfo.container,
          mime: audioInfo.mime,
          sampleRate: audioInfo.sampleRate,
          channels: audioInfo.channels,
          bitsPerSample: audioInfo.bitsPerSample,
          durationMs: audioInfo.durationMs,
          bytes: audioInfo.bytes,
          latencyMs,
          engineId: engine.id,
          engine: engine.name,
          cached: false,
          via: 'python',
        }
      })
    }

    const promptText = (key, fallback, variables = {}) => {
      const promptsService = ctx.get('prompts')
      let text = ''
      try {
        text = promptsService?.render ? promptsService.render(key, variables) : ''
      } catch {}
      return text && String(text).trim() ? text : fillVars(fallback, variables)
    }

    const service = {
      get enabled() {
        return !!settings.enabled
      },
      view,

      updateSettings(patch = {}) {
        if ('enabled' in patch) settings.enabled = !!patch.enabled
        if ('autoPlay' in patch) settings.autoPlay = !!patch.autoPlay
        if ('voiceProb' in patch) {
          const probability = Number(patch.voiceProb)
          if (!Number.isFinite(probability) || probability < 0 || probability > 1)
            throw new Error('语音概率需在 0–1 之间')
          settings.voiceProb = Math.round(probability * 100) / 100
        }
        if ('playbackRate' in patch) {
          const rate = Number(patch.playbackRate)
          if (!Number.isFinite(rate) || rate < 0.5 || rate > 2)
            throw new Error('播放语速需在 0.5–2 之间')
          settings.playbackRate = Math.round(rate * 20) / 20
        }
        saveSettings()
        log(
          `设置更新 → 启用=${settings.enabled} 概率=${settings.voiceProb} 自动播放=${settings.autoPlay} 播放语速=${settings.playbackRate}`,
        )
        return view()
      },

      upsertEngine(rawEngine = {}) {
        const engine = normalizeEngine(rawEngine)
        const existingIndex = settings.engines.findIndex((existing) => existing.id === engine.id)
        if (existingIndex < 0 && settings.engines.length >= MAX_ENGINES)
          throw new Error(`最多保存 ${MAX_ENGINES} 个语音引擎`)
        if (existingIndex >= 0) settings.engines[existingIndex] = engine
        else settings.engines.push(engine)
        saveSettings()
        const mismatch =
          loadedModel &&
          loadedModel.engineId === engine.id &&
          loadedModel.fp !== engineFingerprint(engine)
        log(
          `保存引擎 ${engine.id}（${engine.name}）→ ${engine.character} / ${engine.language} · 模型目录 ${engine.modelDir}${mismatch ? '；与内存里已加载的模型不一致，需关闭并重启 TTS' : ''}`,
        )
        return view()
      },

      removeEngine(id) {
        const engineId = String(id ?? '')
        if (!settings.engines.some((engine) => engine.id === engineId))
          throw new Error(`未知引擎：${engineId}`)
        if (settings.engines.length <= 1) throw new Error('至少保留一个语音引擎')
        settings.engines = settings.engines.filter((engine) => engine.id !== engineId)
        if (settings.activeEngine === engineId) settings.activeEngine = settings.engines[0].id
        saveSettings()
        log(`删除引擎 ${engineId}，当前引擎 ${settings.activeEngine}`)
        return view()
      },

      setActiveEngine(id) {
        const engineId = String(id ?? '')
        if (!settings.engines.some((engine) => engine.id === engineId))
          throw new Error(`未知引擎：${engineId}`)
        settings.activeEngine = engineId
        saveSettings()
        log(`切换当前引擎 → ${engineId}`)
        return view()
      },

      async startModel() {
        const currentState = runtime.model.state
        if (currentState === 'starting' || currentState === 'stopping') {
          log(`过渡中（${currentState === 'starting' ? '启动中' : '关闭中'}），忽略本次「启动TTS」`)
          return view()
        }
        const engine = currentEngine()
        const fingerprint = engineFingerprint(engine)
        if (
          currentState === 'loaded' &&
          loadedModel &&
          loadedModel.engineId === engine.id &&
          loadedModel.fp === fingerprint
        ) {
          log(`模型已加载（${engine.name}），无需重复启动`)
          return view()
        }
        runtime.model = {
          state: 'starting',
          engineId: engine.id,
          engineName: engine.name,
          error: null,
          loadedAt: null,
          loadMs: null,
        }
        notify()
        log(`启动TTS → 加载模型「${engine.name}」（${engine.character} / ${engine.language}）…`)
        try {
          const currentWorker = await ensureWorker()
          const startedAt = Date.now()
          const response = await currentWorker.request(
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
          loadedModel = { engineId: engine.id, fp: fingerprint }
          runtime.model = {
            state: 'loaded',
            engineId: engine.id,
            engineName: engine.name,
            error: null,
            loadedAt: Date.now(),
            loadMs: Number.isFinite(Number(response?.ms))
              ? Number(response.ms)
              : Date.now() - startedAt,
          }
          log(
            `启动TTS 完成：「${engine.name}」已载入内存（${runtime.model.loadMs}ms）；首次合成会先提取参考音频特征`,
          )
        } catch (error) {
          loadedModel = null
          runtime.model = {
            state: 'error',
            engineId: engine.id,
            engineName: engine.name,
            error: String(error?.message || error),
            loadedAt: null,
            loadMs: null,
          }
          log(`启动TTS 失败：${runtime.model.error}`)
        }
        notify()
        return view()
      },

      async stopModel() {
        const currentState = runtime.model.state
        if (currentState === 'starting' || currentState === 'stopping') {
          log(`过渡中（${currentState === 'starting' ? '启动中' : '关闭中'}），忽略本次「关闭TTS」`)
          return view()
        }
        if (currentState === 'unloaded' && !loadedModel) {
          log('TTS 模型未启动，无需关闭')
          return view()
        }
        runtime.model = { ...runtime.model, state: 'stopping', error: null }
        notify()
        log('关闭TTS → 卸载内存中的语音模型…')
        try {
          if (worker && worker.state === 'ready') {
            const response = await worker.request('unload', {}, { timeoutMs: UNLOAD_TIMEOUT_MS })
            loadedModel = null
            runtime.model = initialModelState()
            log(`关闭TTS 完成：已卸载模型（worker ${response?.ms ?? '?'}ms）`)
          } else {
            loadedModel = null
            runtime.model = initialModelState()
            log('关闭TTS：Python 未运行，仅重置状态')
          }
        } catch (error) {
          loadedModel = null
          runtime.model = {
            ...runtime.model,
            state: 'error',
            error: String(error?.message || error),
          }
          log(`关闭TTS 失败：${runtime.model.error}`)
        }
        notify()
        return view()
      },

      async speak(text, options = {}) {
        const cleaned = String(text ?? '')
          .replace(/\s+/g, ' ')
          .trim()
        if (!cleaned) throw new Error('朗读文本为空')
        if (cleaned.length > 800) throw new Error('朗读文本过长（最多 800 字）')
        if (!settings.enabled) throw new Error('语音总闸已关闭（在「语音」页打开后再朗读）')
        const modelState = runtime.model.state
        if (modelState !== 'loaded' || !loadedModel) {
          if (modelState === 'starting') throw new Error('TTS 模型启动中，请稍候再试')
          if (modelState === 'stopping') throw new Error('TTS 模型正在关闭，请稍候')
          if (modelState === 'error' && runtime.model.error)
            throw new Error(`TTS 模型未就绪：${runtime.model.error}`)
          throw new Error('TTS 模型尚未启动：请先在「语音」页点「启动TTS」')
        }
        const engine = currentEngine()
        if (loadedModel.engineId !== engine.id || loadedModel.fp !== engineFingerprint(engine)) {
          throw new Error('引擎配置或当前引擎已变更：请先「关闭TTS」，再重新「启动TTS」')
        }
        return synthesize(engine, loadedModel.fp, cleaned, {
          cache: options?.cache !== false,
        })
      },

      audioUrl(name) {
        const fileName = path.basename(String(name ?? ''))
        if (!AUDIO_FILE_RE.test(fileName)) throw new Error('非法的音频文件名')
        const fullPath = path.join(audioDir, fileName)
        if (!fs.existsSync(fullPath)) throw new Error(`音频文件不存在：${fileName}（可能已被清理）`)
        return `data:${mimeOfFile(fileName)};base64,${fs.readFileSync(fullPath).toString('base64')}`
      },

      clearAudio() {
        let removedCount = 0
        let failedCount = 0
        let firstError = ''
        for (const file of listAudio()) {
          try {
            fs.unlinkSync(path.join(audioDir, file.file))
            removedCount++
            dropCacheEntries(file.file)
          } catch (error) {
            failedCount++
            firstError = firstError || String(error?.code || error?.message || error)
          }
        }
        audioCache.clear()
        log(
          `清空语音文件：成功 ${removedCount} 个${failedCount ? `，失败 ${failedCount} 个（${firstError}）` : ''}`,
        )
        return {
          removed: removedCount,
          failed: failedCount,
          error: failedCount ? firstError : null,
          stats: view().stats,
        }
      },

      wantsVoice() {
        if (!settings.enabled) return false
        const llmService = ctx.get('llm')
        if (!llmService || llmService.mode !== 'deepseek') return false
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

      stripMarkup(replyText) {
        const rawText = String(replyText ?? '')
        const spokenParts = []
        TTS_TAG_RE.lastIndex = 0
        let match
        while ((match = TTS_TAG_RE.exec(rawText))) {
          const segment = match[1].trim()
          if (segment) spokenParts.push(segment)
        }
        TTS_TAG_RE.lastIndex = 0
        const content = rawText
          .replace(TTS_TAG_RE, '')
          .replace(/[ \t]+\n/g, '\n')
          .replace(/\n{3,}/g, '\n\n')
          .trim()
        return { content, spoken: spokenParts.join('，') }
      },

      async pickSpokenPhrase({ userText = '', replyText = '' } = {}) {
        const llmService = ctx.get('llm')
        if (!llmService || llmService.mode !== 'deepseek') return ''
        if (!settings.enabled) return ''
        const prompt = promptText('tts.spoken_phrase', SPOKEN_HINT, {
          user_text: userText,
          reply_text: replyText,
        })
        if (!String(prompt).trim()) return ''
        try {
          const response = await llmService.chat([{ role: 'user', content: prompt }], {
            tools: [],
          })
          const cleaned = String(response?.content ?? '')
            .replace(/<tts>[\s\S]*?<\/tts>/gi, '')
            .replace(/^[\s"'“”‘’「」]+|[\s"'“”‘’「」]+$/g, '')
          const line = cleaned
            .split(/\r?\n/)
            .map((candidate) => candidate.trim())
            .find(Boolean)
          return line ? line.slice(0, 80) : ''
        } catch (error) {
          console.warn('[tts] 补选口语失败（忽略）：', error?.message || error)
          return ''
        }
      },
    }

    ctx.inject(['prompts'], (scoped) => {
      scoped.effect(() => {
        const disposers = [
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
          for (const dispose of disposers.reverse()) {
            try {
              dispose?.()
            } catch {}
          }
        }
      }, 'tts:prompts')
    })

    ctx.provide('tts', service)

    ctx.effect(
      () => () => {
        disposed = true
        try {
          saveSettings()
        } catch {}
        const currentWorker = worker
        worker = null
        if (currentWorker) {
          try {
            currentWorker.close()
          } catch {}
        }
      },
      'tts:dispose',
    )

    ensureWorker().catch(() => {})
  },
}
