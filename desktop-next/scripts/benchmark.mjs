import assert from 'node:assert/strict'
import { performance } from 'node:perf_hooks'
import { TopK } from '../plugins/vector-memory/top-k.mjs'

const count = 100000
const limit = 20
const values = Array.from({ length: count }, (_, index) => ({
  index,
  score: ((index * 7919) % 99991) / 99991,
}))
const compare = (first, second) => second.score - first.score || first.index - second.index
const fullSort = () => [...values].sort(compare).slice(0, limit)
const bounded = () => {
  const candidates = new TopK(limit, compare)
  values.forEach((value) => candidates.add(value))
  return candidates.sorted()
}
assert.deepEqual(bounded(), fullSort())
for (let i = 0; i < 5; i++) {
  fullSort()
  bounded()
}
const measure = (operation) => {
  const durations = []
  for (let i = 0; i < 15; i++) {
    const startedAt = performance.now()
    operation()
    durations.push(performance.now() - startedAt)
  }
  return durations.sort((first, second) => first - second)[Math.floor(durations.length / 2)]
}
const fullSortMedian = measure(fullSort)
const boundedMedian = measure(bounded)
console.log(
  JSON.stringify(
    {
      workload: 'Candidate selection only; excludes embedding, vector scanning, IPC, and storage',
      node: process.version,
      candidates: count,
      retained: limit,
      samples: 15,
      fullSortMedianMs: Number(fullSortMedian.toFixed(3)),
      boundedMedianMs: Number(boundedMedian.toFixed(3)),
      speedup: Number((fullSortMedian / boundedMedian).toFixed(2)),
      resultsIdentical: true,
    },
    null,
    2,
  ),
)
