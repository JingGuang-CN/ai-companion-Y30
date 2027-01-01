// vector-memory 引擎：对齐安卓端 com.y30.vmem.service.MemoryEngine（2026-10 版）。
// 打分：S = Sim × w_m × T；T = e^(-λ·Δt)，λ = ln2 / 半衰期
// 类型半衰期：FACT 180 天 / PREF 30 天 / EVENT 1 小时
// 三态：ACTIVE → DORMANT（T<0.5）→ OVER（kp<0.01）；DORMANT 强相关（Sim>0.9）可唤醒
// 检索：Sim ≥ 0.55 才进候选，topK×4 池内叠加词面重合（最高 +35%）重排，DORMANT ×0.3
// 反馈：confirmHit 命中才 imp += 0.02（上限 1）、hitCount+1、刷新 touchedAt、DORMANT 顺手唤醒
// 维护：maintain() 独立推进三态 + decayImp（闲置 >7 天每天 ×0.995，地板 0.05）+ 回收 OVER（30 天后物理删）
import fs from 'node:fs'
import path from 'node:path'

export const MemoryState = { ACTIVE: 0, DORMANT: 1, OVER: 2 }
export const MemoryType = { FACT: 0, PREF: 1, EVENT: 2 }
export const MemorySource = { CHAT: 0, NOTIF: 1, PHONE: 2, SEED: 3, MANUAL: 4 }
export const STATE_NAMES = ['活跃', '休眠', '过期']
export const TYPE_NAMES = ['事实', '偏好', '事件']
export const SOURCE_NAMES = ['对话', '通知', '电话', '种子', '手动']

export const HIT_BOOST = 0.02
export const IMP_CEIL = 1.0
export const IMP_FLOOR = 0.05
export const OVER_KEEP_DAYS = 30
export const INJECT_SIM_THRESHOLD = 0.55
export const CANDIDATE_FACTOR = 4

export function decayT(type, deltaMs) {
  const halfLifeS = type === MemoryType.FACT ? 180 * 86400 : type === MemoryType.PREF ? 30 * 86400 : 3600
  const deltaS = Math.max(0, deltaMs) / 1000
  const lambda = Math.LN2 / halfLifeS
  return Math.exp(-lambda * deltaS)
}

/** 词面比对 token：英文/数字整词（>=2 位小写）+ 中文连续段二元组 */
export function lexicalTokens(s) {
  const out = new Set()
  const text = String(s ?? '')
  for (const m of text.matchAll(/[A-Za-z0-9]{2,}/g)) out.add(m[0].toLowerCase())
  for (const m of text.matchAll(/[\u4e00-\u9fff]{2,}/g)) {
    const t = m[0]
    for (let i = 0; i < t.length - 1; i++) out.add(t.slice(i, i + 2))
  }
  return out
}

export function lexicalOverlap(queryTokens, content) {
  if (queryTokens.size === 0) return 0
  const ct = lexicalTokens(content)
  if (ct.size === 0) return 0
  let hit = 0
  for (const t of queryTokens) if (ct.has(t)) hit++
  return Math.min(1, Math.max(0, hit / queryTokens.size))
}

const vecToB64 = (f32) => Buffer.from(f32.buffer, f32.byteOffset, f32.byteLength).toString('base64')
const b64ToVec = (b64) => {
  const buf = Buffer.from(b64, 'base64')
  const copy = new Uint8Array(buf.byteLength)
  copy.set(buf)
  return new Float32Array(copy.buffer)
}

export class MemoryEngine {
  constructor({ file, embedder }) {
    this.file = file
    this.embedder = embedder
    this.items = []
    this.nextId = 1
    this.vecCache = new Map()
    this.load()
  }

  load() {
    try {
      const raw = JSON.parse(fs.readFileSync(this.file, 'utf8'))
      if (raw && Array.isArray(raw.items)) {
        this.items = raw.items
        this.nextId = Number(raw.nextId) || (this.items.reduce((m, x) => Math.max(m, x.id || 0), 0) + 1)
      }
    } catch {
      this.items = []
      this.nextId = 1
    }
  }

  save() {
    try {
      fs.mkdirSync(path.dirname(this.file), { recursive: true })
      fs.writeFileSync(this.file, JSON.stringify({ nextId: this.nextId, items: this.items }), 'utf8')
    } catch (err) {
      console.error('[vector-memory] 写 memories.json 失败：', err)
    }
  }

