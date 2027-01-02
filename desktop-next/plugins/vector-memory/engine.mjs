import fs from 'node:fs'
import path from 'node:path'
import { TopK } from './top-k.mjs'

export const MemoryState = { ACTIVE: 0, DORMANT: 1, OVER: 2 }
export const MemoryType = { FACT: 0, PREF: 1, EVENT: 2 }
export const MemorySource = { CHAT: 0, NOTIF: 1, PHONE: 2, SEED: 3, MANUAL: 4 }
export const STATE_NAMES = ['活跃', '休眠', '过期']
export const TYPE_NAMES = ['事实', '偏好', '事件']
export const SOURCE_NAMES = ['对话', '通知', '电话', '种子', '手动']

export const HIT_IMPORTANCE_BOOST = 0.02
export const MAX_IMPORTANCE = 1.0
export const MIN_IMPORTANCE = 0.05
export const OVER_RETENTION_DAYS = 30
export const INJECT_SIM_THRESHOLD = 0.55
export const CANDIDATE_MULTIPLIER = 4

export function decayFactor(type, deltaMs) {
  const halfLifeSeconds =
    type === MemoryType.FACT ? 180 * 86400 : type === MemoryType.PREF ? 30 * 86400 : 3600
  const deltaSeconds = Math.max(0, deltaMs) / 1000
  const decayRate = Math.LN2 / halfLifeSeconds
  return Math.exp(-decayRate * deltaSeconds)
}

export function lexicalTokens(textSource) {
  const tokens = new Set()
  const text = String(textSource ?? '')
  for (const match of text.matchAll(/[A-Za-z0-9]{2,}/g)) tokens.add(match[0].toLowerCase())
  for (const match of text.matchAll(/[\u4e00-\u9fff]{2,}/g)) {
    const run = match[0]
    for (let index = 0; index < run.length - 1; index++) tokens.add(run.slice(index, index + 2))
  }
  return tokens
}

export function lexicalOverlap(queryTokens, content) {
  if (queryTokens.size === 0) return 0
  const contentTokens = lexicalTokens(content)
  if (contentTokens.size === 0) return 0
  let overlap = 0
  for (const token of queryTokens) if (contentTokens.has(token)) overlap++
  return Math.min(1, Math.max(0, overlap / queryTokens.size))
}

const vectorToBase64 = (vector) =>
  Buffer.from(vector.buffer, vector.byteOffset, vector.byteLength).toString('base64')
const base64ToVector = (encoded) => {
  const buffer = Buffer.from(encoded, 'base64')
  const copy = new Uint8Array(buffer.byteLength)
  copy.set(buffer)
  return new Float32Array(copy.buffer)
}

/** Persisted vector memory with time decay and feedback applied only on actual prompt use. */
export class MemoryEngine {
  constructor({ file, embedder }) {
    this.file = file
    this.embedder = embedder
    this.items = []
    this.nextId = 1
    this.vectorCache = new Map()
    this.load()
  }

  load() {
    this.vectorCache.clear()
    try {
      const raw = JSON.parse(fs.readFileSync(this.file, 'utf8'))
      if (raw && Array.isArray(raw.items)) {
        this.items = raw.items
        this.nextId =
          Number(raw.nextId) ||
          this.items.reduce((maxId, entry) => Math.max(maxId, entry.id || 0), 0) + 1
      }
    } catch {
      this.items = []
      this.nextId = 1
    }
  }

  save() {
    try {
      fs.mkdirSync(path.dirname(this.file), { recursive: true })
      fs.writeFileSync(
        this.file,
        JSON.stringify({ nextId: this.nextId, items: this.items }),
        'utf8',
      )
    } catch (error) {
      console.error('[vector-memory] 写 memories.json 失败：', error)
    }
  }

  vectorFor(entry) {
    const cached = this.vectorCache.get(entry.id)
    if (cached && cached.ref === entry) return cached.vec
    if (!entry.vec) return null
    const vector = base64ToVector(entry.vec)
    this.vectorCache.set(entry.id, { ref: entry, vec: vector })
    return vector
  }

