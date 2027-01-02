import fs from 'node:fs'
import path from 'node:path'

export default {
  name: 'session-store',
  apply(ctx, config = {}) {
    const file = config.file || path.resolve('.data/sessions.json')
    const defaultConversationId = config.cid || 'default'

    let sessions = {}
    try {
      sessions = JSON.parse(fs.readFileSync(file, 'utf8'))
    } catch {
      sessions = {}
    }

    const save = () => {
      fs.mkdirSync(path.dirname(file), { recursive: true })
      fs.writeFileSync(file, JSON.stringify(sessions, null, 2), 'utf8')
    }

    ctx.effect(() => () => save(), 'session:flush')

    ctx.provide('session', {
      history(id = defaultConversationId) {
        return sessions[id] ?? []
      },
      append(message, id = defaultConversationId) {
        ;(sessions[id] ??= []).push({ at: Date.now(), ...message })
        save()
        return message
      },
      clear(id = defaultConversationId) {
        sessions[id] = []
        save()
      },
    })
  },
}
