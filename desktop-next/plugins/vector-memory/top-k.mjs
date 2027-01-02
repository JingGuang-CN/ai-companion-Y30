/** Retain the best entries using an Array.sort-compatible comparator. */
export class TopK {
  constructor(limit, compare) {
    this.limit = Math.max(0, Math.floor(limit))
    this.compare = compare
    this.heap = []
    this.count = 0
  }

  add(value) {
    this.count++
    if (!this.limit) return
    const heap = this.heap
    if (heap.length < this.limit) {
      heap.push(value)
      let i = heap.length - 1
      while (i > 0) {
        const parent = (i - 1) >> 1
        if (this.compare(heap[i], heap[parent]) <= 0) break
        ;[heap[i], heap[parent]] = [heap[parent], heap[i]]
        i = parent
      }
      return
    }
    if (this.compare(value, heap[0]) >= 0) return
    heap[0] = value
    let i = 0
    while (i * 2 + 1 < heap.length) {
      let child = i * 2 + 1
      if (child + 1 < heap.length && this.compare(heap[child + 1], heap[child]) > 0) child++
      if (this.compare(heap[i], heap[child]) >= 0) break
      ;[heap[i], heap[child]] = [heap[child], heap[i]]
      i = child
    }
  }

  sorted() {
    return [...this.heap].sort(this.compare)
  }
}
