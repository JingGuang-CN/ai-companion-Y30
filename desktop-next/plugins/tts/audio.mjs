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
  const extension = String(name || '')
    .split('.')
    .pop()
    .toLowerCase()
  return MIME[extension] || 'application/octet-stream'
}

export function normalizePcmHints(hints = {}) {
  const clampInt = (value, minimum, maximum, fallback) => {
    const number = Number(value)
    return Number.isFinite(number)
      ? Math.min(maximum, Math.max(minimum, Math.round(number)))
      : fallback
  }
  return {
    sampleRate: clampInt(hints.sampleRate, 8000, 192000, DEFAULT_PCM.sampleRate),
    channels: clampInt(hints.channels, 1, 2, DEFAULT_PCM.channels),
    bitDepth: [8, 16, 24, 32].includes(Number(hints.bitDepth))
      ? Number(hints.bitDepth)
      : DEFAULT_PCM.bitDepth,
  }
}

export function detectContainer(input) {
  const buffer = Buffer.isBuffer(input) ? input : Buffer.from(input)
  if (
    buffer.length >= 12 &&
    buffer.toString('ascii', 0, 4) === 'RIFF' &&
    buffer.toString('ascii', 8, 12) === 'WAVE'
  )
    return 'wav'
  if (buffer.length >= 4 && buffer.toString('ascii', 0, 4) === 'OggS') return 'ogg'
  if (buffer.length >= 4 && buffer.toString('ascii', 0, 4) === 'fLaC') return 'flac'
  if (buffer.length >= 3 && buffer.toString('ascii', 0, 3) === 'ID3') return 'mp3'
  if (buffer.length >= 2 && buffer[0] === 0xff && (buffer[1] & 0xe0) === 0xe0) {
    const layerBits = (buffer[1] >> 1) & 3
    const versionBits = (buffer[1] >> 3) & 3
    if (layerBits !== 0 && versionBits !== 1) return 'mp3'
  }
  return null
}

export function parseWav(input) {
  const buffer = Buffer.isBuffer(input) ? input : Buffer.from(input)
  if (
    buffer.length < 12 ||
    buffer.toString('ascii', 0, 4) !== 'RIFF' ||
    buffer.toString('ascii', 8, 12) !== 'WAVE'
  )
    return null
  let offset = 12
  let format = null
  let dataOffset = -1
  let dataSize = 0
  while (offset + 8 <= buffer.length) {
    const chunkId = buffer.toString('ascii', offset, offset + 4)
    const chunkSize = buffer.readUInt32LE(offset + 4)
    const bodyOffset = offset + 8
    if (chunkId === 'fmt ' && chunkSize >= 16 && bodyOffset + 16 <= buffer.length) {
      format = {
        formatTag: buffer.readUInt16LE(bodyOffset),
        channels: buffer.readUInt16LE(bodyOffset + 2),
        sampleRate: buffer.readUInt32LE(bodyOffset + 4),
        byteRate: buffer.readUInt32LE(bodyOffset + 8),
        blockAlign: buffer.readUInt16LE(bodyOffset + 12),
        bitsPerSample: buffer.readUInt16LE(bodyOffset + 14),
      }
    } else if (chunkId === 'data') {
      dataOffset = bodyOffset
      dataSize = Math.min(chunkSize || buffer.length - bodyOffset, buffer.length - bodyOffset)
      if (format) break
    }
    offset = bodyOffset + chunkSize + (chunkSize % 2)
  }
  if (!format || dataOffset < 0 || !format.sampleRate) return null
  const blockAlign =
    format.blockAlign || Math.max(1, Math.round((format.channels * format.bitsPerSample) / 8))
  const frames = blockAlign > 0 ? dataSize / blockAlign : 0
  return {
    ...format,
    dataOffset,
    dataSize,
    durationMs: format.sampleRate > 0 ? Math.round((frames / format.sampleRate) * 1000) : null,
  }
}

const MP3_BITRATE_V1_L3 = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320]
const MP3_BITRATE_V2_L3 = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160]
const MP3_RATES = {
  3: [44100, 48000, 32000], // MPEG1
  2: [22050, 24000, 16000], // MPEG2
  0: [11025, 12000, 8000], // MPEG2.5
}

export function parseMp3(input) {
  const buffer = Buffer.isBuffer(input) ? input : Buffer.from(input)
  let audioStart = 0
  if (buffer.length >= 10 && buffer.toString('ascii', 0, 3) === 'ID3') {
    const tagSize =
      ((buffer[6] & 0x7f) << 21) |
      ((buffer[7] & 0x7f) << 14) |
      ((buffer[8] & 0x7f) << 7) |
      (buffer[9] & 0x7f)
    audioStart = Math.min(buffer.length, 10 + tagSize)
  }
  for (let index = audioStart; index + 4 <= Math.min(buffer.length, audioStart + 4096); index++) {
    if (buffer[index] !== 0xff || (buffer[index + 1] & 0xe0) !== 0xe0) continue
    const versionBits = (buffer[index + 1] >> 3) & 3
    const layerBits = (buffer[index + 1] >> 1) & 3
    if (versionBits === 1 || layerBits === 0) continue
    const bitrateIndex = (buffer[index + 2] >> 4) & 0xf
    const sampleRateIndex = (buffer[index + 2] >> 2) & 3
    if (bitrateIndex === 0 || bitrateIndex === 15 || sampleRateIndex === 3) continue
    const isMpeg1 = versionBits === 3
    const bitrateTable = isMpeg1 ? MP3_BITRATE_V1_L3 : MP3_BITRATE_V2_L3
    const bitrate = bitrateTable[bitrateIndex] * 1000
    const sampleRate = MP3_RATES[versionBits][sampleRateIndex]
    const channels = ((buffer[index + 3] >> 6) & 3) === 3 ? 1 : 2
    const durationMs =
      bitrate > 0 ? Math.round((((buffer.length - audioStart) * 8) / bitrate) * 1000) : null
    return { sampleRate, channels, bitrate, durationMs, bitsPerSample: null }
  }
  return null
}

