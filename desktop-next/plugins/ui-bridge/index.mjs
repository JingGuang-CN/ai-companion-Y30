// ui-bridge：提供两个 UI 侧服务。
// - theme：ctx.theme.set(name, value) 改 CSS 变量，返回 disposer 撤销
// - ui：ctx.ui.register(target, node) 往宿主暴露的页面目标上挂节点，返回 disposer 撤销
// 渲染层收到的是统一的 UI 状态 { theme, slots }，由宿主经 IPC 转发。
// 卸载本插件 => 两个服务一起消失 => 依赖它们的插件自动停，页面回到无扩展状态。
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
      // 一次写一组 CSS 变量（键为 --xxx），返回 disposer 一次性撤销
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
        // 同 id 再注册 = 原地更新，原来返回的 disposer 仍然有效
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