  vec(e) {
    const cached = this.vecCache.get(e.id)
    if (cached && cached.ref === e) return cached.vec
    if (!e.vec) return null
    const v = b64ToVec(e.vec)
    this.vecCache.set(e.id, { ref: e, vec: v })
    return v
  }

  toHit(e, extra = {}) {
    return {
      id: e.id,
      content: e.content,
      type: e.type,
      imp: e.imp,
      state: e.state,
      kp: e.kp,
      source: e.source,
      hitCount: e.hitCount,
      createdAt: e.createdAt,
      touchedAt: e.touchedAt,
      ...extra,
    }
  }

  stats() {
    const s = { total: this.items.length, active: 0, dormant: 0, over: 0 }
    for (const e of this.items) {
      if (e.state === MemoryState.ACTIVE) s.active++
      else if (e.state === MemoryState.DORMANT) s.dormant++
      else s.over++
    }
    return s
  }

  /** 写入：embedding 后存为 ACTIVE。返回新 id；embedding 失败返回 -1。 */
  async write({ content, type = 0, importance = 0.5, source = MemorySource.CHAT, now = Date.now() }) {
    const text = String(content ?? '').trim()
    if (!text) return -1
    const vec = await this.embedder.embed(text)
    if (!vec) return -1
    const imp0 = Math.min(1, Math.max(0, Number(importance ?? 0.5)))
    const item = {
      id: this.nextId++,
      content: text,
      type: [0, 1, 2].includes(type) ? type : 0,
      imp: imp0,
      vec: vecToB64(vec),
      state: MemoryState.ACTIVE,
      kp: imp0,
      source,
      hitCount: 0,
      createdAt: now,
      touchedAt: now,
    }
    this.items.push(item)
    this.save()
    return item.id
  }

  /**
   * 检索：不改权重。返回按综合分降序、Sim ≥ minSim（默认 0.55 注入线）的 Top-K（带 sim / score 供诊断）。
   * minSim 传 0 用于「管理检索」：不设门槛，把所有候选交出去给页面判断（probe）。
   */
  async search(query, topK = 5, now = Date.now(), minSim = INJECT_SIM_THRESHOLD) {
    const qv = await this.embedder.embed(query)
    this.advanceStates(now)
    if (!qv) return []
    const k = topK > 0 ? topK : 5
    const scored = []
    for (const e of this.items) {
      if (e.state === MemoryState.OVER) continue
      const ev = this.vec(e)
      if (!ev) continue
      const sim = cosine(qv, ev)
      if (sim < minSim) continue
      const t = decayT(e.type, now - e.touchedAt)
      const weight = e.state === MemoryState.DORMANT ? 0.3 : 1
      scored.push({ e, sim, s: sim * e.imp * t * weight })
    }
    if (!scored.length) return []
    const pool = scored.length > k * CANDIDATE_FACTOR ? [...scored].sort((a, b) => b.s - a.s).slice(0, k * CANDIDATE_FACTOR) : scored
    const qTokens = lexicalTokens(query)
    const reranked = pool.map(({ e, sim, s }) => {
      const lex = lexicalOverlap(qTokens, e.content)
      return { e, sim, score: s * (1 + 0.35 * lex) }
    })
    reranked.sort((a, b) => b.score - a.score)
    return reranked.slice(0, k).map(({ e, sim, score }) => this.toHit(e, { sim, score }))
  }

  /** 反馈更新：记忆真的被采用（进了提示词）后调用。 */
  confirmHit(ids, now = Date.now()) {
    if (!ids?.length) return 0
    const set = new Set(ids)
    let n = 0
    for (const e of this.items) {
      if (!set.has(e.id)) continue
      e.imp = Math.min(IMP_CEIL, e.imp + HIT_BOOST)
      e.hitCount += 1
      e.touchedAt = now
      if (e.state === MemoryState.DORMANT) {
        e.state = MemoryState.ACTIVE
        e.kp = e.imp
      }
      n++
    }
    if (n) this.save()
    return n
  }