  toHit(entry, extra = {}) {
    return {
      id: entry.id,
      content: entry.content,
      type: entry.type,
      imp: entry.imp,
      state: entry.state,
      kp: entry.kp,
      source: entry.source,
      hitCount: entry.hitCount,
      createdAt: entry.createdAt,
      touchedAt: entry.touchedAt,
      ...extra,
    }
  }

  stats() {
    const summary = { total: this.items.length, active: 0, dormant: 0, over: 0 }
    for (const entry of this.items) {
      if (entry.state === MemoryState.ACTIVE) summary.active++
      else if (entry.state === MemoryState.DORMANT) summary.dormant++
      else summary.over++
    }
    return summary
  }

  async write({
    content,
    type = 0,
    importance = 0.5,
    source = MemorySource.CHAT,
    now = Date.now(),
  }) {
    const text = String(content ?? '').trim()
    if (!text) return -1
    const vector = await this.embedder.embed(text)
    if (!vector) return -1
    const initialImportance = Math.min(1, Math.max(0, Number(importance ?? 0.5)))
    const item = {
      id: this.nextId++,
      content: text,
      type: [0, 1, 2].includes(type) ? type : 0,
      imp: initialImportance,
      vec: vectorToBase64(vector),
      state: MemoryState.ACTIVE,
      kp: initialImportance,
      source,
      hitCount: 0,
      createdAt: now,
      touchedAt: now,
    }
    this.items.push(item)
    this.save()
    return item.id
  }

  async search(query, topK = 5, now = Date.now(), minimumSimilarity = INJECT_SIM_THRESHOLD) {
    const queryVector = await this.embedder.embed(query)
    this.advanceStates(now)
    if (!queryVector) return []
    const requestedTopK = Number(topK)
    const limit =
      Number.isFinite(requestedTopK) && requestedTopK > 0
        ? Math.max(1, Math.floor(requestedTopK))
        : 5
    const candidates = new TopK(
      Math.min(this.items.length, limit * CANDIDATE_MULTIPLIER),
      (first, second) => second.score - first.score || first.index - second.index,
    )
    let index = 0
    for (const entry of this.items) {
      if (entry.state === MemoryState.OVER) continue
      const entryVector = this.vectorFor(entry)
      if (!entryVector) continue
      const similarity = cosine(queryVector, entryVector)
      if (similarity < minimumSimilarity) continue
      const decay = decayFactor(entry.type, now - entry.touchedAt)
      const weight = entry.state === MemoryState.DORMANT ? 0.3 : 1
      candidates.add({
        entry,
        similarity,
        score: similarity * entry.imp * decay * weight,
        index: index++,
      })
    }
    if (!candidates.count) return []
    // Preserve insertion order when the original algorithm would skip coarse sorting.
    const pool =
      candidates.count > candidates.limit
        ? candidates.sorted()
        : candidates.heap.sort((first, second) => first.index - second.index)
    const queryTokens = lexicalTokens(query)
    const reranked = pool.map(({ entry, similarity, score }) => {
      const lexicalScore = lexicalOverlap(queryTokens, entry.content)
      return { entry, similarity, score: score * (1 + 0.35 * lexicalScore) }
    })
    reranked.sort((first, second) => second.score - first.score)
    return reranked
      .slice(0, limit)
      .map(({ entry, similarity, score }) => this.toHit(entry, { sim: similarity, score }))
  }

  // Searching alone must not reinforce a memory.
  confirmHit(ids, now = Date.now()) {
    if (!ids?.length) return 0
    const idSet = new Set(ids)
    let confirmed = 0
    for (const entry of this.items) {
      if (!idSet.has(entry.id)) continue
      entry.imp = Math.min(MAX_IMPORTANCE, entry.imp + HIT_IMPORTANCE_BOOST)
      entry.hitCount += 1
      entry.touchedAt = now
      if (entry.state === MemoryState.DORMANT) {
        entry.state = MemoryState.ACTIVE
        entry.kp = entry.imp
      }
      confirmed++
    }
    if (confirmed) this.save()
    return confirmed
  }

