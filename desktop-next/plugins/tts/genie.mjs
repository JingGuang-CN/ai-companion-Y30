// 引擎配置校验 + 本机 Python worker 驱动（不再用 HTTP 转接）。
// - 一个常驻 Python 子进程（genie_worker.py）：启动只 import onnxruntime + genie_tts（预热），
//   收到 load 才 load_character + set_reference_audio；收到 unload 卸载内存模型；收到 tts 写 WAV 回传路径。
// - worker 用 stdin/stdout 行式 JSON 协议通信（请求 {id, cmd, ...}，响应 {id, ok, result|error}，事件 {event}）。
import { spawn, execFile } from 'node:child_process'
import readline from 'node:readline'

const ENGINE_ID_RE = /^[a-z0-9][a-z0-9_-]{0,31}$/
export const ENGINE_LANGUAGES = ['Chinese', 'English', 'Japanese']

/** GenieData 目录（含 G2P / chinese-hubert-base / speaker_encoder.onnx）；可用设置或环境变量覆盖。 */
export const defaultGenieDataDir = () =>
  process.env.Y30_GENIE_DATA_DIR || 'D:\\ai-companion-Y10\\app\\src-tauri\\assets\\plugins\\genie-tts\\assets\\genie-data'

export const DEFAULT_YUKI_ENGINE = Object.freeze({
  id: 'yuki',
  name: 'Yuki（本机 Genie-TTS）',
  character: 'YUKI',
  // 本机 genie_tts 2.0.2 只认 Chinese / English / Japanese（旧版才用 Hybrid-Chinese-English）
  language: 'Chinese',
  modelDir: 'D:\\ai-companion-k70\\ai-companion-k70\\src-tauri\\assets\\genie-tts\\yuki',
  refAudioPath: 'D:\\ai-companion-k70\\ai-companion-k70\\src-tauri\\assets\\genie-tts\\reference\\yuki_high.wav',
  refAudioText: '娜塔莎姐姐说，克拉拉也是医生呢，是机器伙伴的医生',
})

export const defaultEngines = () => [{ ...DEFAULT_YUKI_ENGINE }]

/** 校验并规整一份本机引擎配置（保存、加载、UI 提交都走这里）；非法抛可读错误。 */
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

/** 影响内存模型内容的字段指纹：保存配置/切换引擎后与已加载模型比对，不一致就要求重新启动 TTS。 */
export const engineFingerprint = (e) =>
  JSON.stringify([e.id, e.character, e.language, e.modelDir, e.refAudioPath, e.refAudioText])

function genieEnv(genieDataDir) {
  return {
    ...process.env,
    PYTHONUNBUFFERED: '1',
    PYTHONIOENCODING: 'utf-8',
    GENIE_DATA_DIR: genieDataDir,
    HUBERT_MODEL_DIR: `${genieDataDir}\\chinese-hubert-base`,
    SV_MODEL: `${genieDataDir}\\speaker_encoder.onnx`,
    Chinese_G2P_DIR: `${genieDataDir}\\G2P\\ChineseG2P`,
    English_G2P_DIR: `${genieDataDir}\\G2P\\EnglishG2P`,
  }
}

const READY_TIMEOUT_MS = Number(process.env.Y30_TTS_READY_TIMEOUT_MS) || 45000

/** 探测一个解释器是否同时具备 onnxruntime + genie_tts（带资源环境变量，避免 genie_tts 导入时进下载流程）。 */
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

/**
 * 找一个装了 genie_tts + onnxruntime 的 Python：
 * 优先级 saved（设置里存的上次成功的解释器）→ `py -0p` 列出的各版本 → PATH 上的 python / python3。
 */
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

/**
 * 常驻 Python worker 驱动：spawn → 等 ready 事件（预热完成）→ request 一问一答（按 id 配对）。
 */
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

  /** 启动并等待 Python 预热完成（import onnxruntime → import genie_tts，不 load_character）。 */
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
      // 非协议行（极少数库 print / 意外输出）：归到日志，不破坏协议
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

  /** 立即杀掉进程（启动失败 / 释放时用）。 */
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

  /** 优雅关闭：发 shutdown 并关 stdin（worker 见 EOF 会自己退出并卸载模型），超时再强杀。 */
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
