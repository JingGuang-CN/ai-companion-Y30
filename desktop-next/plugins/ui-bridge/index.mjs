export default {
  name: 'ui-bridge',
  apply(ctx, config = {}) {
    const themeVariables = {}
    const slotsByTarget = new Map()

    const snapshot = () => {
      const snapshotByTarget = {}
      for (const [target, targetSlots] of slotsByTarget) {
        snapshotByTarget[target] = [...targetSlots.values()].sort(
          (first, second) => (first.order ?? 100) - (second.order ?? 100),
        )
      }
      return snapshotByTarget
    }
    const state = () => ({ theme: { ...themeVariables }, slots: snapshot() })
    const emit = () => config.onState?.(state())

    ctx.provide('theme', {
      vars: () => ({ ...themeVariables }),
      set(name, value) {
        themeVariables[name] = value
        emit()
        return () => {
          delete themeVariables[name]
          emit()
        }
      },
      apply(values) {
        const entries = Object.entries(values ?? {})
        for (const [name, value] of entries) themeVariables[name] = value
        emit()
        return () => {
          for (const [name, value] of entries) {
            if (themeVariables[name] === value) delete themeVariables[name]
          }
          emit()
        }
      },
    })

    ctx.provide('ui', {
      slots: snapshot,
      register(target, node) {
        const id = node.id ?? `${target}:${Math.random().toString(36).slice(2, 8)}`
        let targetSlots = slotsByTarget.get(target)
        if (!targetSlots) slotsByTarget.set(target, (targetSlots = new Map()))
        let entry = targetSlots.get(id)
        if (entry) Object.assign(entry, node, { id })
        else {
          entry = { ...node, id }
          targetSlots.set(id, entry)
        }
        emit()
        return () => {
          const current = slotsByTarget.get(target)
          if (!current || current.get(id) !== entry) return
          current.delete(id)
          if (!current.size) slotsByTarget.delete(target)
          emit()
        }
      },
    })

    ctx.effect(() => {
      emit()
      return () => {
        for (const key of Object.keys(themeVariables)) delete themeVariables[key]
        slotsByTarget.clear()
        emit()
      }
    }, 'ui-bridge:state')
  },
}
