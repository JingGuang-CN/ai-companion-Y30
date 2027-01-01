// session-store：提供 `session` 服务，把对话历史落到一个 JSON 文件。
// 卸载时 ctx.effect 的 disposer 会再落一次盘，然后服务从 ctx 上消失。
import fs from 'node:fs'
import path from 'node:path'

export default {
  name: 'session-store',
  apply(ctx, config = {}) {
    const file = config.file || path.resolve('.data/sessions.json')
    const cid = config.cid || 'default'

    let data = {}
    try {
      data = JSON.parse(fs.readFileSync(file, 'utf8'))
    } catch {
      data = {}
    }

    const save = () => {
      fs.mkdirSync(path.dirname(file), { recursive: true })
      fs.writeFileSync(file, JSON.stringify(data, null, 2), 'utf8')
    }

    ctx.effect(() => () => save(), 'session:flush')

    ctx.provide('session', {
      history(id = cid) {
        return data[id] ?? []
      },
      append(msg, id = cid) {
        ;(data[id] ??= []).push({ at: Date.now(), ...msg })
        save()
        return msg
      },
      clear(id = cid) {
        data[id] = []
        save()
      },
    })
  },
}
