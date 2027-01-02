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

export function normalizeEngine(raw = {}) {
  const id = String(raw?.id ?? '').trim().toLowerCase()
  if (!ENGINE_ID_RE.test(id)) throw new Error('引擎 ID 只能用小写字母、数字、- 和 _（1–32 位，字母或数字开头）')

  const name = String(raw?.name ?? '').trim()
  if (!name) throw new Error('引擎名称不能为空')
  if (name.length > 40) throw new Error('引擎名称最多 40 个字符')

  const character = String(raw?.character ?? '').trim() || 'YUKI'
  if (character.length > 64 || /\s/.test(character)) throw new Error('角色名（character_name）不能含空白，最多 64 字符')

  const language = String(raw?.language ?? '').trim() || 'Chinese'
  if (!ENGINE_LANGUAGES.includes(language)) {
    throw new Error(`语言只支持 ${ENGINE_LANGUAGES.join(' / ')}（本机 genie_tts 2.0.2 不接受旧的 Hybrid-Chinese-English）`)
  }

  const modelDir = String(raw?.modelDir ?? '').trim()
  if (!modelDir) throw new Error('模型目录（onnx_model_dir）不能为空')
  const refAudioPath = String(raw?.refAudioPath ?? '').trim()
  if (!refAudioPath) throw new Error('参考音频路径（audio_path）不能为空')
  const refAudioText = String(raw?.refAudioText ?? '').trim()
  if (!refAudioText) throw new Error('参考音频文本（audio_text）不能为空')

  return { id, name, character, language, modelDir, refAudioPath, refAudioText }
}

export const engineFingerprint = (e) =>
  JSON.stringify([e.id, e.character, e.language, e.modelDir, e.refAudioPath, e.refAudioText])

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

export function probePython(exe, env, timeoutMs = 15000) {
  return new Promise((resolve) => {
    let settled = false
    let child = null
    const done = (ok, detail = '') => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      try {
        child?.kill()
      } catch {}
      resolve({ ok, detail })
    }
    const timer = setTimeout(() => done(false, '探测超时'), timeoutMs)
    try {
      child = spawn(exe, ['-c', 'import sys, onnxruntime, genie_tts; print(sys.version.split()[0])'], {
        windowsHide: true,
        env,
        stdio: ['ignore', 'pipe', 'pipe'],
      })
    } catch (err) {
      return done(false, String(err?.message || err))
    }
    let out = ''
    let err = ''
    child.stdout.on('data', (c) => (out += c))
    child.stderr.on('data', (c) => (err += c))
    child.on('error', (e) => done(false, String(e?.message || e)))
    child.on('exit', (code) => done(code === 0, code === 0 ? out.trim() : (err || `exit ${code}`).trim().slice(0, 200)))
  })
}

