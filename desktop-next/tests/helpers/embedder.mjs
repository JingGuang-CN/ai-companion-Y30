/** Deterministic contract fixture; it makes no claim about semantic model quality. */
export function createTestEmbedder() {
  return {
    ready: true,
    error: null,
    async init() {
      return true
    },
    async embed(text) {
      if (!String(text).trim()) return null
      const vector = new Float32Array(8)
      const topics = [/低血压|血压低/, /咖啡/, /Phigros|音游/i, /学生/, /天气/, /猫/]
      const topic = topics.findIndex((pattern) => pattern.test(text))
      vector[topic < 0 ? 6 : topic] = 1
      return vector
    },
  }
}