function parseOgg(input) {
  const buffer = input
  const vorbisIndex = buffer.indexOf(Buffer.from('vorbis', 'ascii'))
  if (vorbisIndex > 0 && vorbisIndex + 16 <= buffer.length) {
    const bodyOffset = vorbisIndex + 6 + 4 // "vorbis" + version(4)
    const channels = buffer[bodyOffset]
    const sampleRate = buffer.readUInt32LE(bodyOffset + 1)
    if (channels >= 1 && sampleRate >= 8000 && sampleRate <= 192000)
      return { channels, sampleRate, durationMs: null, bitsPerSample: null }
  }
  const opusIndex = buffer.indexOf(Buffer.from('OpusHead', 'ascii'))
  if (opusIndex > 0 && opusIndex + 19 <= buffer.length) {
    return {
      channels: buffer[opusIndex + 9],
      sampleRate: 48000,
      durationMs: null,
      bitsPerSample: null,
    }
  }
  return { channels: null, sampleRate: null, durationMs: null, bitsPerSample: null }
}

function parseFlac(input) {
  const buffer = input
  if (buffer.length < 8 + 18 || buffer.toString('ascii', 0, 4) !== 'fLaC') return null
  const header = buffer.subarray(8, 26)
  const high = header.readUInt32BE(10)
  const sampleRate = high >>> 12
  const channels = ((high >>> 9) & 0x7) + 1
  const bitsPerSample = ((high >>> 4) & 0x1f) + 1
  const totalSamples = (high & 0xf) * 2 ** 32 + header.readUInt32BE(14)
  if (!sampleRate) return null
  return {
    sampleRate,
    channels,
    bitsPerSample,
    durationMs: totalSamples > 0 ? Math.round((totalSamples / sampleRate) * 1000) : null,
  }
}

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

export function analyzeAudio(input, hints = {}, declared = 'auto') {
  const buffer = Buffer.isBuffer(input) ? input : Buffer.from(input)
  if (!buffer.length) throw new Error('语音服务返回了空响应')
  const previewText = buffer.subarray(0, Math.min(96, buffer.length)).toString('utf8').trimStart()
  if (previewText.startsWith('{') || previewText.startsWith('[')) {
    throw new Error(`语音服务返回的不是音频（${previewText.replace(/\s+/g, ' ').slice(0, 120)}）`)
  }
  const requestedFormat = AUDIO_FORMATS.includes(String(declared)) ? String(declared) : 'auto'
  let container = requestedFormat
  if (requestedFormat === 'auto') container = detectContainer(buffer) || 'pcm'
  else if (container !== 'pcm' && detectContainer(buffer) !== container) {
    if (container === 'wav') throw new Error('响应被声明为 WAV，但字节里没有 RIFF/WAVE 头')
  }

  if (container === 'pcm') {
    const normalizedHints = normalizePcmHints(hints)
    const wavBuffer = pcmToWav(buffer, normalizedHints)
    return {
      buffer: wavBuffer,
      container: 'wav',
      ext: EXT.wav,
      mime: MIME.wav,
      sampleRate: normalizedHints.sampleRate,
      channels: normalizedHints.channels,
      bitsPerSample: normalizedHints.bitDepth,
      durationMs: pcmDurationMs(wavBuffer.length - 44, normalizedHints),
      bytes: wavBuffer.length,
      source: 'pcm',
    }
  }

  if (container === 'wav') {
    const wavInfo = parseWav(buffer)
    if (!wavInfo) throw new Error('响应是 WAV 但解析 fmt/data 失败')
    return {
      buffer: buffer,
      container: 'wav',
      ext: EXT.wav,
      mime: MIME.wav,
      sampleRate: wavInfo.sampleRate,
      channels: wavInfo.channels,
      bitsPerSample: wavInfo.bitsPerSample,
      durationMs: wavInfo.durationMs,
      bytes: buffer.length,
      source: 'wav',
    }
  }

  if (container === 'mp3') {
    const mp3Info = parseMp3(buffer) || {}
    return {
      buffer: buffer,
      container: 'mp3',
      ext: EXT.mp3,
      mime: MIME.mp3,
      sampleRate: mp3Info.sampleRate ?? null,
      channels: mp3Info.channels ?? null,
      bitsPerSample: null,
      durationMs: mp3Info.durationMs ?? null,
      bytes: buffer.length,
      source: 'mp3',
    }
  }

  if (container === 'ogg') {
    const oggInfo = parseOgg(buffer)
    return {
      buffer: buffer,
      container: 'ogg',
      ext: EXT.ogg,
      mime: MIME.ogg,
      sampleRate: oggInfo.sampleRate,
      channels: oggInfo.channels,
      bitsPerSample: oggInfo.bitsPerSample ?? null,
      durationMs: oggInfo.durationMs,
      bytes: buffer.length,
      source: 'ogg',
    }
  }

  // flac
  const flacInfo = parseFlac(buffer) || {}
  return {
    buffer: buffer,
    container: 'flac',
    ext: EXT.flac,
    mime: MIME.flac,
    sampleRate: flacInfo.sampleRate ?? null,
    channels: flacInfo.channels ?? null,
    bitsPerSample: flacInfo.bitsPerSample ?? null,
    durationMs: flacInfo.durationMs ?? null,
    bytes: buffer.length,
    source: 'flac',
  }
}
