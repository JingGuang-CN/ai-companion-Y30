import { spawn, execFile } from 'node:child_process'
import readline from 'node:readline'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const ENGINE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/
export const ENGINE_LANGUAGES = ['Chinese', 'English', 'Japanese']

const assetDir = fileURLToPath(new URL('../../models/genie-tts/', import.meta.url))

export const defaultGenieDataDir = () =>
  process.env.YORUPRISM_GENIE_DATA_DIR || path.join(assetDir, 'genie-data')

export const DEFAULT_YUKI_ENGINE = Object.freeze({
  id: 'yuki',
  name: 'Yuki（本机 Genie-TTS）',
  character: 'YUKI',
  language: 'Chinese',
  modelDir: path.join(assetDir, 'yuki'),
  refAudioPath: path.join(assetDir, 'reference', 'yuki_high.wav'),
  refAudioText: '娜塔莎姐姐说，克拉拉也是医生呢，是机器伙伴的医生',
})

export const defaultEngines = () => [{ ...DEFAULT_YUKI_ENGINE }]

export function normalizeEngine(rawEngine = {}) {
  const id = String(rawEngine?.id ?? '')
    .trim()
    .toLowerCase()
  if (!ENGINE_ID_RE.test(id))
    throw new Error('引擎 ID 只能用小写字母、数字、- 和 _（1–32 位，字母或数字开头）')

  const name = String(rawEngine?.name ?? '').trim()
  if (!name) throw new Error('引擎名称不能为空')
  if (name.length > 40) throw new Error('引擎名称最多 40 个字符')

  const character = String(rawEngine?.character ?? '').trim() || 'YUKI'
  if (character.length > 64 || /\s/.test(character))
    throw new Error('角色名（character_name）不能含空白，最多 64 字符')

  const language = String(rawEngine?.language ?? '').trim() || 'Chinese'
  if (!ENGINE_LANGUAGES.includes(language)) {
    throw new Error(
      `语言只支持 ${ENGINE_LANGUAGES.join(' / ')}（本机 genie_tts 2.0.2 不接受旧的 Hybrid-Chinese-English）`,
    )
  }

  const modelDir = String(rawEngine?.modelDir ?? '').trim()
  if (!modelDir) throw new Error('模型目录（onnx_model_dir）不能为空')
  const refAudioPath = String(rawEngine?.refAudioPath ?? '').trim()
  if (!refAudioPath) throw new Error('参考音频路径（audio_path）不能为空')
  const refAudioText = String(rawEngine?.refAudioText ?? '').trim()
  if (!refAudioText) throw new Error('参考音频文本（audio_text）不能为空')

  return { id, name, character, language, modelDir, refAudioPath, refAudioText }
}

export const engineFingerprint = (engine) =>
  JSON.stringify([
    engine.id,
    engine.character,
    engine.language,
    engine.modelDir,
    engine.refAudioPath,
    engine.refAudioText,
  ])

function genieEnv(genieDataDir) {
  return {
    ...process.env,
    PYTHONUNBUFFERED: '1',
    PYTHONIOENCODING: 'utf-8',
    GENIE_DATA_DIR: genieDataDir,
    HUBERT_MODEL_DIR: path.join(genieDataDir, 'chinese-hubert-base'),
    SV_MODEL: path.join(genieDataDir, 'speaker_encoder.onnx'),
    Chinese_G2P_DIR: path.join(genieDataDir, 'G2P', 'ChineseG2P'),
    English_G2P_DIR: path.join(genieDataDir, 'G2P', 'EnglishG2P'),
  }
}

const READY_TIMEOUT_MS = Number(process.env.YORUPRISM_TTS_READY_TIMEOUT_MS) || 45000

