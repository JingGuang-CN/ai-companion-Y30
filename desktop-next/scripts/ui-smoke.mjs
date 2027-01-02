import { spawn } from 'node:child_process'
import { createRequire } from 'node:module'
import zlib from 'node:zlib'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const require = createRequire(import.meta.url)
const root = path.join(path.dirname(fileURLToPath(import.meta.url)), '..')
const electronPath = require('electron')
const screenshotsDir = path.join(root, 'screenshots')
const tempDir = path.join(root, '.tmp')
fs.mkdirSync(screenshotsDir, { recursive: true })
fs.mkdirSync(tempDir, { recursive: true })

const CRC_TABLE = (() => {
  const table = new Int32Array(256)
  for (let byte = 0; byte < 256; byte++) {
    let crc = byte
    for (let bit = 0; bit < 8; bit++) crc = crc & 1 ? 0xedb88320 ^ (crc >>> 1) : crc >>> 1
    table[byte] = crc
  }
  return table
})()
const crc32 = (buffer) => {
  let crc = -1
  for (let index = 0; index < buffer.length; index++)
    crc = CRC_TABLE[(crc ^ buffer[index]) & 0xff] ^ (crc >>> 8)
  return (crc ^ -1) >>> 0
}
const pngChunk = (type, data) => {
  const length = Buffer.alloc(4)
  length.writeUInt32BE(data.length, 0)
  const typeAndData = Buffer.concat([Buffer.from(type, 'ascii'), data])
  const crc = Buffer.alloc(4)
  crc.writeUInt32BE(crc32(typeAndData), 0)
  return Buffer.concat([length, typeAndData, crc])
}
function makeGradientPng(file, width = 1280, height = 720) {
  const topLeft = [253, 232, 215]
  const topRight = [244, 214, 228]
  const bottomLeft = [232, 227, 243]
  const bottomRight = [199, 213, 242]
  const stride = width * 3 + 1
  const pixels = Buffer.alloc(stride * height)
  for (let row = 0; row < height; row++) {
    const rowFraction = row / (height - 1)
    pixels[row * stride] = 0
    for (let column = 0; column < width; column++) {
      const columnFraction = column / (width - 1)
      const pixelOffset = row * stride + 1 + column * 3
      for (let channel = 0; channel < 3; channel++) {
        const top = topLeft[channel] + (topRight[channel] - topLeft[channel]) * columnFraction
        const bottom =
          bottomLeft[channel] + (bottomRight[channel] - bottomLeft[channel]) * columnFraction
        pixels[pixelOffset + channel] = Math.round(top + (bottom - top) * rowFraction)
      }
    }
  }
  const header = Buffer.alloc(13)
  header.writeUInt32BE(width, 0)
  header.writeUInt32BE(height, 4)
  header[8] = 8
  header[9] = 2
  const signature = Buffer.from([137, 80, 78, 71, 13, 10, 26, 10])
  fs.writeFileSync(
    file,
    Buffer.concat([
      signature,
      pngChunk('IHDR', header),
      pngChunk('IDAT', zlib.deflateSync(pixels, { level: 9 })),
      pngChunk('IEND', Buffer.alloc(0)),
    ]),
  )
}
const backgroundPath = path.join(tempDir, 'bg-sample-gradient.png')
makeGradientPng(backgroundPath)

const dataDir = fs.mkdtempSync(path.join(tempDir, 'ui-smoke-data-'))
const fakeWorkerDir = fs.mkdtempSync(path.join(tempDir, 'ui-smoke-fakeworker-'))

const env = {
  ...process.env,
  YORUPRISM_SMOKE_DIR: screenshotsDir,
  YORUPRISM_SMOKE_BG: backgroundPath,
  YORUPRISM_DATA_DIR: dataDir,
  YORUPRISM_SMOKE_PROFILE: path.join(dataDir, 'electron-profile'),
  YORUPRISM_TTS_PYTHON: process.execPath,
  YORUPRISM_TTS_WORKER: path.join(root, 'scripts', 'fake-genie-worker.cjs'),
  YORUPRISM_FAKE_WORKER_DIR: fakeWorkerDir,
  TMP: tempDir,
  TEMP: tempDir,
  TMPDIR: tempDir,
}
delete env.ELECTRON_RUN_AS_NODE
delete env.YORUPRISM_SMOKE_PNG

const exitCode = await new Promise((resolve) => {
  const child = spawn(
    electronPath,
    ['.', '--disable-gpu', '--disable-gpu-compositing', '--no-sandbox', '--in-process-gpu'],
    {
      cwd: root,
      env,
      stdio: 'inherit',
    },
  )
  const timer = setTimeout(() => {
    console.error('[ui-smoke] Electron 超过 150s 未退出，终止')
    try {
      child.kill()
    } catch {}
  }, 150000)
  child.on('error', (error) => {
    clearTimeout(timer)
    console.error('[ui-smoke] spawn error:', error?.message || error)
    resolve(1)
  })
  child.on('exit', (code, signal) => {
    clearTimeout(timer)
    if (signal) console.error('[ui-smoke] Electron 被信号终止:', signal)
    resolve(code ?? 1)
  })
})
process.exit(exitCode)
