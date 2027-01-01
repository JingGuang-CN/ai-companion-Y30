// 假 Genie Python worker（Node 写，同 JSON 行协议）—— 供 smoke.mjs / ui-smoke 快速、确定性地验证
// tts 插件的 worker 驱动、分段状态机（预热 → 启动TTS → 关闭TTS）、busy 忽略与音频落盘；不加载真模型。
//
// 控制面（可选，环境变量 Y30_FAKE_WORKER_DIR 指向目录）：
//   control.json  { loadDelayMs, unloadDelayMs, ttsDelayMs, failLoad, failUnload, failTts,
//                   sampleRate, channels, ms }   —— 每次命令实时读取，测试可中途改
//   worker.log    每行一条 JSON：{"cmd":"load"|"unload"|"tts", ...}（测试断言调用序列/次数）
const fs = require('node:fs')
const path = require('node:path')
const readline = require('node:readline')

const dir = process.env.Y30_FAKE_WORKER_DIR || ''
const control = () => {
  if (!dir) return {}
  try {
    return JSON.parse(fs.readFileSync(path.join(dir, 'control.json'), 'utf8')) || {}
  } catch {
    return {}
  }
}
const slog = (obj) => {
  if (!dir) return
  try {
    fs.appendFileSync(path.join(dir, 'worker.log'), JSON.stringify(obj) + '\n')
  } catch {}
}
const emit = (obj) => {
  process.stdout.write(JSON.stringify(obj) + '\n')
}
const delay = (ms) => new Promise((r) => setTimeout(r, ms))

function makeSine({ sampleRate = 32000, channels = 1, ms = 600, freq = 440 } = {}) {
  const frames = Math.round((sampleRate * ms) / 1000)
  const buf = Buffer.alloc(frames * channels * 2)
  for (let i = 0; i < frames; i++) {
    const v = Math.round(Math.sin((2 * Math.PI * freq * i) / sampleRate) * 5000)
    for (let c = 0; c < channels; c++) buf.writeInt16LE(v, (i * channels + c) * 2)
  }
  return buf
}
function writeWav(file, pcm, { sampleRate = 32000, channels = 1 } = {}) {
  const blockAlign = channels * 2
  const h = Buffer.alloc(44)
  h.write('RIFF', 0, 'ascii')
  h.writeUInt32LE(36 + pcm.length, 4)
  h.write('WAVE', 8, 'ascii')
  h.write('fmt ', 12, 'ascii')
  h.writeUInt32LE(16, 16)
  h.writeUInt16LE(1, 20)
  h.writeUInt16LE(channels, 22)
  h.writeUInt32LE(sampleRate, 24)
  h.writeUInt32LE(sampleRate * blockAlign, 28)
  h.writeUInt16LE(blockAlign, 32)
  h.writeUInt16LE(16, 34)
  h.write('data', 36, 'ascii')
  h.writeUInt32LE(pcm.length, 40)
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, Buffer.concat([h, pcm]))
}

let loaded = null
const rl = readline.createInterface({ input: process.stdin })
rl.on('line', async (line) => {
  const raw = line.trim()
  if (!raw) return
  let req
  try {
    req = JSON.parse(raw)
  } catch (e) {
    emit({ event: 'protocol_error', error: String(e?.message || e) })
    return
  }
  const id = req.id
  const c = control()
  try {
    if (req.cmd === 'ping') {
      emit({ id, ok: true, result: { pong: true, loaded } })
      return
    }
    if (req.cmd === 'shutdown') {
      emit({ id, ok: true, result: { bye: true } })
      process.exit(0)
    }
    if (req.cmd === 'load') {
      const e = req.engine || {}
      slog({ cmd: 'load', character: e.character, language: e.language, text: e.refAudioText })
      if (c.loadDelayMs) await delay(Number(c.loadDelayMs))
      if (c.failLoad) throw new Error(String(c.failLoad))
      loaded = String(e.character || 'YUKI')
      emit({ id, ok: true, result: { character: loaded, language: e.language, ms: Number(c.loadDelayMs) || 0 } })
      return
    }
    if (req.cmd === 'unload') {
      slog({ cmd: 'unload' })
      if (c.unloadDelayMs) await delay(Number(c.unloadDelayMs))
      if (c.failUnload) throw new Error(String(c.failUnload))
      const prev = loaded
      loaded = null
      emit({ id, ok: true, result: { unloaded: prev, ms: Number(c.unloadDelayMs) || 0 } })
      return
    }
    if (req.cmd === 'tts') {
      slog({ cmd: 'tts', text: req.text })
      if (!loaded) throw new Error('TTS 模型未加载：请先「启动TTS」')
      if (c.ttsDelayMs) await delay(Number(c.ttsDelayMs))
      if (c.failTts) throw new Error(String(c.failTts))
      const sampleRate = Number(c.sampleRate) || 32000
      const channels = Number(c.channels) || 1
      const ms = Number(c.ms) || 600
      writeWav(req.out, makeSine({ sampleRate, channels, ms }), { sampleRate, channels })
      emit({ id, ok: true, result: { path: req.out, bytes: fs.statSync(req.out).size, ms: Number(c.ttsDelayMs) || 0 } })
      return
    }
    throw new Error('未知命令：' + req.cmd)
  } catch (e) {
    emit({ id, ok: false, error: String(e?.message || e) })
  }
})
rl.on('close', () => process.exit(0))

emit({
  event: 'ready',
  python: process.version,
  genie_tts: 'fake-worker-1.0',
  onnxruntime: 'fake',
  genieDataDir: process.argv.includes('--genie-data') ? process.argv[process.argv.indexOf('--genie-data') + 1] : '',
  prewarmMs: 0,
})
