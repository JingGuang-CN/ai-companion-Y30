import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import {
  MemoryEngine,
  MemorySource,
  MemoryState,
  MemoryType,
} from '../plugins/vector-memory/engine.mjs'

export async function runMemorySmoke({ directory, check }) {
  const now = 1700000000000
  const day = 86400000
  const vectors = {
    east: [1, 0, 0],
    near: [0.8, 0.6, 0],
    below: [0.4, Math.sqrt(0.84), 0],
    other: [0, 0, 1],
  }
  let embedCalls = 0
  const embedder = {
    async embed(text) {
      embedCalls++
      return vectors[text] ? Float32Array.from(vectors[text]) : null
    },
  }
  let serial = 0
  const makeEngine = () =>
    new MemoryEngine({ file: path.join(directory, 'engine-' + serial++ + '.json'), embedder })
  let engine = makeEngine()
  const eastId = await engine.write({
    content: ' east ',
    importance: 0.8,
    source: MemorySource.MANUAL,
    now,
  })
  const nearId = await engine.write({ content: 'near', importance: 0.9, now })
  await engine.write({ content: 'below', importance: 1, now })
  await engine.write({ content: 'other', now })
  check(
    '显式测试向量：写入生成递增 id，去除首尾空白并保留来源',
    eastId === 1 &&
      nearId === 2 &&
      engine.listAll().find((entry) => entry.id === eastId)?.content === 'east' &&
      engine.countBySource(MemorySource.MANUAL) === 1,
  )
  const totalBeforeFailure = engine.stats().total
  const embedCallsBeforeEmpty = embedCalls
  check(
    '空白记忆不调用嵌入器，也不落库',
    (await engine.write({ content: '   ', now })) === -1 &&
      embedCalls === embedCallsBeforeEmpty &&
      engine.stats().total === totalBeforeFailure,
  )
  check(
    '嵌入失败返回 -1，不消耗 id 或产生无向量记录',
    (await engine.write({ content: 'unavailable', now })) === -1 &&
      engine.nextId === 5 &&
      engine.stats().total === totalBeforeFailure,
  )
  const hits = await engine.search('east', 5, now)
  check(
    '默认召回阈值过滤低相似度与正交向量，结果按综合分排序',
    hits.length === 2 &&
      hits[0].id === eastId &&
      hits[1].id === nearId &&
      hits.every((entry) => entry.sim >= 0.55),
  )
  const managedHits = await engine.search('east', 5, now, 0)
  check(
    '管理检索可明确放宽阈值，保留低于 0.55 的候选',
    managedHits.length === 4 &&
      managedHits.some((entry) => entry.content === 'below' && entry.sim < 0.55),
  )
  check(
    'topK 限制输出条数，检索本身不增加命中次数',
    (await engine.search('east', 1, now)).length === 1 &&
      engine.listAll().every((entry) => entry.hitCount === 0),
  )
  check('查询嵌入失败时返回空结果', (await engine.search('unavailable', 5, now)).length === 0)
  const reloaded = new MemoryEngine({ file: engine.file, embedder })
  check(
    '重建引擎恢复向量、元数据和 nextId',
    reloaded.stats().total === 4 &&
      reloaded.nextId === 5 &&
      (await reloaded.search('east', 1, now))[0]?.id === eastId,
  )
  check(
    '确认命中去重，未知 id 不影响其他记录',
    engine.confirmHit([eastId, eastId, 9999], now + 1000) === 1 &&
      engine.listAll().find((entry) => entry.id === eastId).hitCount === 1 &&
      engine.listAll().find((entry) => entry.id === nearId).hitCount === 0,
  )
  let eastEntry = engine.listAll().find((entry) => entry.id === eastId)
  check(
    '确认命中增加权重并刷新触碰时间',
    Math.abs(eastEntry.imp - 0.82) < 1e-6 && eastEntry.touchedAt === now + 1000,
  )
  engine.setImportance(eastId, 2, now)
  engine.confirmHit([eastId], now)
  check(
    '人工权重和命中增益均遵守上限，低权重遵守地板',
    engine.listAll().find((entry) => entry.id === eastId).imp === 1 &&
      engine.setImportance(nearId, -1, now) &&
      engine.listAll().find((entry) => entry.id === nearId).imp === 0.05,
  )
  check(
    '删除不存在的 id 返回 false，删除已有记录更新持久化',
    !engine.delete(9999) &&
      engine.delete(nearId) &&
      !new MemoryEngine({ file: engine.file, embedder })
        .listAll()
        .some((entry) => entry.id === nearId),
  )
  check(
    '按来源清理保留其他来源记录',
    engine.clearBySource(MemorySource.MANUAL) === 1 &&
      engine.stats().total === 2 &&
      engine.countBySource(MemorySource.MANUAL) === 0,
  )
  check(
    '清空返回删除条数并持久化空集合',
    engine.clear() === 2 && new MemoryEngine({ file: engine.file, embedder }).stats().total === 0,
  )

  engine = makeEngine()
  const oldFactId = await engine.write({
    content: 'east',
    type: MemoryType.FACT,
    importance: 0.8,
    now,
  })
  engine.advanceStates(now + 181 * day)
  check(
    '事实跨过半衰期后进入休眠，仍可检索',
    engine.stats().dormant === 1 && (await engine.search('east', 5, now + 181 * day)).length === 1,
  )
  check(
    '不相关查询不唤醒休眠记忆',
    (await engine.awakenIfStronglyRelevant('other', now + 181 * day)) === 0 &&
      engine.stats().dormant === 1,
  )
  check(
    '强相关查询唤醒休眠记忆并刷新时间',
    (await engine.awakenIfStronglyRelevant('east', now + 181 * day)) === 1 &&
      engine.stats().active === 1 &&
      engine.listAll()[0].touchedAt === now + 181 * day,
  )
  engine.advanceStates(now + 363 * day)
  check(
    '休眠记忆确认被采用时也可唤醒',
    engine.stats().dormant === 1 &&
      engine.confirmHit([oldFactId], now + 363 * day) === 1 &&
      engine.listAll()[0].state === MemoryState.ACTIVE,
  )

  engine = makeEngine()
  await engine.write({ content: 'east', type: MemoryType.EVENT, importance: 0.8, now })
  engine.advanceStates(now + 2 * 3600000)
  check('短期事件在小时级别进入休眠', engine.stats().dormant === 1)
  engine.advanceStates(now + 8 * 3600000)
  check(
    '衰减到期进入 OVER，不再参与召回',
    engine.stats().over === 1 && (await engine.search('east', 5, now + 8 * 3600000)).length === 0,
  )
  check(
    'OVER 保留期内不物理删除',
    engine.recycleExpired(now + 29 * day) === 0 && engine.stats().total === 1,
  )
  check(
    '维护回收超过保留期的 OVER，重建后仍为空',
    engine.maintain(now + 31 * day).recycled === 1 &&
      new MemoryEngine({ file: engine.file, embedder }).stats().total === 0,
  )

  engine = makeEngine()
  await engine.write({ content: 'east', type: MemoryType.FACT, importance: 0.8, now })
  check(
    '闲置七天以内不冷却权重',
    engine.decayImportance(now + 7 * day) === 0 && engine.listAll()[0].imp === 0.8,
  )
  check(
    '超过七天的闲置记忆权重下降',
    engine.decayImportance(now + 17 * day) === 1 && engine.listAll()[0].imp < 0.8,
  )
  engine.decayImportance(now + 10000 * day)
  check('长期冷却权重不低于地板', engine.listAll()[0].imp === 0.05)

  const brokenFile = path.join(directory, 'broken.json')
  fs.writeFileSync(brokenFile, '{invalid', 'utf8')
  check(
    '损坏的记忆存档安全回退为空集合',
    new MemoryEngine({ file: brokenFile, embedder }).stats().total === 0,
  )
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const tempRoot = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', '.tmp')
  fs.mkdirSync(tempRoot, { recursive: true })
  const directory = fs.mkdtempSync(path.join(tempRoot, 'memory-smoke-'))
  let failed = 0
  await runMemorySmoke({
    directory,
    check(label, passed) {
      console.log((passed ? 'PASS  ' : 'FAIL  ') + label)
      if (!passed) failed++
    },
  })
  process.exitCode = failed ? 1 : 0
}
