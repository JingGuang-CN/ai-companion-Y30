export default {
  name: 'ui-bridge',
  apply(ctx, config = {}) {
    const vars = {}
    const slots = new Map()

    const snapshot = () => {
      const out = {}
      for (const [target, map] of slots) {
        out[target] = [...map.values()].sort((a, b) => (a.order ?? 100) - (b.order ?? 100))
      }
      return out
    }
    const state = () => ({ theme: { ...vars }, slots: snapshot() })
    const emit = () => config.onState?.(state())

    ctx.provide('theme', {
      vars: () => ({ ...vars }),
      set(name, value) {
        vars[name] = value
        emit()
        return () => {
          delete vars[name]
          emit()
        }
      },
      apply(values) {
        const entries = Object.entries(values ?? {})
        for (const [name, value] of entries) vars[name] = value
        emit()
        return () => {
          for (const [name, value] of entries) {
            if (vars[name] === value) delete vars[name]
          }
          emit()
        }
      },
    })

    ctx.provide('ui', {
      slots: snapshot,
      register(target, node) {
        const id = node.id ?? `${target}:${Math.random().toString(36).slice(2, 8)}`
        let map = slots.get(target)
        if (!map) slots.set(target, (map = new Map()))
        let entry = map.get(id)
        if (entry) Object.assign(entry, node, { id })
        else {
          entry = { ...node, id }
          map.set(id, entry)
        }
        emit()
        return () => {
          const current = slots.get(target)
          if (!current || current.get(id) !== entry) return
          current.delete(id)
          if (!current.size) slots.delete(target)
          emit()
        }
      },
    })

    ctx.effect(() => {
      emit()
      return () => {
        for (const key of Object.keys(vars)) delete vars[key]
        slots.clear()
        emit()
      }
    }, 'ui-bridge:state')
  },
}
