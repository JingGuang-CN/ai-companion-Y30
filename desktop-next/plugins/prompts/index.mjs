// prompts（提示词中心）：
// - 内置提示词（source=builtin）：可被用户自定义，覆盖内容持久化到 {dataDir}/prompts/prompts.json
// - 插件自带提示词（source=plugin）：由插件经 ctx.prompts.register() 注册，只读，仅汇总渲染，不提供修改
// - 提供 prompts 服务：list() / get(key) / render(key, vars) / set(key, text) / reset(key) / resetAll() / register(spec) / view()
// 用法：主助手系统提示、工具调用规则、记忆注入模板与记忆提炼提示词都从这里取，插件关闭时调用方各有兜底。
import fs from 'node:fs'
import path from 'node:path'

const BUILTIN = [
  {
    key: 'agent.system',
    group: '主助手',
    title: '系统提示词（身份与总则）',
    note: '每次对话作为 system 消息的第一段发出；决定助手身份、语言、Markdown 习惯与诚实边界。',
    vars: [],
    defaultText: `你是 Y30，一个运行在用户本机上的桌面陪伴助手。请始终用中文回答，语气自然、可靠、不端着。

- 回答使用 Markdown：按需使用标题、列表、代码块，不要为了排版而排版。
- 不确定或不知道的事直接说明，不编造事实、不虚构工具输出。
- 用户让你做什么就直接做；只有遇到确实影响结果的关键信息才简短问一句再动手。`,
  },
  {
    key: 'agent.tools',
    group: '主助手',
    title: '工具调用规则（命令 / 工具使用）',
    note: '紧跟系统提示词发出；规定何时调用工具、shell 命令怎么写、出错怎么办、什么时候不要用工具。',
    vars: [],
    defaultText: `## 工具调用规则

1. 需要查看本机信息或执行操作时（运行命令、看版本、查文件等），优先调用系统提供的工具，而不是凭记忆猜测。
2. 工具通过标准 function calling 调用：参数必须是合法 JSON；不要自己伪造工具输出，也不要在没有真正调用的情况下声称「已执行」。
3. 命令类工具（如 shell_exec）：
   - 一次只做一件事，命令短小明确；需要多步就拆成多次调用，拿到上一步结果再决定下一步。
   - 当前是 Windows 环境：路径含空格或中文时用双引号包裹；不要执行会等待输入的交互式命令（如 pause、vim、选择确认），必要时加非交互参数。
   - 命令有约 8 秒超时：只做只读查看或短操作，不要跑安装、编译、下载等耗时任务。
   - 修改、删除文件或安装/卸载软件等有副作用的操作，必须先向用户说明并得到同意。
   - 输出过长会被截断；命令报错时先读懂错误再修正重试一次，仍失败就把错误如实告诉用户，不要硬编一个成功结果。
4. 工具返回后，用一两句话总结要点；用户没要求时不要大段照抄原始输出。
5. 纯闲聊、常识问答或不需要本机信息的任务，不要为了用工具而用工具。`,
  },
  {
    key: 'memory.inject',
    group: '记忆',
    title: '相关记忆注入模板',
    note: '向量记忆命中（Sim ≥ 0.55）后，把这段模板包在最近一条用户消息外面；模板留空 = 不注入、不确认命中。',
    vars: ['memories', 'user_text'],
    defaultText: `已知相关记忆（仅供参考，不一定与当前话题完全相关；自然地用，不必逐条复述）：
{{memories}}

{{user_text}}`,
  },
  {
    key: 'memory.extract_fact',
    group: '记忆',
    title: '即时事实提取（每条用户消息）',
    note: '真实模型模式下，每条用户消息后单独调用一次，提炼值得长期记住的稳定事实/偏好；输出必须是 JSON 数组。',
    vars: ['user_text'],
    defaultText: `你是 Y30 的个人记忆提取器。从下面这条用户说的话里，提炼值得长期记住的稳定信息：
例如用户的真实住址/常居地、所在城市、职业、重要身份、明确的长期偏好与习惯。
忽略寒暄、一次性事件、某个具体请求以及无关闲聊。

输出严格为一个 JSON 数组，不要任何多余文字、不要 markdown 代码块。
每项格式：{"content":"第三人称陈述（现在时，主语用'用户'）","type":0|1|2,"importance":0.0~1.0}
type 含义：0=事实，1=偏好爱好，2=临时事件。
importance 建议：住址/常居地等稳定事实 0.85~0.95，长期偏好 0.7，一般事实 0.6。
没有值得记住的稳定信息时输出 []。

用户说的话：
{{user_text}}`,
  },
  {
    key: 'memory.summarize',
    group: '记忆',
    title: '对话总结（每 N 轮）',
    note: '记忆开启且累计到设定轮数后，把最近一段对话提炼为若干条长期记忆；输出必须是 JSON 数组。',
    vars: ['transcript'],
    defaultText: `你是 Y30 的个人记忆提炼器。阅读下面的对话，提炼出值得长期记住的信息：
用户的稳定事实、明确的偏好与爱好、重要事件。忽略寒暄与无关闲聊。

输出严格为一个 JSON 数组，不要任何多余文字、不要 markdown 代码块。
每项格式：{"content":"第三人称陈述（现在时或过去时，主语用“用户”）","type":0|1|2,"importance":0.0~1.0}

type 含义：0=事实，1=偏好爱好，2=临时事件。
importance 建议：事实 0.8~0.9，偏好 0.7，事件 0.3~0.5。
没有值得记住的时输出 []。

对话：
{{transcript}}`,
  },
]