  /** 冷却衰减：闲置超过 7 天的记忆 imp 缓慢回落（地板 0.05）。 */
  decayImp(now = Date.now()) {
    let changed = 0
    for (const e of this.items) {
      const idleDays = Math.max(0, now - e.touchedAt) / 86400000
      if (idleDays <= 7) continue
      const target = Math.max(IMP_FLOOR, e.imp * Math.pow(0.995, idleDays - 7))
      if (target < e.imp - 0.001) {
        e.imp = target
        if (e.state === MemoryState.DORMANT) {
          const kpNow = decayT(e.type, now - e.touchedAt)
          e.kp = kpNow
          if (kpNow < 0.01) e.state = MemoryState.OVER
        }
        changed++
      }
    }
    if (changed) this.save()
    return changed
  }

  /** 周期维护：推进三态 → 冷却衰减 → 回收过期 OVER。 */
  maintain(now = Date.now()) {
    this.advanceStates(now)
    const decayed = this.decayImp(now)
    const recycled = this.recycleOver(now)
    return { decayed, recycled, total: this.items.length }
  }

  /** 回收：OVER 且超过 30 天没被触碰的记忆，物理删除。 */
  recycleOver(now = Date.now()) {
    const before = now - OVER_KEEP_DAYS * 86400000
    const keep = this.items.filter((e) => !(e.state === MemoryState.OVER && e.touchedAt < before))
    const removed = this.items.length - keep.length
    if (removed) {
      this.items = keep
      this.save()
    }
    return removed
  }

  /** 无 query 依赖，仅按时间推进 ACTIVE → DORMANT → OVER。 */
  advanceStates(now = Date.now()) {
    let dirty = false
    for (const e of this.items) {
      const t = decayT(e.type, now - e.touchedAt)
      if (e.state === MemoryState.ACTIVE) {
        if (t < 0.5) {
          e.state = MemoryState.DORMANT
          e.kp = t
          dirty = true
        }
      } else if (e.state === MemoryState.DORMANT) {
        if (t < 0.01) {
          e.kp = t
          e.state = MemoryState.OVER
          dirty = true
        } else if (Math.abs(e.kp - t) > 0.0001) {
          e.kp = t
          dirty = true
        }
      }
    }
    if (dirty) this.save()
    return dirty
  }

  /** 唤醒检查：DORMANT 记忆与 query 强相关（Sim > 0.9）→ 重置为 ACTIVE。 */
  async awakenIfStronglyRelevant(query, now = Date.now()) {
    const qv = await this.embedder.embed(query)
    if (!qv) return 0
    let n = 0
    for (const e of this.items) {
      if (e.state !== MemoryState.DORMANT) continue
      const ev = this.vec(e)
      if (!ev) continue
      if (cosine(qv, ev) > 0.9) {
        e.state = MemoryState.ACTIVE
        e.kp = e.imp
        e.touchedAt = now
        n++
      }
    }
    if (n) this.save()
    return n
  }

  listAll() {
    return [...this.items].sort((a, b) => b.createdAt - a.createdAt).map((e) => this.toHit(e))
  }

  delete(id) {
    const before = this.items.length
    this.items = this.items.filter((e) => e.id !== id)
    this.vecCache.delete(id)
    if (this.items.length !== before) {
      this.save()
      return true
    }
    return false
  }

  clear() {
    const n = this.items.length
    this.items = []
    this.vecCache.clear()
    this.save()
    return n
  }

  clearBySource(source) {
    const before = this.items.length
    this.items = this.items.filter((e) => e.source !== source)
    const removed = before - this.items.length
    if (removed) this.save()
    return removed
  }

  countBySource(source) {
    return this.items.filter((e) => e.source === source).length
  }

  setImportance(id, imp, now = Date.now()) {
    const e = this.items.find((x) => x.id === id)
    if (!e) return false
    e.imp = Math.min(IMP_CEIL, Math.max(IMP_FLOOR, Number(imp) || 0))
    e.touchedAt = now
    this.save()
    return true
  }
}

export function cosine(a, b) {
  let dot = 0
  let na = 0
  let nb = 0
  const n = Math.min(a.length, b.length)
  for (let i = 0; i < n; i++) {
    dot += a[i] * b[i]
    na += a[i] * a[i]
    nb += b[i] * b[i]
  }
  if (na <= 0 || nb <= 0) return 0
  return dot / (Math.sqrt(na) * Math.sqrt(nb))
}
