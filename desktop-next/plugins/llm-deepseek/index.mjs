// llm-deepseek：提供 `llm` 服务（OpenAI 兼容 chat/completions，默认 DeepSeek）。
// - 有 Key（「API 设置」页保存到 {dataDir}/llm.json，或环境变量 DEEPSEEK_API_KEY）→ 走真实接口，支持 tool_calls。
// - 没 Key → 离线演示 mock：按关键词决定是否发起一次 shell_exec tool_call。
// - configure(patch) 修改并持久化 baseUrl / model / apiKey（apiKey 传空串 = 清除）；view() 只暴露掩码。
// - test() 发一次最小请求验证连通性（12s 超时），永远不抛异常，返回 { ok, latencyMs, error? }。
import fs from 'node:fs'
import path from 'node:path'

const DEFAULT_BASE_URL = 'https://api.deepseek.com'
const DEFAULT_MODEL = 'deepseek-chat'
const MODEL_RE = /^[A-Za-z0-9._:/-]{1,80}$/

const trimSlash = (s) => String(s || '').replace(/\/+$/, '')

function maskKey(key) {
  if (!key) return ''
  return key.length <= 8 ? '••••••' : `${key.slice(0, 3)}…${key.slice(-4)}`
}

export default {
  name: 'llm-deepseek',
  apply(ctx, config = {}) {
    const file = path.join(config.dataDir || '.data', 'llm.json')
    let saved = {}
    try {
      const raw = JSON.parse(fs.readFileSync(file, 'utf8'))
      if (raw && typeof raw === 'object') {
        if (typeof raw.baseUrl === 'string' && raw.baseUrl) saved.baseUrl = raw.baseUrl
        if (typeof raw.model === 'string' && raw.model) saved.model = raw.model
        if (typeof raw.apiKey === 'string' && raw.apiKey) saved.apiKey = raw.apiKey
      }
    } catch {
      saved = {}
    }

    const envKey = process.env.DEEPSEEK_API_KEY || ''

    const resolve = () => {
      const savedKey = (saved.apiKey || '').trim()
      const apiKey = savedKey || envKey
      const baseUrl = trimSlash(saved.baseUrl || process.env.DEEPSEEK_BASE_URL || DEFAULT_BASE_URL)
      const model = saved.model || process.env.DEEPSEEK_MODEL || DEFAULT_MODEL
      const keySource = savedKey ? 'saved' : envKey ? 'env' : 'none'
      return { apiKey, baseUrl, model, keySource }
    }

    const save = () => {
      try {
        fs.mkdirSync(path.dirname(file), { recursive: true })
        fs.writeFileSync(file, JSON.stringify(saved, null, 2), 'utf8')
      } catch (err) {
        console.error('[llm-deepseek] 写 llm.json 失败：', err)
      }
    }

    const view = () => {
      const r = resolve()
      return {
        mode: r.apiKey ? 'deepseek' : 'mock',
        model: r.model,
        baseUrl: r.baseUrl,
        hasKey: !!r.apiKey,
        keyHint: maskKey(r.apiKey),
        keySource: r.keySource,
        defaults: { baseUrl: DEFAULT_BASE_URL, model: DEFAULT_MODEL },
      }
    }

    const configure = (patch = {}) => {
      if ('baseUrl' in patch) {
        const v = trimSlash(String(patch.baseUrl ?? '').trim())
        if (v && !/^https?:\/\/[^\s]+$/i.test(v)) throw new Error('Base URL 需要以 http:// 或 https:// 开头')
        if (v) saved.baseUrl = v
        else delete saved.baseUrl
      }
      if ('model' in patch) {
        const v = String(patch.model ?? '').trim()
        if (v && !MODEL_RE.test(v)) throw new Error('模型名只能包含字母、数字和 . _ : / -（最多 80 字符）')
        if (v) saved.model = v
        else delete saved.model
      }
      if ('apiKey' in patch) {
        const v = String(patch.apiKey ?? '').trim()
        if (v) {
          if (v.length < 8 || /\s/.test(v)) throw new Error('API Key 格式看起来不对（至少 8 位、不含空白）')
          saved.apiKey = v
        } else {
          delete saved.apiKey
        }
      }
      save()
      return view()
    }

    async function remote(messages, opts = {}) {
      const r = resolve()
      if (!r.apiKey) throw new Error('未配置 API Key')
      const tools = opts.tools ?? []
      const body = {
        model: r.model,
        messages: messages.map((m) => {
          const out = { role: m.role, content: m.content ?? '' }
          if (m.tool_calls) out.tool_calls = m.tool_calls
          if (m.tool_call_id) out.tool_call_id = m.tool_call_id
          return out
        }),
        temperature: 0.3,
      }
      if (tools.length) {
        body.tools = tools.map((t) => ({
          type: 'function',
          function: { name: t.name, description: t.description, parameters: t.parameters },
        }))
      }

      const controller = new AbortController()
      const timer = setTimeout(() => controller.abort(), 30000)
      try {
        const res = await fetch(`${r.baseUrl}/chat/completions`, {
          method: 'POST',
          headers: { 'content-type': 'application/json', authorization: `Bearer ${r.apiKey}` },
          body: JSON.stringify(body),
          signal: controller.signal,
        })
        const text = await res.text()
        if (!res.ok) {
          let detail = text.slice(0, 300)
          try {
            detail = JSON.parse(text)?.error?.message || detail
          } catch {}
          throw new Error(`模型接口返回 ${res.status}：${detail}`)
        }
        let json
        try {
          json = JSON.parse(text)
        } catch {
          throw new Error('模型接口返回的不是 JSON')
        }
        const msg = json.choices?.[0]?.message
        if (!msg) throw new Error('模型接口返回里没有 choices[0].message')
        return { role: 'assistant', content: msg.content ?? '', tool_calls: msg.tool_calls }
      } catch (err) {
        if (err?.name === 'AbortError') throw new Error('模型接口超时（30s）')
        throw err
      } finally {
        clearTimeout(timer)
      }
    }

    function mock(messages, opts = {}) {
      const tools = opts.tools ?? []
      const last = messages[messages.length - 1]
      const canShell = tools.some((t) => t.name === 'shell_exec')

      if (last?.role === 'tool') {
        const txt = String(last.content ?? '').trim()
        return {
          role: 'assistant',
          content: `工具跑完了，结果是：${txt.length > 300 ? txt.slice(0, 300) + '…' : txt}`,
        }
      }

      const text = String(last?.content ?? '')
      if (/markdown|排版/i.test(text)) {
        const md = [
          '### Markdown 渲染演示',
          '',
          '**加粗**、*斜体*、~~删除线~~、`行内代码`，还有 [DeepSeek 链接](https://www.deepseek.com)。',
          '',
          '1. 有序列表第一项',
          '2. 第二项',
          '   - 嵌套无序',
          '',
          '- [x] 任务列表（已完成）',
          '- [ ] 任务列表（未完成）',
          '',
          '```js',
          "console.log('hello markdown')",
          '```',
          '',
          '> 引用块也支持',
          '',
          '| 能力 | 状态 |',
          '| --- | --- |',
          '| 表格 | 支持 |',
          '| 代码块 | 支持 |',
        ].join('\n')
        return { role: 'assistant', content: md }
      }
      const m = text.match(/(?:执行|运行|跑一下|run)\s*[:：]?\s*(.+)$/i)
      let cmd = m ? m[1].trim() : null
      if (/语音|朗读|说句|读一下|\btts\b/i.test(text)) {
        // 语音演示：mock 也走 <tts>…</tts> 标签，配合 tts 插件在没有 Key 时看完整语音气泡链路
        return {
          role: 'assistant',
          content: `好呀，我用语音回你一句。\n<tts>你好呀，我在这儿呢，今天也请多关照。</tts>`,
        }
      }
      if (!cmd && /(版本|version)/i.test(text)) cmd = 'node --version'
      if (cmd && canShell) {
        return {
          role: 'assistant',
          content: null,
          tool_calls: [
            {
              id: `call_${Date.now()}`,
              type: 'function',
              function: { name: 'shell_exec', arguments: JSON.stringify({ cmd }) },
            },
          ],
        }
      }
      return {
        role: 'assistant',
        content: `离线演示模式（未配置 API Key）：我收到了「${text.slice(0, 60)}」。去「API 设置」填上 Key 就能接真实模型；想看我调工具，可以让 tools-shell 保持开启，然后说「执行 node --version」。`,
      }
    }

    async function test() {
      const r = resolve()
      if (!r.apiKey) {
        return { ok: false, error: '未配置 API Key（当前是离线演示模式）', latencyMs: 0, model: r.model }
      }
      const started = Date.now()
      const controller = new AbortController()
      const timer = setTimeout(() => controller.abort(), 12000)
      try {
        const res = await fetch(`${r.baseUrl}/chat/completions`, {
          method: 'POST',
          headers: { 'content-type': 'application/json', authorization: `Bearer ${r.apiKey}` },
          body: JSON.stringify({ model: r.model, messages: [{ role: 'user', content: 'ping' }], max_tokens: 5, temperature: 0 }),
          signal: controller.signal,
        })
        const text = await res.text()
        if (!res.ok) {
          let detail = text.slice(0, 200)
          try {
            detail = JSON.parse(text)?.error?.message || detail
          } catch {}
          return { ok: false, status: res.status, latencyMs: Date.now() - started, model: r.model, error: `接口返回 ${res.status}：${detail}` }
        }
        let json = null
        try {
          json = JSON.parse(text)
        } catch {}
        const reply = String(json?.choices?.[0]?.message?.content ?? '').trim().slice(0, 80)
        return { ok: true, status: res.status, latencyMs: Date.now() - started, model: json?.model || r.model, reply }
      } catch (err) {
        return {
          ok: false,
          latencyMs: Date.now() - started,
          model: r.model,
          error: err?.name === 'AbortError' ? '连接超时（12s）' : err?.cause?.code || err?.message || String(err),
        }
      } finally {
        clearTimeout(timer)
      }
    }

    ctx.provide('llm', {
      get mode() {
        return resolve().apiKey ? 'deepseek' : 'mock'
      },
      view,
      configure,
      test,
      chat: (messages, opts) => (resolve().apiKey ? remote(messages, opts) : mock(messages, opts)),
    })
  },
}
