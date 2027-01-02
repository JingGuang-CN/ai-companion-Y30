    import { spawn } from 'node:child_process'
import { createRequire } from 'node:module'
import zlib from 'node:zlib'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..')
const electronPath = require('electron')
const shots = path.join(root, 'screenshots')
const tmp = path.join(root, '.tmp')
fs.mkdirSync(shots, { recursive: true })
fs.mkdirSync(tmp, { recursive: true })

 const CRC_TABLE = (() => {
  const t = new Int32Array(256)
  for (let n = 0; n < 256; n++) {
    let c = n
    for (let k = 0; k < 8; k++) c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1
    t[n] = c
  }
  return t
})()
const crc32 = (buf) => {
  let c = -1
  for (let i = 0; i < buf.length; i++) c = CRC_TABLE[(c ^ buf[i]) & 0xff] ^ (c >>> 8)
  return (c ^ -1) >>> 0
}
const pngChunk = (type, data) => {
  const len = Buffer.alloc(4)
  len.writeUInt32BE(data.length, 0)
  const td = Buffer.concat([Buffer.from(type, 'ascii'), data])
  const crc = Buffer.alloc(4)
  crc.writeUInt32BE(crc32(td), 0)
  return Buffer.concat([len, td, crc])
}
function makeGradientPng(file, w = 1280, h = 720) {
  const tl = [253, 232, 215]
  const tr = [244, 214, 228]
  const bl = [232, 227, 243]
  const br = [199, 213, 242]
  const stride = w * 3 + 1
  const raw = Buffer.alloc(stride * h)
  for (let y = 0; y < h; y++) {
    const ty = y / (h - 1)
    raw[y * stride] = 0
    for (let x = 0; x < w; x++) {
      const tx = x / (w - 1)
      const i = y * stride + 1 + x * 3
      for (let c = 0; c < 3; c++) {
        const top = tl[c] + (tr[c] - tl[c]) * tx
        const bot = bl[c] + (br[c] - bl[c]) * tx
        raw[i + c] = Math.round(top + (bot - top) * ty)
      }
    }
  }
  const ihdr = Buffer.alloc(13)
  ihdr.writeUInt32BE(w, 0)
  ihdr.writeUInt32BE(h, 4)
  ihdr[8] = 8
  ihdr[9] = 2
  const sig = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])
  fs.writeFileSync(
    file,
    Buffer.concat([sig, pngChunk('IHDR', ihdr), pngChunk('IDAT', zlib.deflateSync(raw, { level: 9 })), pngChunk('IEND', Buffer.alloc(0))]),
  )
}
const bgPath = path.join(tmp, 'bg-sample-gradient.png')
makeGradientPng(bgPath)

 const dataDir = fs.mkdtempSync(path.join(tmp, 'ui-smoke-data-'))
const fakeWorkerDir = fs.mkdtempSync(path.join(tmp, 'ui-smoke-fakeworker-'))

const env = {
  ...process.env,
  YORUPRISM_SMOKE_DIR: shots,
  YORUPRISM_SMOKE_BG: bgPath,
  YORUPRISM_DATA_DIR: dataDir,
  YORUPRISM_SMOKE_PROFILE: path.join(dataDir, 'electron-profile'),
   YORUPRISM_TTS_PYTHON: process.execPath,
  YORUPRISM_TTS_WORKER: path.join(root, 'scripts', 'fake-genie-worker.cjs'),
  YORUPRISM_FAKE_WORKER_DIR: fakeWorkerDir,
  TMP: tmp,
  TEMP: tmp,
  TMPDIR: tmp,
}
delete env.ELECTRON_RUN_AS_NODE
delete env.YORUPRISM_SMOKE_PNG

 const code = await new Promise((resolve) => {
  const child = spawn(electronPath, ['.', '--disable-gpu', '--disable-gpu-compositing', '--no-sandbox', '--in-process-gpu'], {
    cwd: root,
    env,
    stdio: 'inherit',
  })
  const timer = setTimeout(() => {
    console.error('[ui-smoke] Electron 超过 150s 未退出，终止')
    try {
      child.kill()
    } catch {}
  }, 150000)
  child.on('error', (err) => {
    clearTimeout(timer)
    console.error('[ui-smoke] spawn error:', err?.message || err)
    resolve(1)
  })
  child.on('exit', (exitCode, signal) => {
    clearTimeout(timer)
    if (signal) console.error('[ui-smoke] Electron 被信号终止:', signal)
    resolve(exitCode ?? 1)
  })
})
process.exit(code)
