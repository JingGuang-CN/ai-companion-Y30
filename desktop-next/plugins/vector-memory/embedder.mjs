import fs from 'node:fs'
import path from 'node:path'

export const MAX_LEN = 256
export const EMBED_DIM = 512

let onnxRuntimePromise = null
function loadOnnxRuntime() {
  if (!onnxRuntimePromise) {
    onnxRuntimePromise = import('onnxruntime-node').then((module) => module.default ?? module)
  }
  return onnxRuntimePromise
}

const isCjkCharacter = (character) => {
  const codePoint = character.charCodeAt(0)
  return (
    (codePoint >= 0x3400 && codePoint <= 0x4dbf) || (codePoint >= 0x4e00 && codePoint <= 0x9fff)
  )
}
const isControlCharacter = (codePoint) => {
  if (codePoint === 0x09 || codePoint === 0x0a) return false
  if (codePoint < 0x20) return true
  return codePoint >= 0x7f && codePoint <= 0x9f
}
const isPunctuation = (character) => {
  const codePoint = character.charCodeAt(0)
  if (
    (codePoint >= 0x21 && codePoint <= 0x2f) ||
    (codePoint >= 0x3a && codePoint <= 0x40) ||
    (codePoint >= 0x5b && codePoint <= 0x60) ||
    (codePoint >= 0x7b && codePoint <= 0x7e)
  )
    return true
  if (/\s/.test(character)) return false
  return !/[\p{L}\p{N}]/u.test(character) && !isCjkCharacter(character)
}

class BertTokenizer {
  constructor(tokenizerJson) {
    const vocab = tokenizerJson?.model?.vocab
    if (!vocab) throw new Error('tokenizer.json 缺少 model.vocab')
    this.vocab = vocab
    this.unkId = vocab['[UNK]'] ?? -1
    this.clsId = vocab['[CLS]'] ?? -1
    this.sepId = vocab['[SEP]'] ?? -1
  }

  normalizeText(text) {
    let cleaned = ''
    for (let index = 0; index < text.length; index++) {
      const character = text[index]
      const codePoint = character.charCodeAt(0)
      cleaned +=
        codePoint === 0 || codePoint === 0xfffd || isControlCharacter(codePoint) ? ' ' : character
    }
    let normalized = ''
    for (const character of cleaned) {
      normalized += isCjkCharacter(character) ? ` ${character} ` : character
    }
    return normalized.toLowerCase()
  }

  basicTokenize(text) {
    const tokens = []
    let current = ''
    for (const character of this.normalizeText(text)) {
      if (/\s/.test(character)) {
        if (current) {
          tokens.push(current)
          current = ''
        }
      } else if (isPunctuation(character)) {
        if (current) {
          tokens.push(current)
          current = ''
        }
        tokens.push(character)
      } else {
        current += character
      }
    }
    if (current) tokens.push(current)
    return tokens
  }

  wordpiece(word) {
    let start = 0
    const characters = [...word]
    const pieces = []
    while (start < characters.length) {
      let end = characters.length
      let found = null
      while (start < end) {
        const candidate = (start > 0 ? '##' : '') + characters.slice(start, end).join('')
        if (Object.prototype.hasOwnProperty.call(this.vocab, candidate)) {
          found = candidate
          break
        }
        end--
      }
      if (found == null) {
        pieces.push('[UNK]')
        break
      }
      pieces.push(found)
      start = end
    }
    return pieces
  }

  tokenize(text) {
    const ids = [this.clsId]
    const capacity = MAX_LEN - 1
    outer: for (const word of this.basicTokenize(text)) {
      for (const piece of this.wordpiece(word)) {
        ids.push(this.vocab[piece] ?? this.unkId)
        if (ids.length >= capacity) break outer
      }
      if (ids.length >= capacity) break
    }
    ids.push(this.sepId)
    return ids
  }
}

