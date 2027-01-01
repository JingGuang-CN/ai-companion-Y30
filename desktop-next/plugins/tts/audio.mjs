// 音频适配（纯函数，无外部依赖）：把不同引擎/不同采样率/不同格式的合成结果统一成「可落盘、可播放」的一份音频。
// - 探测容器：RIFF/WAVE、MP3（ID3 或帧同步）、OGG（OggS / Opus）、FLAC（fLaC），都不像就按裸 PCM 处理
// - 裸 PCM：按引擎配置的 采样率 / 声道 / 位深 补 WAV 头（默认 32000Hz / mono / 16bit，对齐 Genie-TTS /tts 裸流）
// - WAV：迭代 RIFF chunk 解析 fmt / data（不假设固定 44 字节头），任意采样率、单/双声道、8/16/24/32bit、PCM/float
// - MP3：解析首帧头拿采样率/声道，按 CBR 码率估算时长；OGG / FLAC：尽量解析采样率/声道/时长，失败就留空（播放器会自己读）

export const AUDIO_FORMATS = ['auto', 'pcm', 'wav', 'mp3', 'ogg', 'flac']
export const DEFAULT_PCM = Object.freeze({ sampleRate: 32000, channels: 1, bitDepth: 16 })

const MIME = {
  wav: 'audio/wav',
  mp3: 'audio/mpeg',
  ogg: 'audio/ogg',
  flac: 'audio/flac',
}
const EXT = { wav: 'wav', mp3: 'mp3', ogg: 'ogg', flac: 'flac' }

export const mimeOfFile = (name) => {
  const ext = String(name || '').split('.').pop().toLowerCase()
  return MIME[ext] || 'application/octet-stream'
}

/** 把引擎上保存的 PCM 提示规整到合法范围（缺省 = 32k / 1ch / 16bit）。 */
export function normalizePcmHints(hints = {}) {
  const int = (v, lo, hi, dflt) => {
    const n = Number(v)
    return Number.isFinite(n) ? Math.min(hi, Math.max(lo, Math.round(n))) : dflt
  }
  return {
    sampleRate: int(hints.sampleRate, 8000, 192000, DEFAULT_PCM.sampleRate),
    channels: int(hints.channels, 1, 2, DEFAULT_PCM.channels),
    bitDepth: [8, 16, 24, 32].includes(Number(hints.bitDepth)) ? Number(hints.bitDepth) : DEFAULT_PCM.bitDepth,
  }
}

/** 根据响应字节的魔数猜容器；不像任何已知格式返回 null（由调用方决定按裸 PCM 处理）。 */
export function detectContainer(input) {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(input)
  if (buf.length >= 12 && buf.toString('ascii', 0, 4) === 'RIFF' && buf.toString('ascii', 8, 12) === 'WAVE') return 'wav'
  if (buf.length >= 4 && buf.toString('ascii', 0, 4) === 'OggS') return 'ogg'
  if (buf.length >= 4 && buf.toString('ascii', 0, 4) === 'fLaC') return 'flac'
  if (buf.length >= 3 && buf.toString('ascii', 0, 3) === 'ID3') return 'mp3'
  if (buf.length >= 2 && buf[0] === 0xff && (buf[1] & 0xe0) === 0xe0) {
    const layerBits = (buf[1] >> 1) & 3
    const versionBits = (buf[1] >> 3) & 3
    if (layerBits !== 0 && versionBits !== 1) return 'mp3'
  }
  return null
}

/** 迭代 RIFF chunk 解析 WAV；失败返回 null。 */
export function parseWav(input) {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(input)
  if (buf.length < 12 || buf.toString('ascii', 0, 4) !== 'RIFF' || buf.toString('ascii', 8, 12) !== 'WAVE') return null
  let off = 12
  let fmt = null
  let dataOffset = -1
  let dataSize = 0
  while (off + 8 <= buf.length) {
    const id = buf.toString('ascii', off, off + 4)
    const size = buf.readUInt32LE(off + 4)
    const body = off + 8
    if (id === 'fmt ' && size >= 16 && body + 16 <= buf.length) {
      fmt = {
        formatTag: buf.readUInt16LE(body),
        channels: buf.readUInt16LE(body + 2),
        sampleRate: buf.readUInt32LE(body + 4),
        byteRate: buf.readUInt32LE(body + 8),
        blockAlign: buf.readUInt16LE(body + 12),
        bitsPerSample: buf.readUInt16LE(body + 14),
      }
    } else if (id === 'data') {
      dataOffset = body
      dataSize = Math.min(size || buf.length - body, buf.length - body)
      if (fmt) break
    }
    off = body + size + (size % 2)
  }
  if (!fmt || dataOffset < 0 || !fmt.sampleRate) return null
  const blockAlign = fmt.blockAlign || Math.max(1, Math.round((fmt.channels * fmt.bitsPerSample) / 8))
  const frames = blockAlign > 0 ? dataSize / blockAlign : 0
  return {
    ...fmt,
    dataOffset,
    dataSize,
    durationMs: fmt.sampleRate > 0 ? Math.round((frames / fmt.sampleRate) * 1000) : null,
  }
}