export async function discoverPython({ saved = '', genieDataDir = defaultGenieDataDir(), log = () => {}, probe = probePython } = {}) {
  const env = genieEnv(genieDataDir)
  const candidates = []
  const push = (p) => {
    p = String(p ?? '')
      .trim()
      .replace(/^"+|"+$/g, '')
    if (p && !candidates.includes(p)) candidates.push(p)
  }
  if (saved) push(saved)
  try {
    const listed = await new Promise((resolve) => {
      try {
        execFile('py', ['-0p'], { windowsHide: true, timeout: 4000 }, (err, stdout) => resolve(err ? '' : String(stdout || '')))
      } catch {
        resolve('')
      }
    })
    for (const line of listed.split(/\r?\n/)) {
      const m = line.match(/[A-Za-z]:\\[^\r\n"]*python\.exe/i)
      if (m) push(m[0])
    }
  } catch {}
  push('python')
  push('python3')

  log(`探测 Python 解释器（候选 ${candidates.length} 个）`)
  for (const exe of candidates) {
    const r = await probe(exe, env)
    if (r.ok) {
      log(`Python 可用：${exe}（Python ${r.detail || '?'}）`)
      return { exe, version: r.detail || '' }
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
    this.seq = 0
    this.pending = new Map()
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
      const finish = (err, info) => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        this.readyPromise = null
        if (err) reject(err)
        else resolve(info)
      }
      const timer = setTimeout(() => {
        const e = new Error(`Python 预热超时（${Math.round(READY_TIMEOUT_MS / 1000)}s）：导入 onnxruntime / genie_tts 未完成`)
        this.state = 'error'
        this.kill()
        finish(e)
      }, READY_TIMEOUT_MS)

      let child
      try {
        child = spawn(this.pythonExe, [this.scriptPath, '--genie-data', this.genieDataDir], {
          windowsHide: true,
          env: genieEnv(this.genieDataDir),
          stdio: ['pipe', 'pipe', 'pipe'],
        })
      } catch (err) {
        this.state = 'error'
        return finish(new Error(`启动 Python 失败（${this.pythonExe}）：${err?.message || err}`))
      }
      this.child = child
      this.readyInfo = null

      let errBuf = ''
      child.stderr.on('data', (chunk) => {
        errBuf += String(chunk)
        let idx
        while ((idx = errBuf.indexOf('\n')) >= 0) {
          const line = errBuf.slice(0, idx).trim()
          errBuf = errBuf.slice(idx + 1)
          if (line) this.log(`[genie-py] ${line.slice(0, 500)}`)
        }
      })

      child.on('error', (err) => {
        if (this.closing) return
        const e = new Error(`启动 Python 失败（${this.pythonExe}）：${err?.message || err}`)
        this.state = 'error'
        if (this.child === child) this.child = null
        this.rejectAll(e)
        this.onExit?.({ code: null, error: String(err?.message || err) })
        finish(e)
      })

      const rl = readline.createInterface({ input: child.stdout })
      rl.on('line', (line) => this._onLine(line, finish))

      child.on('exit', (code, signal) => {
        if (errBuf.trim()) this.log(`[genie-py] ${errBuf.trim().slice(0, 500)}`)
        rl.close()
        if (this.child !== child) return
        this.child = null
        const wasClosing = this.closing
        if (this.state !== 'error') this.state = 'idle'
        const e = new Error(`Python 进程已退出（code=${code ?? '?'}${signal ? `, signal=${signal}` : ''}）`)
        this.rejectAll(e)
        if (!wasClosing) {
          this.log(`Python worker 退出（code=${code ?? '?'}）`)
          this.onExit?.({ code })
          finish(e)
        }
      })
    })
    return this.readyPromise
  }

  _onLine(line, readyFinish) {
    const raw = line.trim()
    if (!raw) return
    let msg
    try {
      msg = JSON.parse(raw)
    } catch {
      this.log(`[genie-py] ${raw.slice(0, 500)}`)
      return
    }
    if (msg.event === 'ready') {
      this.state = 'ready'
      this.readyInfo = {
        python: msg.python,
        genieTts: msg.genie_tts,
        onnxruntime: msg.onnxruntime,
        prewarmMs: msg.prewarmMs,
        genieDataDir: msg.genieDataDir,
      }
      readyFinish?.(null, this.readyInfo)
      return
    }
    if (msg.event === 'boot_error' || msg.event === 'protocol_error') {
      const err = new Error(`${msg.stage ? `[${msg.stage}] ` : ''}${msg.error || 'Python 启动失败'}`)
      this.state = 'error'
      readyFinish?.(err)
      return
    }
    if (msg.id !== undefined && this.pending.has(msg.id)) {
      const p = this.pending.get(msg.id)
      this.pending.delete(msg.id)
      clearTimeout(p.timer)
      if (msg.ok) p.resolve(msg.result || {})
      else p.reject(new Error(msg.error || 'Python 命令失败'))
    }
  }

  request(cmd, args = {}, { timeoutMs = 60000 } = {}) {
    if (this.state !== 'ready' || !this.child?.stdin?.writable) {
      return Promise.reject(new Error('Python 进程未就绪'))
    }
    const id = ++this.seq
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id)
        reject(new Error(`Python 命令 ${cmd} 超时（${Math.round(timeoutMs / 1000)}s）`))
      }, timeoutMs)
      this.pending.set(id, { resolve, reject, timer })
      try {
        this.child.stdin.write(JSON.stringify({ id, cmd, ...args }) + '\n')
      } catch (err) {
        this.pending.delete(id)
        clearTimeout(timer)
        reject(err)
      }
    })
  }

  rejectAll(err) {
    for (const p of this.pending.values()) {
      clearTimeout(p.timer)
      p.reject(err)
    }
    this.pending.clear()
  }

  kill() {
    this.closing = true
    const c = this.child
    this.child = null
    this.state = 'idle'
    this.readyPromise = null
    if (c) {
      try {
        c.kill()
      } catch {}
    }
    this.rejectAll(new Error('Python 进程已关闭'))
  }

  close(graceMs = 600) {
    this.closing = true
    const c = this.child
    if (!c) return
    try {
      c.stdin.write(JSON.stringify({ id: ++this.seq, cmd: 'shutdown' }) + '\n')
      c.stdin.end()
    } catch {}
    const timer = setTimeout(() => {
      try {
        c.kill()
      } catch {}
    }, graceMs)
    timer.unref?.()
    this.rejectAll(new Error('Python 进程正在关闭'))
  }
}
