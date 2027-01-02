//
//   control.json  { loadDelayMs, unloadDelayMs, ttsDelayMs, failLoad, failUnload, failTts,
const fs = require('node:fs')
const path = require('node:path')
const readline = require('node:readline')

const dir = process.env.YORUPRISM_FAKE_WORKER_DIR || ''
const control = () => {
  if (!dir) return {}
  try {
    return JSON.parse(fs.readFileSync(path.join(dir, 'control.json'), 'utf8')) || {}
  } catch {
    return {}
  }
}
const logCommand = (entry) => {
  if (!dir) return
  try {
    fs.appendFileSync(path.join(dir, 'worker.log'), JSON.stringify(entry) + '\n')
  } catch {}
}
const sendMessage = (message) => {
  process.stdout.write(JSON.stringify(message) + '\n')
}
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms))

function makeSine({ sampleRate = 32000, channels = 1, ms = 600, freq = 440 } = {}) {
  const frames = Math.round((sampleRate * ms) / 1000)
  const buffer = Buffer.alloc(frames * channels * 2)
  for (let frame = 0; frame < frames; frame++) {
    const sample = Math.round(Math.sin((2 * Math.PI * freq * frame) / sampleRate) * 5000)
    for (let channel = 0; channel < channels; channel++)
      buffer.writeInt16LE(sample, (frame * channels + channel) * 2)
  }
  return buffer
}
function writeWav(file, pcm, { sampleRate = 32000, channels = 1 } = {}) {
  const blockAlign = channels * 2
  const header = Buffer.alloc(44)
  header.write('RIFF', 0, 'ascii')
  header.writeUInt32LE(36 + pcm.length, 4)
  header.write('WAVE', 8, 'ascii')
  header.write('fmt ', 12, 'ascii')
  header.writeUInt32LE(16, 16)
  header.writeUInt16LE(1, 20)
  header.writeUInt16LE(channels, 22)
  header.writeUInt32LE(sampleRate, 24)
  header.writeUInt32LE(sampleRate * blockAlign, 28)
  header.writeUInt16LE(blockAlign, 32)
  header.writeUInt16LE(16, 34)
  header.write('data', 36, 'ascii')
  header.writeUInt32LE(pcm.length, 40)
  fs.mkdirSync(path.dirname(file), { recursive: true })
  fs.writeFileSync(file, Buffer.concat([header, pcm]))
}

let loaded = null
const lineReader = readline.createInterface({ input: process.stdin })
lineReader.on('line', async (line) => {
  const rawLine = line.trim()
  if (!rawLine) return
  let request
  try {
    request = JSON.parse(rawLine)
  } catch (error) {
    sendMessage({ event: 'protocol_error', error: String(error?.message || error) })
    return
  }
  const requestId = request.id
  const controlOptions = control()
  try {
    if (request.cmd === 'ping') {
      sendMessage({ id: requestId, ok: true, result: { pong: true, loaded } })
      return
    }
    if (request.cmd === 'shutdown') {
      sendMessage({ id: requestId, ok: true, result: { bye: true } })
      process.exit(0)
    }
    if (request.cmd === 'load') {
      const engine = request.engine || {}
      logCommand({
        cmd: 'load',
        character: engine.character,
        language: engine.language,
        text: engine.refAudioText,
      })
      if (controlOptions.loadDelayMs) await delay(Number(controlOptions.loadDelayMs))
      if (controlOptions.failLoad) throw new Error(String(controlOptions.failLoad))
      loaded = String(engine.character || 'YUKI')
      sendMessage({
        id: requestId,
        ok: true,
        result: {
          character: loaded,
          language: engine.language,
          ms: Number(controlOptions.loadDelayMs) || 0,
        },
      })
      return
    }
    if (request.cmd === 'unload') {
      logCommand({ cmd: 'unload' })
      if (controlOptions.unloadDelayMs) await delay(Number(controlOptions.unloadDelayMs))
      if (controlOptions.failUnload) throw new Error(String(controlOptions.failUnload))
      const previous = loaded
      loaded = null
      sendMessage({
        id: requestId,
        ok: true,
        result: { unloaded: previous, ms: Number(controlOptions.unloadDelayMs) || 0 },
      })
      return
    }
    if (request.cmd === 'tts') {
      logCommand({ cmd: 'tts', text: request.text })
      if (!loaded) throw new Error('TTS 模型未加载：请先「启动TTS」')
      if (controlOptions.ttsDelayMs) await delay(Number(controlOptions.ttsDelayMs))
      if (controlOptions.failTts) throw new Error(String(controlOptions.failTts))
      const sampleRate = Number(controlOptions.sampleRate) || 32000
      const channels = Number(controlOptions.channels) || 1
      const ms = Number(controlOptions.ms) || 600
      writeWav(request.out, makeSine({ sampleRate, channels, ms }), { sampleRate, channels })
      sendMessage({
        id: requestId,
        ok: true,
        result: {
          path: request.out,
          bytes: fs.statSync(request.out).size,
          ms: Number(controlOptions.ttsDelayMs) || 0,
        },
      })
      return
    }
    throw new Error('未知命令：' + request.cmd)
  } catch (error) {
    sendMessage({ id: requestId, ok: false, error: String(error?.message || error) })
  }
})
lineReader.on('close', () => process.exit(0))

sendMessage({
  event: 'ready',
  python: process.version,
  genie_tts: 'fake-worker-1.0',
  onnxruntime: 'fake',
  genieDataDir: process.argv.includes('--genie-data')
    ? process.argv[process.argv.indexOf('--genie-data') + 1]
    : '',
  prewarmMs: 0,
})
