import assert from 'node:assert/strict'
import { performance } from 'node:perf_hooks'
import { TopK } from '../plugins/vector-memory/top-k.mjs'

const count = 100000
const limit = 20
const values = Array.from({ length: count }, (_, index) => ({ index, score: ((index * 7919) % 99991) / 99991 }))
const compare = (a, b) => b.score - a.score || a.index - b.index
const fullSort = () => [...values].sort(compare).slice(0, limit)
const bounded = () => {
  const candidates = new TopK(limit, compare)
  values.forEach((value) => candidates.add(value))
  return candidates.sorted()
}
assert.deepEqual(bounded(), fullSort())
for (let i = 0; i < 5; i++) { fullSort(); bounded() }
const measure = (run) => {
  const samples = []
  for (let i = 0; i < 15; i++) {
    const start = performance.now()
    run()
    samples.push(performance.now() - start)
  }
  return samples.sort((a, b) => a - b)[Math.floor(samples.length / 2)]
}
const before = measure(fullSort)
const after = measure(bounded)
console.log(JSON.stringify({
  workload: 'Candidate selection only; excludes embedding, vector scanning, IPC, and storage',
  node: process.version, candidates: count, retained: limit, samples: 15,
  fullSortMedianMs: Number(before.toFixed(3)), boundedMedianMs: Number(after.toFixed(3)),
  speedup: Number((before / after).toFixed(2)), resultsIdentical: true,
}, null, 2))