const MP3_BITRATE_V1_L3 = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320]
const MP3_BITRATE_V2_L3 = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]
const MP3_RATES = {
  3: [44100, 48000, 32000], // MPEG1
  2: [22050, 24000, 16000], // MPEG2
  0: [11025, 12000, 8000], // MPEG2.5
}

/** 解析 MP3 首帧（跳过 ID3v2）：返回采样率/声道/码率/估算时长；找不到返回 null。 */
export function parseMp3(input) {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(input)
  let start = 0
  if (buf.length >= 10 && buf.toString('ascii', 0, 3) === 'ID3') {
    const size = ((buf[6] & 0x7f) << 21) | ((buf[7] & 0x7f) << 14) | ((buf[8] & 0x7f) << 7) | (buf[9] & 0x7f)
    start = Math.min(buf.length, 10 + size)
  }
  for (let i = start; i + 4 <= Math.min(buf.length, start + 4096); i++) {
    if (buf[i] !== 0xff || (buf[i + 1] & 0xe0) !== 0xe0) continue
    const versionBits = (buf[i + 1] >> 3) & 3
    const layerBits = (buf[i + 1] >> 1) & 3
    if (versionBits === 1 || layerBits === 0) continue
    const bitrateIdx = (buf[i + 2] >> 4) & 0xf
    const rateIdx = (buf[i + 2] >> 2) & 3
    if (bitrateIdx === 0 || bitrateIdx === 15 || rateIdx === 3) continue
    const mpeg1 = versionBits === 3
    const table = mpeg1 ? MP3_BITRATE_V1_L3 : MP3_BITRATE_V2_L3
    const bitrate = table[bitrateIdx] * 1000
    const sampleRate = MP3_RATES[versionBits][rateIdx]
    const channels = ((buf[i + 3] >> 6) & 3) === 3 ? 1 : 2
    const durationMs = bitrate > 0 ? Math.round((((buf.length - start) * 8) / bitrate) * 1000) : null
    return { sampleRate, channels, bitrate, durationMs, bitsPerSample: null }
  }
  return null
}

function parseOgg(input) {
  const buf = input
  const idx = buf.indexOf(Buffer.from('vorbis', 'ascii'))
  if (idx > 0 && idx + 16 <= buf.length) {
    const body = idx + 6 + 4 // "vorbis" + version(4)
    const channels = buf[body]
    const sampleRate = buf.readUInt32LE(body + 1)
    if (channels >= 1 && sampleRate >= 8000 && sampleRate <= 192000) return { channels, sampleRate, durationMs: null, bitsPerSample: null }
  }
  const opus = buf.indexOf(Buffer.from('OpusHead', 'ascii'))
  if (opus > 0 && opus + 19 <= buf.length) {
    return { channels: buf[opus + 9], sampleRate: 48000, durationMs: null, bitsPerSample: null }
  }
  return { channels: null, sampleRate: null, durationMs: null, bitsPerSample: null }
}

function parseFlac(input) {
  const buf = input
  if (buf.length < 8 + 18 || buf.toString('ascii', 0, 4) !== 'fLaC') return null
  // 第一个 metadata block 通常是 STREAMINFO（type 0），从偏移 8 开始
  const b = buf.subarray(8, 26)
  const hi = b.readUInt32BE(10)
  const sampleRate = hi >>> 12
  const channels = ((hi >>> 9) & 0x7) + 1
  const bitsPerSample = ((hi >>> 4) & 0x1f) + 1
  const totalSamples = (hi & 0xf) * 2 ** 32 + b.readUInt32BE(14)
  if (!sampleRate) return null
  return {
    sampleRate,
    channels,
    bitsPerSample,
    durationMs: totalSamples > 0 ? Math.round((totalSamples / sampleRate) * 1000) : null,
  }
}