export function resolveModelDir(candidates) {
  for (const directory of candidates) {
    if (!directory) continue
    if (
      fs.existsSync(path.join(directory, 'model.onnx')) &&
      fs.existsSync(path.join(directory, 'tokenizer.json'))
    )
      return directory
  }
  return null
}

export class Embedder {
  constructor(modelDir, tag = 'vector-memory') {
    this.modelDir = modelDir
    this.tag = tag
    this.session = null
    this.tokenizer = null
    this.loading = null
    this.error = null
  }

  get ready() {
    return !!(this.session && this.tokenizer)
  }

  async init() {
    if (this.ready) return true
    if (this.loading) return this.loading
    this.loading = (async () => {
      try {
        if (!this.modelDir) throw new Error('找不到模型目录（model.onnx / tokenizer.json）')
        const onnxRuntime = await loadOnnxRuntime()
        const tokenizerJson = JSON.parse(
          fs.readFileSync(path.join(this.modelDir, 'tokenizer.json'), 'utf8'),
        )
        const tokenizer = new BertTokenizer(tokenizerJson)
        const session = await onnxRuntime.InferenceSession.create(
          path.join(this.modelDir, 'model.onnx'),
        )
        this.tokenizer = tokenizer
        this.session = session
        this.error = null
        console.log(
          `[${this.tag}] embedder 就绪：bge-small-zh（${EMBED_DIM} 维）· ${this.modelDir}`,
        )
        return true
      } catch (error) {
        this.error = error
        this.session = null
        this.tokenizer = null
        console.error(`[${this.tag}] embedder 初始化失败：`, error?.message || error)
        return false
      } finally {
        this.loading = null
      }
    })()
    return this.loading
  }

  async embed(text) {
    const trimmed = String(text ?? '').trim()
    if (!trimmed) return null
    if (!this.ready) {
      const loaded = await this.init()
      if (!loaded) return null
    }
    try {
      const onnxRuntime = await loadOnnxRuntime()
      const ids = this.tokenizer.tokenize(trimmed)
      const tokenCount = ids.length
      const inputIds = new BigInt64Array(tokenCount)
      const attentionMask = new BigInt64Array(tokenCount)
      const tokenTypeIds = new BigInt64Array(tokenCount)
      for (let index = 0; index < tokenCount; index++) {
        inputIds[index] = BigInt(ids[index])
        attentionMask[index] = 1n
        tokenTypeIds[index] = 0n
      }
      const shape = [1, tokenCount]
      const outputs = await this.session.run({
        input_ids: new onnxRuntime.Tensor('int64', inputIds, shape),
        attention_mask: new onnxRuntime.Tensor('int64', attentionMask, shape),
        token_type_ids: new onnxRuntime.Tensor('int64', tokenTypeIds, shape),
      })
      const outputKey = this.session.outputNames?.[0] ?? Object.keys(outputs)[0]
      const tensor = outputs[outputKey] ?? Object.values(outputs)[0]
      const data = tensor?.data
      if (!data || data.length % tokenCount !== 0) throw new Error('模型输出形状不符合预期')
      const dimension = data.length / tokenCount
      if (dimension !== EMBED_DIM) throw new Error(`模型维度 ${dimension} != ${EMBED_DIM}`)
      const pooled = new Float32Array(dimension)
      for (let index = 0; index < tokenCount; index++) {
        const baseOffset = index * dimension
        for (let dimensionIndex = 0; dimensionIndex < dimension; dimensionIndex++)
          pooled[dimensionIndex] += data[baseOffset + dimensionIndex]
      }
      let norm = 0
      for (let dimensionIndex = 0; dimensionIndex < dimension; dimensionIndex++)
        norm += pooled[dimensionIndex] * pooled[dimensionIndex]
      norm = Math.sqrt(norm)
      if (norm <= 1e-8) return null
      for (let dimensionIndex = 0; dimensionIndex < dimension; dimensionIndex++)
        pooled[dimensionIndex] /= norm
      return pooled
    } catch (error) {
      console.error(`[${this.tag}] embed 失败：`, error?.message || error)
      return null
    }
  }
}
