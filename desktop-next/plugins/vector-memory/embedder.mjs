// vector-memory 的本地嵌入层：bge-small-zh-v1.5（512 维）+ 手写 Bert WordPiece 分词。
// 算法与安卓端 vmem（BertTokenizer.kt / Embedder.kt）保持同一口径：
//   clean → CJK 逐字空格化 → 小写 → 空白/标点切分 → 贪心最长匹配 WordPiece → [CLS]...[SEP]（上限 256）
//   ONNX 输入 input_ids / attention_mask / token_type_ids（int64 [1, seq]）
//   输出 last_hidden_state 做 mean-pool + L2 归一化，得到 512 维余弦可比向量。
// 任何加载/推理失败都返回 null，不把异常抛给调用方。
import fs from 'node:fs'
import path from 'node:path'

export const MAX_LEN = 256
export const EMBED_DIM = 512

let ortPromise = null
function loadOrt() {
  if (!ortPromise) {
    ortPromise = import('onnxruntime-node').then((mod) => mod.default ?? mod)
  }
  return ortPromise
}

const isCjk = (ch) => {
  const cp = ch.charCodeAt(0)
  return (cp >= 0x3400 && cp <= 0x4dbf) || (cp >= 0x4e00 && cp <= 0x9fff)
}
const isControl = (cp) => {
  if (cp === 0x09 || cp === 0x0a) return false
  if (cp < 0x20) return true
  return cp >= 0x7f && cp <= 0x9f
}
const isPunct = (ch) => {
  const cp = ch.charCodeAt(0)
  if ((cp >= 0x21 && cp <= 0x2f) || (cp >= 0x3a && cp <= 0x40) || (cp >= 0x5b && cp <= 0x60) || (cp >= 0x7b && cp <= 0x7e)) return true
  if (/\s/.test(ch)) return false
  return !/[\p{L}\p{N}]/u.test(ch) && !isCjk(ch)
}

class BertTokenizer {
  constructor(json) {
    const vocabTok = json?.model?.vocab
    if (!vocabTok) throw new Error('tokenizer.json 缺少 model.vocab')
    this.vocab = vocabTok
    this.unkId = vocabTok['[UNK]'] ?? -1
    this.clsId = vocabTok['[CLS]'] ?? -1
    this.sepId = vocabTok['[SEP]'] ?? -1
  }

  normalizeText(text) {
    let s = ''
    for (let i = 0; i < text.length; i++) {
      const ch = text[i]
      const cp = ch.charCodeAt(0)
      s += cp === 0 || cp === 0xfffd || isControl(cp) ? ' ' : ch
    }
    let buf = ''
    for (const ch of s) {
      buf += isCjk(ch) ? ` ${ch} ` : ch
    }
    return buf.toLowerCase()
  }

  basicTokenize(text) {
    const out = []
    let cur = ''
    for (const ch of this.normalizeText(text)) {
      if (/\s/.test(ch)) {
        if (cur) {
          out.push(cur)
          cur = ''
        }
      } else if (isPunct(ch)) {
        if (cur) {
          out.push(cur)
          cur = ''
        }
        out.push(ch)
      } else {
        cur += ch
      }
    }
    if (cur) out.push(cur)
    return out
  }

  wordpiece(word) {
    let start = 0
    const chars = [...word]
    const sub = []
    while (start < chars.length) {
      let end = chars.length
      let found = null
      while (start < end) {
        const cand = (start > 0 ? '##' : '') + chars.slice(start, end).join('')
        if (Object.prototype.hasOwnProperty.call(this.vocab, cand)) {
          found = cand
          break
        }
        end--
      }
      if (found == null) {
        sub.push('[UNK]')
        break
      }
      sub.push(found)
      start = end
    }
    return sub
  }

  tokenize(text) {
    const ids = [this.clsId]
    const cap = MAX_LEN - 1
    outer: for (const word of this.basicTokenize(text)) {
      for (const piece of this.wordpiece(word)) {
        ids.push(this.vocab[piece] ?? this.unkId)
        if (ids.length >= cap) break outer
      }
      if (ids.length >= cap) break
    }
    ids.push(this.sepId)
    return ids
  }
}

export function resolveModelDir(candidates) {
  for (const dir of candidates) {
    if (!dir) continue
    if (fs.existsSync(path.join(dir, 'model.onnx')) && fs.existsSync(path.join(dir, 'tokenizer.json'))) return dir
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
        const ort = await loadOrt()
        const tokJson = JSON.parse(fs.readFileSync(path.join(this.modelDir, 'tokenizer.json'), 'utf8'))
        const tokenizer = new BertTokenizer(tokJson)
        const session = await ort.InferenceSession.create(path.join(this.modelDir, 'model.onnx'))
        this.tokenizer = tokenizer
        this.session = session
        this.error = null
        console.log(`[${this.tag}] embedder 就绪：bge-small-zh（${EMBED_DIM} 维）· ${this.modelDir}`)
        return true
      } catch (err) {
        this.error = err
        this.session = null
        this.tokenizer = null
        console.error(`[${this.tag}] embedder 初始化失败：`, err?.message || err)
        return false
      } finally {
        this.loading = null
      }
    })()
    return this.loading
  }

  /** 返回 L2 归一化 Float32Array(512)；空文本 / 失败返回 null。 */
  async embed(text) {
    const t = String(text ?? '').trim()
    if (!t) return null
    if (!this.ready) {
      const ok = await this.init()
      if (!ok) return null
    }
    try {
      const ort = await loadOrt()
      const ids = this.tokenizer.tokenize(t)
      const n = ids.length
      const idsArr = new BigInt64Array(n)
      const maskArr = new BigInt64Array(n)
      const typeArr = new BigInt64Array(n)
      for (let i = 0; i < n; i++) {
        idsArr[i] = BigInt(ids[i])
        maskArr[i] = 1n
        typeArr[i] = 0n
      }
      const dims = [1, n]
      const out = await this.session.run({
        input_ids: new ort.Tensor('int64', idsArr, dims),
        attention_mask: new ort.Tensor('int64', maskArr, dims),
        token_type_ids: new ort.Tensor('int64', typeArr, dims),
      })
      const key = this.session.outputNames?.[0] ?? Object.keys(out)[0]
      const tensor = out[key] ?? Object.values(out)[0]
      const data = tensor?.data
      if (!data || data.length % n !== 0) throw new Error('模型输出形状不符合预期')
      const dim = data.length / n
      if (dim !== EMBED_DIM) throw new Error(`模型维度 ${dim} != ${EMBED_DIM}`)
      const pooled = new Float32Array(dim)
      for (let i = 0; i < n; i++) {
        const base = i * dim
        for (let d = 0; d < dim; d++) pooled[d] += data[base + d]
      }
      let norm = 0
      for (let d = 0; d < dim; d++) norm += pooled[d] * pooled[d]
      norm = Math.sqrt(norm)
      if (norm <= 1e-8) return null
      for (let d = 0; d < dim; d++) pooled[d] /= norm
      return pooled
    } catch (err) {
      console.error(`[${this.tag}] embed 失败：`, err?.message || err)
      return null
    }
  }
}