/** 裸 PCM → 标准 RIFF/WAVE（PCM format 1）字节。 */
export function pcmToWav(input, hints = {}) {
  const pcm = Buffer.isBuffer(input) ? input : Buffer.from(input)
  const { sampleRate, channels, bitDepth } = normalizePcmHints(hints)
  const blockAlign = channels * (bitDepth / 8)
  const dataSize = pcm.length - (pcm.length % blockAlign)
  const header = Buffer.alloc(44)
  header.write('RIFF', 0, 'ascii')
  header.writeUInt32LE(36 + dataSize, 4)
  header.write('WAVE', 8, 'ascii')
  header.write('fmt ', 12, 'ascii')
  header.writeUInt32LE(16, 16)
  header.writeUInt16LE(1, 20)
  header.writeUInt16LE(channels, 22)
  header.writeUInt32LE(sampleRate, 24)
  header.writeUInt32LE(sampleRate * blockAlign, 28)
  header.writeUInt16LE(blockAlign, 32)
  header.writeUInt16LE(bitDepth, 34)
  header.write('data', 36, 'ascii')
  header.writeUInt32LE(dataSize, 40)
  return Buffer.concat([header, pcm.subarray(0, dataSize)])
}

export function pcmDurationMs(byteLength, hints = {}) {
  const { sampleRate, channels, bitDepth } = normalizePcmHints(hints)
  const frames = byteLength / (channels * (bitDepth / 8))
  return Math.round((frames / sampleRate) * 1000)
}

/**
 * 分析并归一化一份合成结果：
 *   analyzeAudio(raw, hints, declared) → { buffer, container, ext, mime, sampleRate, channels, bitsPerSample, durationMs, bytes, source }
 * - declared='auto' 时按魔数识别；识别不到就按裸 PCM（用 hints 补 WAV 头，source='pcm' 且 container 变成 'wav'）
 * - declared 为具体格式时按声明解析（裸 PCM 同样补头）
 * - 200 但返回 JSON 文本（FastAPI 错误体）等非音频内容会抛出带片段的可读错误
 */
export function analyzeAudio(input, hints = {}, declared = 'auto') {
  const buf = Buffer.isBuffer(input) ? input : Buffer.from(input)
  if (!buf.length) throw new Error('语音服务返回了空响应')
  const head = buf.subarray(0, Math.min(96, buf.length)).toString('utf8').trimStart()
  if (head.startsWith('{') || head.startsWith('[')) {
    throw new Error(`语音服务返回的不是音频（${head.replace(/\s+/g, ' ').slice(0, 120)}）`)
  }
  const want = AUDIO_FORMATS.includes(String(declared)) ? String(declared) : 'auto'
  let container = want
  if (want === 'auto') container = detectContainer(buf) || 'pcm'
  else if (container !== 'pcm' && detectContainer(buf) !== container) {
    // 声明与实际不符：WAV 声明最严格；其它格式声明与魔数不一致时仍按声明格式处理（交给播放器）
    if (container === 'wav') throw new Error('响应被声明为 WAV，但字节里没有 RIFF/WAVE 头')
  }

  if (container === 'pcm') {
    const norm = normalizePcmHints(hints)
    const wav = pcmToWav(buf, norm)
    return {
      buffer: wav,
      container: 'wav',
      ext: EXT.wav,
      mime: MIME.wav,
      sampleRate: norm.sampleRate,
      channels: norm.channels,
      bitsPerSample: norm.bitDepth,
      durationMs: pcmDurationMs(wav.length - 44, norm),
      bytes: wav.length,
      source: 'pcm',
    }
  }

  if (container === 'wav') {
    const w = parseWav(buf)
    if (!w) throw new Error('响应是 WAV 但解析 fmt/data 失败')
    return {
      buffer: buf,
      container: 'wav',
      ext: EXT.wav,
      mime: MIME.wav,
      sampleRate: w.sampleRate,
      channels: w.channels,
      bitsPerSample: w.bitsPerSample,
      durationMs: w.durationMs,
      bytes: buf.length,
      source: 'wav',
    }
  }

  if (container === 'mp3') {
    const m = parseMp3(buf) || {}
    return {
      buffer: buf,
      container: 'mp3',
      ext: EXT.mp3,
      mime: MIME.mp3,
      sampleRate: m.sampleRate ?? null,
      channels: m.channels ?? null,
      bitsPerSample: null,
      durationMs: m.durationMs ?? null,
      bytes: buf.length,
      source: 'mp3',
    }
  }

  if (container === 'ogg') {
    const o = parseOgg(buf)
    return {
      buffer: buf,
      container: 'ogg',
      ext: EXT.ogg,
      mime: MIME.ogg,
      sampleRate: o.sampleRate,
      channels: o.channels,
      bitsPerSample: o.bitsPerSample ?? null,
      durationMs: o.durationMs,
      bytes: buf.length,
      source: 'ogg',
    }
  }

  // flac
  const f = parseFlac(buf) || {}
  return {
    buffer: buf,
    container: 'flac',
    ext: EXT.flac,
    mime: MIME.flac,
    sampleRate: f.sampleRate ?? null,
    channels: f.channels ?? null,
    bitsPerSample: f.bitsPerSample ?? null,
    durationMs: f.durationMs ?? null,
    bytes: buf.length,
    source: 'flac',
  }
}
