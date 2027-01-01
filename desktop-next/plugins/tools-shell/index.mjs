// tools-shell：提供 `tools` 服务（注册表 + 内置 shell_exec）。
// 卸载本插件 => tools 服务消失 => 依赖它的 agent-loop 自动进入「等待依赖」。
// 工具说明同时以只读提示词 `tool.shell_exec` 注册到 prompts 插件（只汇总展示、不可改），
// 实际发给模型的 description 也从那里取，保证「展示的 = 生效的」。
import { exec } from 'node:child_process'

const SHELL_DESC =
  '在本机执行一条 shell 命令并返回输出（约 8 秒超时；非交互式；单条命令，输出过长会截断）。'

function runShell(cmd) {
  return new Promise((resolve) => {
    exec(cmd, { timeout: 8000, maxBuffer: 1024 * 1024 }, (err, stdout, stderr) => {
      if (err) {
        resolve(`exit=${err.code ?? 'error'} stderr=${String(stderr || err.message).trim().slice(0, 400)}`)
        return
      }
      const out = `${stdout || ''}${stderr || ''}`.trim()
      resolve(out ? out.slice(0, 2000) : '(无输出)')
    })
  })
}

export default {
  name: 'tools-shell',
  apply(ctx) {
    const registry = new Map()
    const describe = () => ctx.get('prompts')?.get?.('tool.shell_exec') || SHELL_DESC

    // 插件自带提示词（只读）：prompts 插件可用时注册，prompts 被卸载/重载会自动跟着来去
    ctx.inject(['prompts'], (scoped) => {
      scoped.effect(
        () =>
          scoped.prompts.register({
            key: 'tool.shell_exec',
            group: '工具',
            title: 'shell_exec 工具说明',
            note: 'tools-shell 自带：作为 function calling 的 tool description 直接发给模型；只读。',
            text: SHELL_DESC,
            plugin: 'tools-shell',
          }),
        'tools-shell:prompt',
      )
    })

    ctx.provide('tools', {
      list() {
        return [...registry.values()].map(({ name, description, parameters }) => ({
          name,
          description: name === 'shell_exec' ? describe() : description,
          parameters,
        }))
      },
      async call(name, args) {
        const tool = registry.get(name)
        if (!tool) throw new Error(`未知工具：${name}`)
        return tool.run(args ?? {})
      },
    })

    ctx.effect(() => {
      registry.set('shell_exec', {
        name: 'shell_exec',
        description: SHELL_DESC,
        parameters: {
          type: 'object',
          properties: { cmd: { type: 'string', description: '要执行的命令' } },
          required: ['cmd'],
        },
        run: ({ cmd }) => runShell(String(cmd ?? '')).then((out) => `$ ${cmd}\n${out}`),
      })
      return () => registry.delete('shell_exec')
    }, 'tools:shell_exec')
  },
}
