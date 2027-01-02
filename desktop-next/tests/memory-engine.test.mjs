import assert from 'node:assert/strict'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import {
  cosine,
  decayFactor,
  lexicalOverlap,
  lexicalTokens,
  MemoryEngine,
} from '../plugins/vector-memory/engine.mjs'

const now = 1800000000000
const query = new Float32Array([1, 0, 0, 0])

function fixture(t, size = 2000) {
  const directory = fs.mkdtempSync(path.join(os.tmpdir(), 'yoruprism-memory-test-'))
  t.after(() => fs.rmSync(directory, { recursive: true, force: true }))
  const engine = new MemoryEngine({
    file: path.join(directory, 'memories.json'),
    embedder: { embed: async () => query },
  })
  engine.items = Array.from({ length: size }, (_, index) => {
    const vector = new Float32Array([0.55 + (index % 40) / 100, 0.3, 0, 0])
    return {
      id: index + 1,
      content: index % 3 ? 'neutral memory' : 'query matching memory',
      vec: Buffer.from(vector.buffer).toString('base64'),
      type: 0,
      state: 0,
      imp: 0.5 + (index % 17) / 40,
      touchedAt: now,
      createdAt: now,
      kp: 1,
      source: index % 2,
      hitCount: 0,
    }
  })
  return engine
}

function reference(engine, text, limit, minimumSimilarity) {
  const scoredEntries = []
  for (const entry of engine.items) {
    if (entry.state === 2) continue
    const similarity = cosine(query, engine.vectorFor(entry))
    if (similarity < minimumSimilarity) continue
    const score =
      similarity *
      entry.imp *
      decayFactor(entry.type, now - entry.touchedAt) *
      (entry.state === 1 ? 0.3 : 1)
    scoredEntries.push({ entry, similarity, score })
  }
  const pool =
    scoredEntries.length > limit * 4
      ? scoredEntries.sort((first, second) => second.score - first.score).slice(0, limit * 4)
      : scoredEntries
  const queryTokens = lexicalTokens(text)
  return pool
    .map(({ entry, similarity, score }) => ({
      id: entry.id,
      sim: similarity,
      score: score * (1 + 0.35 * lexicalOverlap(queryTokens, entry.content)),
    }))
    .sort((first, second) => second.score - first.score)
    .slice(0, limit)
}

for (const size of [0, 3, 20, 2000]) {
  for (const limit of [1, 5, 50]) {
    test('retrieval preserves full-sort results: n=' + size + ', k=' + limit, async (t) => {
      const engine = fixture(t, size)
      const expected = reference(engine, 'query matching', limit, 0.55)
      const actual = await engine.search('query matching', limit, now)
      assert.deepEqual(
        actual.map(({ id, sim, score }) => ({ id, sim, score })),
        expected,
      )
    })
  }
}

test('filtered and dormant candidates preserve scores and ordering', async (t) => {
  const engine = fixture(t)
  engine.items.forEach((entry, index) => {
    entry.state = index % 3
    entry.touchedAt = now - 181 * 86400000
  })
  engine.advanceStates(now)
  const expected = reference(engine, 'query', 8, 0.9)
  const actual = await engine.search('query', 8, now, 0.9)
  assert.deepEqual(
    actual.map(({ id, sim, score }) => ({ id, sim, score })),
    expected,
  )
})

test('failed embedding returns no hits', async (t) => {
  const engine = fixture(t, 5)
  engine.embedder.embed = async () => null
  assert.deepEqual(await engine.search('query', 5, now), [])
})

test('source deletion and recycling release cached vectors', (t) => {
  const engine = fixture(t, 20)
  engine.items.forEach((entry) => engine.vectorFor(entry))
  assert.equal(engine.vectorCache.size, 20)
  engine.clearBySource(0)
  assert.equal(engine.vectorCache.size, 10)
  engine.items.forEach((entry) => {
    entry.state = 2
    entry.touchedAt = 1
  })
  assert.equal(engine.recycleExpired(now), 10)
  assert.equal(engine.vectorCache.size, 0)
})

test('reload invalidates cached vectors', (t) => {
  const engine = fixture(t, 5)
  engine.items.forEach((entry) => engine.vectorFor(entry))
  engine.save()
  engine.load()
  assert.equal(engine.vectorCache.size, 0)
  assert.equal(engine.items.length, 5)
})
