import assert from 'node:assert/strict'
import test from 'node:test'
import { TopK } from '../plugins/vector-memory/top-k.mjs'

const compare = (first, second) => second.score - first.score || first.index - second.index

for (const size of [0, 1, 10, 100, 10000]) {
  for (const limit of [0, 1, 5, 20, 200]) {
    test(`bounded selection matches stable sorting: n=${size}, k=${limit}`, () => {
      const values = Array.from({ length: size }, (_, index) => ({
        index,
        score: ((index * 7919) % 997) / 997,
      }))
      const top = new TopK(limit, compare)
      for (const value of values) top.add(value)
      assert.deepEqual(top.sorted(), [...values].sort(compare).slice(0, limit))
      assert.ok(top.heap.length <= limit)
      assert.equal(top.count, size)
    })
  }
}

test('ties retain the earliest candidates', () => {
  const values = Array.from({ length: 100 }, (_, index) => ({ index, score: 1 }))
  const top = new TopK(4, compare)
  values.forEach((value) => top.add(value))
  assert.deepEqual(top.sorted(), values.slice(0, 4))
})
