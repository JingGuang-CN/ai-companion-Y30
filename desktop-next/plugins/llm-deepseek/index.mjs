import fs from 'node:fs'
import path from 'node:path'
import { API_FORMATS, endpointUrl, requestBody, responseMessage } from './protocol.mjs'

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
        if (API_FORMATS.includes(raw.apiFormat)) saved.apiFormat = raw.apiFormat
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
      const apiFormat = saved.apiFormat || 'chat-completions'
      return { apiKey, baseUrl, model, keySource, apiFormat }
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
        apiFormat: r.apiFormat,
        hasKey: !!r.apiKey,
        keyHint: maskKey(r.apiKey),
        keySource: r.keySource,
        defaults: { baseUrl: DEFAULT_BASE_URL, model: DEFAULT_MODEL, apiFormat: 'chat-completions' },
      }
    }

    const configure = (patch = {}) => {
      if ('apiFormat' in patch) {
        if (!API_FORMATS.includes(patch.apiFormat)) throw new Error('不支持的 API 格式')
      }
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
      if ('apiFormat' in patch) saved.apiFormat = patch.apiFormat
      save()
      return view()
    }

    async function remote(messages, opts = {}) {
      const r = resolve()
      if (!r.apiKey) throw new Error('未配置 API Key')
      const body = requestBody(messages, { ...r, tools: opts.tools })

      const controller = new AbortController()
      const timer = setTimeout(() => controller.abort(), 30000)
      try {
        const res = await fetch(endpointUrl(r.baseUrl, r.apiFormat), {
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
        return responseMessage(json, r.apiFormat)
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
        const res = await fetch(endpointUrl(r.baseUrl, r.apiFormat), {
          method: 'POST',
          headers: { 'content-type': 'application/json', authorization: `Bearer ${r.apiKey}` },
          body: JSON.stringify(requestBody([{ role: 'user', content: 'ping' }], r)),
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
        const json = JSON.parse(text)
        const reply = String(responseMessage(json, r.apiFormat).content).trim().slice(0, 80)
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
