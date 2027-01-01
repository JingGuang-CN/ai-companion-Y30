// agent-loop：提供 `chat` 服务，是「主路径也是一个普通插件」的示范。
// 它通过 inject 声明依赖 ['llm', 'session', 'tools']：
//   任一依赖加载 -> 自动激活；任一依赖卸载 -> 自动等待，提供者恢复后自动重新激活。
// prompts 插件不可用时的兜底（正式文本在 plugins/prompts 的内置目录里，可被用户自定义）
const FALLBACK_SYSTEM = '你是 Y30 桌面端的本地助手。用中文回答，使用 Markdown；不确定的事直接说明。'
const FALLBACK_TOOLS = '需要本机信息或执行操作时调用提供的工具（标准 function calling，参数为合法 JSON）；不要伪造工具输出；命令要单条、非交互、短小；有副作用的操作先征得同意；纯闲聊不要调用工具。'
const FALLBACK_ANCHOR = '当用户明确希望你长期记住某条信息时，可在回复里加入 %W^第三人称陈述^W%（以「用户」作主语，一次最多两条）；系统会摘除并写入长期记忆。'
const MAX_ROUNDS = 4

export default {
  name: 'agent-loop',
  inject: ['llm', 'session', 'tools'],
  apply(ctx) {
    ctx.provide('chat', {
      async send(text) {
        const clean = String(text ?? '').trim()
        if (!clean) throw new Error('消息为空')

        ctx.session.append({ role: 'user', content: clean })

        // 可选软依赖：向量记忆（召回注入 / 锚点刻录 / 提取总结）+ 语音合成（<tts> 标签 / 概率闸门 / 语音消息）
        const memory = ctx.get('memory')
        const prompts = ctx.get('prompts')
        const tts = ctx.get('tts')

        // 系统提示词由 prompts 插件提供（用户可自定义）：身份与总则 + 工具调用规则 +（有记忆时）记忆刻录协议 +（语音开启时）语音能力
        const systemParts = prompts?.get
          ? [prompts.get('agent.system'), prompts.get('agent.tools'), memory ? prompts.get('memory.anchor') : '', tts?.voiceHint?.() || '']
          : [FALLBACK_SYSTEM, FALLBACK_TOOLS, memory ? FALLBACK_ANCHOR : '', tts?.voiceHint?.() || '']
        // 概率闸门：真实模型模式下按 voiceProb 抽签，命中则本轮要求模型必须带一条 <tts> 语音消息
        const forcedVoice = !!tts?.wantsVoice?.()
        if (forcedVoice) systemParts.push(tts.forcedHint?.() || '')
        const systemText = systemParts
          .filter((s) => s && String(s).trim())
          .join('\n\n')

        const messages = []
        if (systemText) messages.push({ role: 'system', content: systemText })
        for (const m of ctx.session.history()) {
          const item = { role: m.role, content: m.content ?? '' }
          if (m.tool_calls) item.tool_calls = m.tool_calls
          if (m.tool_call_id) item.tool_call_id = m.tool_call_id
          messages.push(item)
        }

        const steps = []

        // 向量记忆（可选软依赖）：命中则把「已知相关记忆」包进最近一条用户消息，并确认命中加权
        if (memory?.recallForTurn) {
          try {
            const lastUser = messages.map((m) => m.role).lastIndexOf('user')
            if (lastUser >= 0) {
              const recalled = await memory.recallForTurn(messages[lastUser].content)
              if (recalled?.text) messages[lastUser] = { ...messages[lastUser], content: recalled.text }
            }
          } catch (err) {
            console.error('[agent-loop] 记忆召回失败（忽略）：', err?.message || err)
          }
        }

        let reply = null
        for (let round = 0; round < MAX_ROUNDS; round++) {
          const res = await ctx.llm.chat(messages, { tools: ctx.tools.list() })

          if (res.tool_calls?.length) {
            messages.push({ role: 'assistant', content: res.content ?? '', tool_calls: res.tool_calls })
            for (const tc of res.tool_calls) {
              const name = tc.function?.name ?? 'unknown'
              const rawArgs = tc.function?.arguments ?? '{}'
              let output
              try {
                output = await ctx.tools.call(name, JSON.parse(rawArgs || '{}'))
              } catch (err) {
                output = `工具调用失败：${err.message}`
              }
              output = String(output)
              steps.push({ tool: name, args: safeJson(rawArgs), output: output.slice(0, 500) })
              messages.push({ role: 'tool', tool_call_id: tc.id, content: output })
            }
            continue
          }

          reply = { role: 'assistant', content: res.content ?? '', steps: steps.length ? steps : undefined }
          break
        }

        if (!reply) {
          reply = { role: 'assistant', content: '（已达到最大工具轮次，先停在这里）', steps: steps.length ? steps : undefined }
        }
        // 意图刻录：%W^…^W% 由记忆插件摘除并写入，气泡只展示干净正文
        if (memory?.ingestReply && reply.content) {
          try {
            reply.content = memory.ingestReply(reply.content)
          } catch (err) {
            console.error('[agent-loop] 记忆刻录失败（忽略）：', err?.message || err)
          }
        }
        // 语音：剥离 <tts>…</tts>（总闸关也剥离，标签不上屏）；有朗读内容或闸门命中时合成一条语音随回复落库
        if (tts?.stripMarkup) {
          let spoken = ''
          if (reply.content) {
            const stripped = tts.stripMarkup(reply.content)
            reply.content = stripped.content
            spoken = stripped.spoken
          }
          if (tts.enabled) {
            if (!spoken && forcedVoice) {
              try {
                spoken = await tts.pickSpokenPhrase({ userText: clean, replyText: reply.content })
              } catch (err) {
                console.warn('[agent-loop] 补选语音失败（忽略）：', err?.message || err)
              }
            }
            if (spoken) {
              try {
                const voice = await tts.speak(spoken)
                if (voice?.audio) reply.voice = voice
              } catch (err) {
                console.warn('[agent-loop] 语音合成失败（忽略，降级纯文本）：', err?.message || err)
              }
            }
          }
        }
        ctx.session.append(reply)
        ctx.emit('chat.responded', { reply })
        // 回复落库后异步做即时事实提取 / 周期总结（只在真实模型模式发请求）
        if (memory?.afterReply) {
          Promise.resolve(memory.afterReply({ userText: clean, reply: reply.content, history: ctx.session.history() })).catch((err) =>
            console.error('[agent-loop] 记忆后处理失败（忽略）：', err?.message || err),
          )
        }
        return reply
      },
    })
  },
}

function safeJson(raw) {
  try {
    return JSON.parse(raw)
  } catch {
    return raw
  }
}
