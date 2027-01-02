export const API_FORMATS = ['chat-completions', 'responses']

export function endpointUrl(baseUrl, apiFormat) {
  const url = new URL(baseUrl)
  const basePath = url.pathname
    .replace(/\/+$/, '')
    .replace(/\/(?:chat\/completions|responses)$/, '')
  url.pathname = `${basePath}/${apiFormat === 'responses' ? 'responses' : 'chat/completions'}`
  return url.href
}

export function requestBody(messages, { model, tools = [], apiFormat, maxTokens } = {}) {
  if (apiFormat !== 'responses') {
    const body = {
      model,
      messages: messages.map((message) => {
        const entry = { role: message.role, content: message.content ?? '' }
        if (message.tool_calls) entry.tool_calls = message.tool_calls
        if (message.tool_call_id) entry.tool_call_id = message.tool_call_id
        return entry
      }),
      temperature: 0.3,
    }
    if (maxTokens) body.max_tokens = maxTokens
    if (tools.length) body.tools = tools.map((tool) => ({ type: 'function', function: tool }))
    return body
  }

  const input = []
  for (const message of messages) {
    if (message.role === 'tool') {
      input.push({
        type: 'function_call_output',
        call_id: message.tool_call_id,
        output: message.content ?? '',
      })
    } else if (message.responseOutput) {
      // Replay opaque reasoning and function items only within the current tool loop.
      input.push(...message.responseOutput)
    } else {
      if (message.content || !message.tool_calls?.length) {
        input.push({
          role: message.role,
          content: responseContent(message.content ?? '', message.role),
        })
      }
      for (const call of message.tool_calls || []) {
        input.push({
          type: 'function_call',
          call_id: call.id,
          name: call.function.name,
          arguments: call.function.arguments,
        })
      }
    }
  }
  const body = { model, input, store: false, include: ['reasoning.encrypted_content'] }
  if (maxTokens) body.max_output_tokens = maxTokens
  if (tools.length) body.tools = tools.map((tool) => ({ type: 'function', ...tool, strict: false }))
  return body
}

function responseContent(content, role) {
  if (!Array.isArray(content)) return content
  return content.map((part) => {
    if (part.type === 'text')
      return { type: role === 'assistant' ? 'output_text' : 'input_text', text: part.text }
    if (part.type === 'image_url') {
      const image = { type: 'input_image', image_url: part.image_url.url }
      if (part.image_url.detail) image.detail = part.image_url.detail
      return image
    }
    throw new Error(`Unsupported message content: ${part.type}`)
  })
}

export function responseMessage(payload, apiFormat) {
  if (payload.error) throw new Error(payload.error.message || 'Model API returned an error')
  if (apiFormat !== 'responses') {
    const message = payload.choices?.[0]?.message
    if (!message) throw new Error('模型接口返回里没有 choices[0].message')
    return { role: 'assistant', content: message.content ?? '', tool_calls: message.tool_calls }
  }
  if (payload.status && payload.status !== 'completed') {
    throw new Error(
      `Responses API: ${payload.status} (${payload.incomplete_details?.reason || 'no completed response'})`,
    )
  }
  if (!Array.isArray(payload.output)) throw new Error('Responses API returned no output array')
  let content = ''
  const toolCalls = []
  for (const entry of payload.output) {
    if (entry.type === 'message') {
      for (const part of entry.content || []) {
        if (part.type === 'output_text') content += part.text || ''
        if (part.type === 'refusal') content += part.refusal || ''
      }
    } else if (entry.type === 'function_call') {
      if (!entry.call_id || !entry.name || typeof entry.arguments !== 'string') {
        throw new Error('Responses API returned an invalid function call')
      }
      toolCalls.push({
        id: entry.call_id,
        type: 'function',
        function: { name: entry.name, arguments: entry.arguments },
      })
    }
  }
  if (!content && !toolCalls.length)
    throw new Error('Responses API returned no text or function calls')
  return {
    role: 'assistant',
    content,
    tool_calls: toolCalls.length ? toolCalls : undefined,
    responseOutput: payload.output,
  }
}