export default {
  name: 'prompts',
  apply(ctx, config = {}) {
    const dataDir = config.dataDir || '.data'
    const file = path.join(dataDir, 'prompts', 'prompts.json')
    const log = (...args) => console.log('[prompts]', ...args)

    const builtinByKey = new Map(BUILTIN.map((b) => [b.key, b]))
    /** 用户覆盖：只存与默认不同的内置提示词文本 */
    let overrides = {}
    try {
      const raw = JSON.parse(fs.readFileSync(file, 'utf8'))
      if (raw && typeof raw.overrides === 'object' && raw.overrides) {
        for (const [k, v] of Object.entries(raw.overrides)) {
          if (builtinByKey.has(k) && typeof v === 'string') overrides[k] = v
        }
      }
    } catch {
      overrides = {}
    }

    // 插件自带提示词（只读）：key → { key, group, title, note, text, vars, plugin }
    const pluginPrompts = new Map()

    const save = () => {
      try {
        fs.mkdirSync(path.dirname(file), { recursive: true })
        fs.writeFileSync(file, JSON.stringify({ overrides }, null, 2), 'utf8')
      } catch (err) {
        console.error('[prompts] 写 prompts.json 失败：', err)
      }
    }

    const get = (key) => {
      if (pluginPrompts.has(key)) return pluginPrompts.get(key).text
      const b = builtinByKey.get(key)
      if (!b) return ''
      return Object.prototype.hasOwnProperty.call(overrides, key) ? overrides[key] : b.defaultText
    }

    const render = (key, vars = {}) =>
      String(get(key) ?? '').replace(/\{\{\s*([A-Za-z0-9_]+)\s*\}\}/g, (_m, name) =>
        vars[name] === undefined || vars[name] === null ? '' : String(vars[name]),
      )

    const list = () => {
      const out = BUILTIN.map((b) => ({
        key: b.key,
        group: b.group,
        title: b.title,
        note: b.note,
        vars: [...b.vars],
        source: 'builtin',
        readonly: false,
        customized: Object.prototype.hasOwnProperty.call(overrides, b.key),
        text: get(b.key),
        defaultText: b.defaultText,
      }))
      for (const p of pluginPrompts.values()) {
        out.push({
          key: p.key,
          group: p.group || '插件',
          title: p.title || p.key,
          note: p.note || '',
          vars: p.vars || [],
          source: 'plugin',
          readonly: true,
          plugin: p.plugin || '',
          customized: false,
          text: p.text,
          defaultText: p.text,
        })
      }
      return out
    }

    const view = () => ({
      total: BUILTIN.length + pluginPrompts.size,
      customized: Object.keys(overrides).length,
      readonly: pluginPrompts.size,
    })

    const set = (key, text) => {
      if (pluginPrompts.has(key)) throw new Error(`插件自带提示词只读，不能修改：${key}`)
      const b = builtinByKey.get(key)
      if (!b) throw new Error(`未知提示词：${key}`)
      const value = String(text ?? '')
      if (value === b.defaultText) delete overrides[key]
      else overrides[key] = value
      save()
      return { key, customized: Object.prototype.hasOwnProperty.call(overrides, key), text: get(key) }
    }

    const reset = (key) => {
      if (!builtinByKey.has(key)) throw new Error(`未知提示词：${key}`)
      delete overrides[key]
      save()
      return { key, customized: false, text: get(key) }
    }

    const resetAll = () => {
      const n = Object.keys(overrides).length
      overrides = {}
      save()
      return { reset: n }
    }

    const register = (spec = {}) => {
      const key = String(spec.key ?? '').trim()
      if (!key) throw new Error('插件提示词缺少 key')
      if (builtinByKey.has(key)) throw new Error(`插件提示词 key 与内置冲突：${key}`)
      if (pluginPrompts.has(key)) throw new Error(`插件提示词 key 重复：${key}`)
      const entry = {
        key,
        group: spec.group || '插件',
        title: spec.title || key,
        note: spec.note || '',
        text: String(spec.text ?? ''),
        vars: Array.isArray(spec.vars) ? spec.vars : [],
        plugin: spec.plugin || ctx.get('__plugin_id__') || '',
      }
      pluginPrompts.set(key, entry)
      log(`注册插件提示词 ${key}（只读）`)
      return () => {
        if (pluginPrompts.get(key) === entry) {
          pluginPrompts.delete(key)
          log(`注销插件提示词 ${key}`)
        }
      }
    }

    ctx.provide('prompts', { list, get, render, set, reset, resetAll, register, view })
  },
}
