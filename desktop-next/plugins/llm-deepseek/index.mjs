import fs from 'node:fs'
import path from 'node:path'
import { API_FORMATS, endpointUrl, requestBody, responseMessage } from './protocol.mjs'

const DEFAULT_BASE_URL = 'https://api.deepseek.com'
const DEFAULT_MODEL = 'deepseek-chat'
const MODEL_RE = /^[A-Za-z0-9._:/-]{1,80}$/

const trimTrailingSlash = (value) => String(value || '').replace(/\/+$/, '')

function maskKey(key) {
  if (!key) return ''
  return key.length <= 8 ? '••••••' : `${key.slice(0, 3)}…${key.slice(-4)}`
}

export default {
  name: 'llm-deepseek',
  apply(ctx, config = {}) {
    const configFile = path.join(config.dataDir || '.data', 'llm.json')
    let savedSettings = {}
    try {
      const rawSettings = JSON.parse(fs.readFileSync(configFile, 'utf8'))
      if (rawSettings && typeof rawSettings === 'object') {
        if (typeof rawSettings.baseUrl === 'string' && rawSettings.baseUrl)
          savedSettings.baseUrl = rawSettings.baseUrl
        if (typeof rawSettings.model === 'string' && rawSettings.model)
          savedSettings.model = rawSettings.model
        if (typeof rawSettings.apiKey === 'string' && rawSettings.apiKey)
          savedSettings.apiKey = rawSettings.apiKey
        if (API_FORMATS.includes(rawSettings.apiFormat))
          savedSettings.apiFormat = rawSettings.apiFormat
      }
    } catch {
      savedSettings = {}
    }

    const environmentKey = process.env.DEEPSEEK_API_KEY || ''

    const resolve = () => {
      const storedKey = (savedSettings.apiKey || '').trim()
      const apiKey = storedKey || environmentKey
      const baseUrl = trimTrailingSlash(
        savedSettings.baseUrl || process.env.DEEPSEEK_BASE_URL || DEFAULT_BASE_URL,
      )
      const model = savedSettings.model || process.env.DEEPSEEK_MODEL || DEFAULT_MODEL
      const keySource = storedKey ? 'saved' : environmentKey ? 'env' : 'none'
      const apiFormat = savedSettings.apiFormat || 'chat-completions'
      return { apiKey, baseUrl, model, keySource, apiFormat }
    }

    const save = () => {
      try {
        fs.mkdirSync(path.dirname(configFile), { recursive: true })
        fs.writeFileSync(configFile, JSON.stringify(savedSettings, null, 2), 'utf8')
      } catch (error) {
        console.error('[llm-deepseek] 写 llm.json 失败：', error)
      }
    }

    const view = () => {
      const resolved = resolve()
      return {
        mode: resolved.apiKey ? 'deepseek' : 'mock',
        model: resolved.model,
        baseUrl: resolved.baseUrl,
        apiFormat: resolved.apiFormat,
        hasKey: !!resolved.apiKey,
        keyHint: maskKey(resolved.apiKey),
        keySource: resolved.keySource,
        defaults: {
          baseUrl: DEFAULT_BASE_URL,
          model: DEFAULT_MODEL,
          apiFormat: 'chat-completions',
        },
      }
    }

    const configure = (patch = {}) => {
      if ('apiFormat' in patch) {
        if (!API_FORMATS.includes(patch.apiFormat)) throw new Error('不支持的 API 格式')
      }
      if ('baseUrl' in patch) {
        const baseUrl = trimTrailingSlash(String(patch.baseUrl ?? '').trim())
        if (baseUrl && !/^https?:\/\/[^\s]+$/i.test(baseUrl))
          throw new Error('Base URL 需要以 http:// 或 https:// 开头')
        if (baseUrl) savedSettings.baseUrl = baseUrl
        else delete savedSettings.baseUrl
      }
      if ('model' in patch) {
        const model = String(patch.model ?? '').trim()
        if (model && !MODEL_RE.test(model))
          throw new Error('模型名只能包含字母、数字和 . _ : / -（最多 80 字符）')
        if (model) savedSettings.model = model
        else delete savedSettings.model
      }
      if ('apiKey' in patch) {
        const apiKey = String(patch.apiKey ?? '').trim()
        if (apiKey) {
          if (apiKey.length < 8 || /\s/.test(apiKey))
            throw new Error('API Key 格式看起来不对（至少 8 位、不含空白）')
          savedSettings.apiKey = apiKey
        } else {
          delete savedSettings.apiKey
        }
      }
      if ('apiFormat' in patch) savedSettings.apiFormat = patch.apiFormat
      save()
      return view()
    }

    async function remote(messages, options = {}) {
      const resolved = resolve()
      if (!resolved.apiKey) throw new Error('未配置 API Key')
      const body = requestBody(messages, { ...resolved, tools: options.tools })

      const controller = new AbortController()
      const timer = setTimeout(() => controller.abort(), 30000)
      try {
        const response = await fetch(endpointUrl(resolved.baseUrl, resolved.apiFormat), {
          method: 'POST',
          headers: {
            'content-type': 'application/json',
            authorization: `Bearer ${resolved.apiKey}`,
          },
          body: JSON.stringify(body),
          signal: controller.signal,
        })
        const text = await response.text()
        if (!response.ok) {
          let detail = text.slice(0, 300)
          try {
            detail = JSON.parse(text)?.error?.message || detail
          } catch {}
          throw new Error(`模型接口返回 ${response.status}：${detail}`)
        }
        let payload
        try {
          payload = JSON.parse(text)
        } catch {
          throw new Error('模型接口返回的不是 JSON')
        }
        return responseMessage(payload, resolved.apiFormat)
      } catch (error) {
        if (error?.name === 'AbortError') throw new Error('模型接口超时（30s）')
        throw error
      } finally {
        clearTimeout(timer)
      }
    }

    function mock(messages, options = {}) {
      const tools = options.tools ?? []
      const lastMessage = messages[messages.length - 1]
      const canUseShell = tools.some((tool) => tool.name === 'shell_exec')

      if (lastMessage?.role === 'tool') {
        const toolOutput = String(lastMessage.content ?? '').trim()
        return {
          role: 'assistant',
          content: `工具跑完了，结果是：${toolOutput.length > 300 ? toolOutput.slice(0, 300) + '…' : toolOutput}`,
        }
      }

      const text = String(lastMessage?.content ?? '')
      if (/markdown|排版/i.test(text)) {
        const markdown = [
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
        return { role: 'assistant', content: markdown }
      }
      const commandMatch = text.match(/(?:执行|运行|跑一下|run)\s*[:：]?\s*(.+)$/i)
      let command = commandMatch ? commandMatch[1].trim() : null
      if (/语音|朗读|说句|读一下|\btts\b/i.test(text)) {
        return {
          role: 'assistant',
          content: `好呀，我用语音回你一句。\n<tts>你好呀，我在这儿呢，今天也请多关照。</tts>`,
        }
      }
      if (!command && /(版本|version)/i.test(text)) command = 'node --version'
      if (command && canUseShell) {
        return {
          role: 'assistant',
          content: null,
          tool_calls: [
            {
              id: `call_${Date.now()}`,
              type: 'function',
              function: { name: 'shell_exec', arguments: JSON.stringify({ cmd: command }) },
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
      const resolved = resolve()
      if (!resolved.apiKey) {
        return {
          ok: false,
          error: '未配置 API Key（当前是离线演示模式）',
          latencyMs: 0,
          model: resolved.model,
        }
      }
      const startedAt = Date.now()
      const controller = new AbortController()
      const timer = setTimeout(() => controller.abort(), 12000)
      try {
        const response = await fetch(endpointUrl(resolved.baseUrl, resolved.apiFormat), {
          method: 'POST',
          headers: {
            'content-type': 'application/json',
            authorization: `Bearer ${resolved.apiKey}`,
          },
          body: JSON.stringify(requestBody([{ role: 'user', content: 'ping' }], resolved)),
          signal: controller.signal,
        })
        const text = await response.text()
        if (!response.ok) {
          let detail = text.slice(0, 200)
          try {
            detail = JSON.parse(text)?.error?.message || detail
          } catch {}
          return {
            ok: false,
            status: response.status,
            latencyMs: Date.now() - startedAt,
            model: resolved.model,
            error: `接口返回 ${response.status}：${detail}`,
          }
        }
        const payload = JSON.parse(text)
        const reply = String(responseMessage(payload, resolved.apiFormat).content)
          .trim()
          .slice(0, 80)
        return {
          ok: true,
          status: response.status,
          latencyMs: Date.now() - startedAt,
          model: payload?.model || resolved.model,
          reply,
        }
      } catch (error) {
        return {
          ok: false,
          latencyMs: Date.now() - startedAt,
          model: resolved.model,
          error:
            error?.name === 'AbortError'
              ? '连接超时（12s）'
              : error?.cause?.code || error?.message || String(error),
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
      chat: (messages, options) =>
        resolve().apiKey ? remote(messages, options) : mock(messages, options),
    })
  },
}