  decayImportance(now = Date.now()) {
    let changedCount = 0
    for (const entry of this.items) {
      const idleDays = Math.max(0, now - entry.touchedAt) / 86400000
      if (idleDays <= 7) continue
      const target = Math.max(MIN_IMPORTANCE, entry.imp * Math.pow(0.995, idleDays - 7))
      if (target < entry.imp - 0.001) {
        entry.imp = target
        if (entry.state === MemoryState.DORMANT) {
          const nextKeep = decayFactor(entry.type, now - entry.touchedAt)
          entry.kp = nextKeep
          if (nextKeep < 0.01) entry.state = MemoryState.OVER
        }
        changedCount++
      }
    }
    if (changedCount) this.save()
    return changedCount
  }

  maintain(now = Date.now()) {
    this.advanceStates(now)
    const decayed = this.decayImportance(now)
    const recycled = this.recycleExpired(now)
    return { decayed, recycled, total: this.items.length }
  }

  recycleExpired(now = Date.now()) {
    const retentionCutoff = now - OVER_RETENTION_DAYS * 86400000
    const retainedEntries = this.items.filter(
      (entry) => !(entry.state === MemoryState.OVER && entry.touchedAt < retentionCutoff),
    )
    const removed = this.items.length - retainedEntries.length
    if (removed) {
      const retainedIds = new Set(retainedEntries.map((entry) => entry.id))
      for (const id of this.vectorCache.keys())
        if (!retainedIds.has(id)) this.vectorCache.delete(id)
      this.items = retainedEntries
      this.save()
    }
    return removed
  }

  advanceStates(now = Date.now()) {
    let dirty = false
    for (const entry of this.items) {
      const decay = decayFactor(entry.type, now - entry.touchedAt)
      if (entry.state === MemoryState.ACTIVE) {
        if (decay < 0.5) {
          entry.state = MemoryState.DORMANT
          entry.kp = decay
          dirty = true
        }
      } else if (entry.state === MemoryState.DORMANT) {
        if (decay < 0.01) {
          entry.kp = decay
          entry.state = MemoryState.OVER
          dirty = true
        } else if (Math.abs(entry.kp - decay) > 0.0001) {
          entry.kp = decay
          dirty = true
        }
      }
    }
    if (dirty) this.save()
    return dirty
  }

  async awakenIfStronglyRelevant(query, now = Date.now()) {
    const queryVector = await this.embedder.embed(query)
    if (!queryVector) return 0
    let awakened = 0
    for (const entry of this.items) {
      if (entry.state !== MemoryState.DORMANT) continue
      const entryVector = this.vectorFor(entry)
      if (!entryVector) continue
      if (cosine(queryVector, entryVector) > 0.9) {
        entry.state = MemoryState.ACTIVE
        entry.kp = entry.imp
        entry.touchedAt = now
        awakened++
      }
    }
    if (awakened) this.save()
    return awakened
  }

  listAll() {
    return [...this.items]
      .sort((first, second) => second.createdAt - first.createdAt)
      .map((entry) => this.toHit(entry))
  }

  delete(id) {
    const before = this.items.length
    this.items = this.items.filter((entry) => entry.id !== id)
    this.vectorCache.delete(id)
    if (this.items.length !== before) {
      this.save()
      return true
    }
    return false
  }

  clear() {
    const removed = this.items.length
    this.items = []
    this.vectorCache.clear()
    this.save()
    return removed
  }

  clearBySource(source) {
    const before = this.items.length
    this.items = this.items.filter((entry) => {
      if (entry.source !== source) return true
      this.vectorCache.delete(entry.id)
      return false
    })
    const removed = before - this.items.length
    if (removed) this.save()
    return removed
  }

  countBySource(source) {
    return this.items.filter((entry) => entry.source === source).length
  }

  setImportance(id, importance, now = Date.now()) {
    const entry = this.items.find((candidate) => candidate.id === id)
    if (!entry) return false
    entry.imp = Math.min(MAX_IMPORTANCE, Math.max(MIN_IMPORTANCE, Number(importance) || 0))
    entry.touchedAt = now
    this.save()
    return true
  }
}

export function cosine(first, second) {
  let dotProduct = 0
  let normFirst = 0
  let normSecond = 0
  const length = Math.min(first.length, second.length)
  for (let index = 0; index < length; index++) {
    dotProduct += first[index] * second[index]
    normFirst += first[index] * first[index]
    normSecond += second[index] * second[index]
  }
  if (normFirst <= 0 || normSecond <= 0) return 0
  return dotProduct / (Math.sqrt(normFirst) * Math.sqrt(normSecond))
}
