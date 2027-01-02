const FALLBACK_SYSTEM =
  '你是 YoruPrism 桌面端的本地助手。用中文回答，使用 Markdown；不确定的事直接说明。'
const FALLBACK_TOOLS =
  '需要本机信息或执行操作时调用提供的工具（标准 function calling，参数为合法 JSON）；不要伪造工具输出；命令要单条、非交互、短小；有副作用的操作先征得同意；纯闲聊不要调用工具。'
const FALLBACK_ANCHOR =
  '当用户明确希望你长期记住某条信息时，可在回复里加入 %W^第三人称陈述^W%（以「用户」作主语，一次最多两条）；系统会摘除并写入长期记忆。'
const MAX_ROUNDS = 4

export default {
  name: 'agent-loop',
  inject: ['llm', 'session', 'tools'],
  apply(ctx) {
    ctx.provide('chat', {
      async send(text) {
        const trimmedText = String(text ?? '').trim()
        if (!trimmedText) throw new Error('消息为空')

        ctx.session.append({ role: 'user', content: trimmedText })

        const memoryService = ctx.get('memory')
        const promptsService = ctx.get('prompts')
        const ttsService = ctx.get('tts')

        const systemParts = promptsService?.get
          ? [
              promptsService.get('agent.system'),
              promptsService.get('agent.tools'),
              memoryService ? promptsService.get('memory.anchor') : '',
              ttsService?.voiceHint?.() || '',
            ]
          : [
              FALLBACK_SYSTEM,
              FALLBACK_TOOLS,
              memoryService ? FALLBACK_ANCHOR : '',
              ttsService?.voiceHint?.() || '',
            ]
        const shouldForceVoice = !!ttsService?.wantsVoice?.()
        if (shouldForceVoice) systemParts.push(ttsService.forcedHint?.() || '')
        const systemText = systemParts.filter((part) => part && String(part).trim()).join('\n\n')

        const messages = []
        if (systemText) messages.push({ role: 'system', content: systemText })
        for (const message of ctx.session.history()) {
          const entry = { role: message.role, content: message.content ?? '' }
          if (message.tool_calls) entry.tool_calls = message.tool_calls
          if (message.tool_call_id) entry.tool_call_id = message.tool_call_id
          messages.push(entry)
        }

        const steps = []

        if (memoryService?.recallForTurn) {
          try {
            const lastUserIndex = messages.map((entry) => entry.role).lastIndexOf('user')
            if (lastUserIndex >= 0) {
              const recalledMemory = await memoryService.recallForTurn(
                messages[lastUserIndex].content,
              )
              if (recalledMemory?.text)
                messages[lastUserIndex] = {
                  ...messages[lastUserIndex],
                  content: recalledMemory.text,
                }
            }
          } catch (error) {
            console.error('[agent-loop] 记忆召回失败（忽略）：', error?.message || error)
          }
        }

        let reply = null
        for (let round = 0; round < MAX_ROUNDS; round++) {
          const response = await ctx.llm.chat(messages, { tools: ctx.tools.list() })

          if (response.tool_calls?.length) {
            messages.push(response)
            for (const toolCall of response.tool_calls) {
              const toolName = toolCall.function?.name ?? 'unknown'
              const rawArguments = toolCall.function?.arguments ?? '{}'
              let toolOutput
              try {
                toolOutput = await ctx.tools.call(toolName, JSON.parse(rawArguments || '{}'))
              } catch (error) {
                toolOutput = `工具调用失败：${error.message}`
              }
              toolOutput = String(toolOutput)
              steps.push({
                tool: toolName,
                args: safeJson(rawArguments),
                output: toolOutput.slice(0, 500),
              })
              messages.push({ role: 'tool', tool_call_id: toolCall.id, content: toolOutput })
            }
            continue
          }

          reply = {
            role: 'assistant',
            content: response.content ?? '',
            steps: steps.length ? steps : undefined,
          }
          break
        }

        if (!reply) {
          reply = {
            role: 'assistant',
            content: '（已达到最大工具轮次，先停在这里）',
            steps: steps.length ? steps : undefined,
          }
        }
        if (memoryService?.ingestReply && reply.content) {
          try {
            reply.content = memoryService.ingestReply(reply.content)
          } catch (error) {
            console.error('[agent-loop] 记忆刻录失败（忽略）：', error?.message || error)
          }
        }
        if (ttsService?.stripMarkup) {
          let spoken = ''
          if (reply.content) {
            const stripped = ttsService.stripMarkup(reply.content)
            reply.content = stripped.content
            spoken = stripped.spoken
          }
          if (ttsService.enabled) {
            if (!spoken && shouldForceVoice) {
              try {
                spoken = await ttsService.pickSpokenPhrase({
                  userText: trimmedText,
                  replyText: reply.content,
                })
              } catch (error) {
                console.warn('[agent-loop] 补选语音失败（忽略）：', error?.message || error)
              }
            }
            if (spoken) {
              try {
                const voice = await ttsService.speak(spoken)
                if (voice?.audio) reply.voice = voice
              } catch (error) {
                console.warn(
                  '[agent-loop] 语音合成失败（忽略，降级纯文本）：',
                  error?.message || error,
                )
              }
            }
          }
        }
        ctx.session.append(reply)
        ctx.emit('chat.responded', { reply })
        if (memoryService?.afterReply) {
          Promise.resolve(
            memoryService.afterReply({
              userText: trimmedText,
              reply: reply.content,
              history: ctx.session.history(),
            }),
          ).catch((error) =>
            console.error('[agent-loop] 记忆后处理失败（忽略）：', error?.message || error),
          )
        }
        return reply
      },
    })
  },
}

function safeJson(rawText) {
  try {
    return JSON.parse(rawText)
  } catch {
    return rawText
  }
}