export function probePython(pythonExe, environment, timeoutMs = 15000) {
  return new Promise((resolve) => {
    let settled = false
    let child = null
    const finish = (ok, detail = '') => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      try {
        child?.kill()
      } catch {}
      resolve({ ok, detail })
    }
    const timer = setTimeout(() => finish(false, '探测超时'), timeoutMs)
    try {
      child = spawn(
        pythonExe,
        ['-c', 'import sys, onnxruntime, genie_tts; print(sys.version.split()[0])'],
        {
          windowsHide: true,
          env: environment,
          stdio: ['ignore', 'pipe', 'pipe'],
        },
      )
    } catch (error) {
      return finish(false, String(error?.message || error))
    }
    let stdout = ''
    let stderr = ''
    child.stdout.on('data', (chunk) => (stdout += chunk))
    child.stderr.on('data', (chunk) => (stderr += chunk))
    child.on('error', (error) => finish(false, String(error?.message || error)))
    child.on('exit', (code) =>
      finish(
        code === 0,
        code === 0 ? stdout.trim() : (stderr || `exit ${code}`).trim().slice(0, 200),
      ),
    )
  })
}

export async function discoverPython({
  saved = '',
  genieDataDir = defaultGenieDataDir(),
  log = () => {},
  probe = probePython,
} = {}) {
  const environment = genieEnv(genieDataDir)
  const candidates = []
  const addCandidate = (candidate) => {
    const cleaned = String(candidate ?? '')
      .trim()
      .replace(/^"+|"+$/g, '')
    if (cleaned && !candidates.includes(cleaned)) candidates.push(cleaned)
  }
  if (saved) addCandidate(saved)
  try {
    const listedPythons = await new Promise((resolve) => {
      try {
        execFile('py', ['-0p'], { windowsHide: true, timeout: 4000 }, (error, stdout) =>
          resolve(error ? '' : String(stdout || '')),
        )
      } catch {
        resolve('')
      }
    })
    for (const line of listedPythons.split(/\r?\n/)) {
      const match = line.match(/[A-Za-z]:\\[^\r\n"]*python\.exe/i)
      if (match) addCandidate(match[0])
    }
  } catch {}
  addCandidate('python')
  addCandidate('python3')

  log(`探测 Python 解释器（候选 ${candidates.length} 个）`)
  for (const pythonExe of candidates) {
    const result = await probe(pythonExe, environment)
    if (result.ok) {
      log(`Python 可用：${pythonExe}（Python ${result.detail || '?'}）`)
      return { exe: pythonExe, version: result.detail || '' }
    }
  }
  return null
}

export class GenieWorker {
  constructor({ pythonExe, scriptPath, genieDataDir, log = () => {}, onExit = () => {} }) {
    this.pythonExe = pythonExe
    this.scriptPath = scriptPath
    this.genieDataDir = genieDataDir
    this.log = log
    this.onExit = onExit
    this.child = null
    this.state = 'idle' // idle | starting | ready | error
    this.nextRequestId = 0
    this.pendingRequests = new Map()
    this.readyPromise = null
    this.readyInfo = null
    this.closing = false
  }

  start() {
    if (this.state === 'ready') return Promise.resolve(this.readyInfo)
    if (this.readyPromise) return this.readyPromise
    if (this.state === 'error') this.kill()
    this.state = 'starting'
    this.closing = false
    this.readyPromise = new Promise((resolve, reject) => {
      let settled = false
      const finish = (error, info) => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        this.readyPromise = null
        if (error) reject(error)
        else resolve(info)
      }
      const timer = setTimeout(() => {
        const timeoutError = new Error(
          `Python 预热超时（${Math.round(READY_TIMEOUT_MS / 1000)}s）：导入 onnxruntime / genie_tts 未完成`,
        )
        this.state = 'error'
        this.kill()
        finish(timeoutError)
      }, READY_TIMEOUT_MS)

      let child
      try {
        child = spawn(this.pythonExe, [this.scriptPath, '--genie-data', this.genieDataDir], {
          windowsHide: true,
          env: genieEnv(this.genieDataDir),
          stdio: ['pipe', 'pipe', 'pipe'],
        })
      } catch (error) {
        this.state = 'error'
        return finish(
          new Error(`启动 Python 失败（${this.pythonExe}）：${error?.message || error}`),
        )
      }
      this.child = child
      this.readyInfo = null

      let stderrBuffer = ''
      child.stderr.on('data', (chunk) => {
        stderrBuffer += String(chunk)
        let newlineIndex
        while ((newlineIndex = stderrBuffer.indexOf('\n')) >= 0) {
          const line = stderrBuffer.slice(0, newlineIndex).trim()
          stderrBuffer = stderrBuffer.slice(newlineIndex + 1)
          if (line) this.log(`[genie-py] ${line.slice(0, 500)}`)
        }
      })

      child.on('error', (error) => {
        if (this.closing) return
        const startError = new Error(
          `启动 Python 失败（${this.pythonExe}）：${error?.message || error}`,
        )
        this.state = 'error'
        if (this.child === child) this.child = null
        this.rejectAll(startError)
        this.onExit?.({ code: null, error: String(error?.message || error) })
        finish(startError)
      })

      const lineReader = readline.createInterface({ input: child.stdout })
      lineReader.on('line', (line) => this.handleLine(line, finish))

      child.on('exit', (code, signal) => {
        if (stderrBuffer.trim()) this.log(`[genie-py] ${stderrBuffer.trim().slice(0, 500)}`)
        lineReader.close()
        if (this.child !== child) return
        this.child = null
        const wasClosing = this.closing
        if (this.state !== 'error') this.state = 'idle'
        const exitError = new Error(
          `Python 进程已退出（code=${code ?? '?'}${signal ? `, signal=${signal}` : ''}）`,
        )
        this.rejectAll(exitError)
        if (!wasClosing) {
          this.log(`Python worker 退出（code=${code ?? '?'}）`)
          this.onExit?.({ code })
          finish(exitError)
        }
      })
    })
    return this.readyPromise
  }

  handleLine(line, readyFinish) {
    const raw = line.trim()
    if (!raw) return
    let message
    try {
      message = JSON.parse(raw)
    } catch {
      this.log(`[genie-py] ${raw.slice(0, 500)}`)
      return
    }
    if (message.event === 'ready') {
      this.state = 'ready'
      this.readyInfo = {
        python: message.python,
        genieTts: message.genie_tts,
        onnxruntime: message.onnxruntime,
        prewarmMs: message.prewarmMs,
        genieDataDir: message.genieDataDir,
      }
      readyFinish?.(null, this.readyInfo)
      return
    }
    if (message.event === 'boot_error' || message.event === 'protocol_error') {
      const startError = new Error(
        `${message.stage ? `[${message.stage}] ` : ''}${message.error || 'Python 启动失败'}`,
      )
      this.state = 'error'
      readyFinish?.(startError)
      return
    }
    if (message.id !== undefined && this.pendingRequests.has(message.id)) {
      const pendingRequest = this.pendingRequests.get(message.id)
      this.pendingRequests.delete(message.id)
      clearTimeout(pendingRequest.timer)
      if (message.ok) pendingRequest.resolve(message.result || {})
      else pendingRequest.reject(new Error(message.error || 'Python 命令失败'))
    }
  }

  request(command, args = {}, { timeoutMs = 60000 } = {}) {
    if (this.state !== 'ready' || !this.child?.stdin?.writable) {
      return Promise.reject(new Error('Python 进程未就绪'))
    }
    const requestId = ++this.nextRequestId
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pendingRequests.delete(requestId)
        reject(new Error(`Python 命令 ${command} 超时（${Math.round(timeoutMs / 1000)}s）`))
      }, timeoutMs)
      this.pendingRequests.set(requestId, { resolve, reject, timer })
      try {
        this.child.stdin.write(JSON.stringify({ id: requestId, cmd: command, ...args }) + '\n')
      } catch (error) {
        this.pendingRequests.delete(requestId)
        clearTimeout(timer)
        reject(error)
      }
    })
  }

  rejectAll(error) {
    for (const pendingRequest of this.pendingRequests.values()) {
      clearTimeout(pendingRequest.timer)
      pendingRequest.reject(error)
    }
    this.pendingRequests.clear()
  }

  kill() {
    this.closing = true
    const child = this.child
    this.child = null
    this.state = 'idle'
    this.readyPromise = null
    if (child) {
      try {
        child.kill()
      } catch {}
    }
    this.rejectAll(new Error('Python 进程已关闭'))
  }

  close(graceMs = 600) {
    this.closing = true
    const child = this.child
    if (!child) return
    try {
      child.stdin.write(JSON.stringify({ id: ++this.nextRequestId, cmd: 'shutdown' }) + '\n')
      child.stdin.end()
    } catch {}
    const timer = setTimeout(() => {
      try {
        child.kill()
      } catch {}
    }, graceMs)
    timer.unref?.()
    this.rejectAll(new Error('Python 进程正在关闭'))
  }
}
