import assert from 'node:assert/strict'
import { once } from 'node:events'
import fs from 'node:fs/promises'
import http from 'node:http'
import os from 'node:os'
import path from 'node:path'
import test from 'node:test'
import { Context } from 'cordis'
import llmPlugin from '../plugins/llm-deepseek/index.mjs'
import agentPlugin from '../plugins/agent-loop/index.mjs'
import { endpointUrl, requestBody, responseMessage } from '../plugins/llm-deepseek/protocol.mjs'

const tool = {
  name: 'lookup',
  description: 'Find an item',
  parameters: { type: 'object', properties: { query: { type: 'string' } } },
}
const output = [
  { type: 'reasoning', id: 'rs_1', summary: [], encrypted_content: 'opaque-test-value' },
  {
    type: 'function_call',
    id: 'fc_1',
    call_id: 'call_1',
    name: 'lookup',
    arguments: '{"query":"hello"}',
  },
  { type: 'function_call', id: 'fc_2', call_id: 'call_2', name: 'lookup', arguments: '{}' },
]
const completed = (text) => ({
  status: 'completed',
  output: [{ type: 'message', role: 'assistant', content: [{ type: 'output_text', text }] }],
})

test('versioned base URLs and complete endpoints resolve without duplicate paths', () => {
  for (const base of [
    'https://example.com/v1/',
    'https://example.com/v1/responses',
    'https://example.com/v1/chat/completions/',
  ]) {
    assert.equal(endpointUrl(base, 'responses'), 'https://example.com/v1/responses')
    assert.equal(endpointUrl(base, 'chat-completions'), 'https://example.com/v1/chat/completions')
  }
  assert.equal(
    endpointUrl('https://example.com/proxy/v1?api-version=test', 'responses'),
    'https://example.com/proxy/v1/responses?api-version=test',
  )
})

test('Chat Completions retains its existing request and tool contract', () => {
  const messages = [{ role: 'user', content: 'hello' }]
  const body = requestBody(messages, { model: 'test-model', tools: [tool], maxTokens: 12 })
  assert.deepEqual(body.messages, messages)
  assert.deepEqual(body.tools, [{ type: 'function', function: tool }])
  assert.equal(body.max_tokens, 12)
  assert.equal(body.temperature, 0.3)
  assert.equal('input' in body, false)
})

test('Responses converts images, token limits and optional-argument tool schemas', () => {
  const body = requestBody(
    [
      {
        role: 'user',
        content: [
          { type: 'text', text: 'What is this?' },
          {
            type: 'image_url',
            image_url: { url: 'data:image/jpeg;base64,example', detail: 'low' },
          },
        ],
      },
    ],
    { model: 'test-model', apiFormat: 'responses', tools: [tool], maxTokens: 128 },
  )
  assert.deepEqual(body.input[0].content, [
    { type: 'input_text', text: 'What is this?' },
    { type: 'input_image', image_url: 'data:image/jpeg;base64,example', detail: 'low' },
  ])
  assert.deepEqual(body.tools, [{ type: 'function', ...tool, strict: false }])
  assert.equal(body.max_output_tokens, 128)
  assert.equal(body.store, false)
  assert.deepEqual(body.include, ['reasoning.encrypted_content'])
  for (const key of ['messages', 'max_tokens', 'temperature', 'thinking', 'previous_response_id'])
    assert.equal(key in body, false)
})

test('Responses replays output and matches multiple tool results by call_id', () => {
  const message = responseMessage({ status: 'completed', output }, 'responses')
  assert.deepEqual(
    message.tool_calls.map((call) => call.id),
    ['call_1', 'call_2'],
  )
  const body = requestBody(
    [
      message,
      { role: 'tool', tool_call_id: 'call_1', content: 'found' },
      { role: 'tool', tool_call_id: 'call_2', content: 'empty' },
    ],
    { apiFormat: 'responses' },
  )
  assert.deepEqual(body.input, [
    ...output,
    { type: 'function_call_output', call_id: 'call_1', output: 'found' },
    { type: 'function_call_output', call_id: 'call_2', output: 'empty' },
  ])
})

test('Responses reads all text parts and refusals', () => {
  const payload = completed('first')
  payload.output[0].content.push({ type: 'refusal', refusal: ' declined' })
  payload.output.push(...completed(' second').output)
  assert.equal(responseMessage(payload, 'responses').content, 'first declined second')
})

for (const payload of [
  { error: { message: 'quota exceeded' } },
  { status: 'incomplete', incomplete_details: { reason: 'max_output_tokens' }, output },
  { status: 'failed', output },
  { status: 'in_progress', output },
  { status: 'completed', output: [] },
  { status: 'completed', output: [{ type: 'function_call', name: 'lookup', arguments: '{}' }] },
]) {
  test(
    'failed or incomplete Responses output cannot reach a tool: ' +
      JSON.stringify(payload).slice(0, 70),
    () => {
      assert.throws(() => responseMessage(payload, 'responses'))
    },
  )
}

async function fixture(t, handle) {
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'yoruprism-llm-'))
  const server = http.createServer(async (request, response) => {
    let rawBody = ''
    for await (const chunk of request) rawBody += chunk
    try {
      const result = await handle(request, JSON.parse(rawBody))
      response.writeHead(result.status || 200, {
        'content-type': result.contentType || 'application/json',
      })
      response.end(typeof result.body === 'string' ? result.body : JSON.stringify(result.body))
    } catch (error) {
      response.writeHead(500)
      response.end(error.message)
    }
  })
  server.listen(0, '127.0.0.1')
  await once(server, 'listening')
  const ctx = new Context()
  const fiber = ctx.plugin(llmPlugin, { dataDir: directory })
  t.after(async () => {
    await fiber.dispose()
    server.closeAllConnections()
    await new Promise((resolve) => server.close(resolve))
    await fs.rm(directory, { recursive: true, force: true })
  })
  await new Promise((resolve) => setTimeout(resolve, 0))
  ctx.llm.configure({
    baseUrl: 'http://127.0.0.1:' + server.address().port + '/v1',
    apiKey: 'sk-local-test-key',
    model: 'test-model',
  })
  return { ctx, directory }
}

test('plugin settings persist format and keep keys masked; connectivity test validates the selected response', async (t) => {
  let reply = completed('pong')
  const { ctx, directory } = await fixture(t, (request, body) => {
    assert.equal(request.url, '/v1/responses')
    assert.equal(body.input[0].content, 'ping')
    assert.equal(request.headers.authorization, 'Bearer sk-local-test-key')
    return { body: reply }
  })
  assert.equal(ctx.llm.view().apiFormat, 'chat-completions')
  const view = ctx.llm.configure({ apiFormat: 'responses' })
  assert.equal(view.apiFormat, 'responses')
  assert.equal(JSON.stringify(view).includes('sk-local-test-key'), false)
  assert.equal(
    JSON.parse(await fs.readFile(path.join(directory, 'llm.json'), 'utf8')).apiFormat,
    'responses',
  )
  const reloaded = new Context()
  const reloadedFiber = reloaded.plugin(llmPlugin, { dataDir: directory })
  try {
    await new Promise((resolve) => setTimeout(resolve, 0))
    assert.equal(reloaded.llm.view().apiFormat, 'responses')
    assert.equal(reloaded.llm.view().model, 'test-model')
  } finally {
    await reloadedFiber.dispose()
  }
  assert.throws(() => ctx.llm.configure({ apiFormat: 'unknown' }))
  assert.equal((await ctx.llm.test()).reply, 'pong')
  reply = '<html>not an API</html>'
  assert.equal((await ctx.llm.test()).ok, false)
  reply = { status: 'incomplete', output: [] }
  assert.equal((await ctx.llm.test()).ok, false)
})

test('Responses works through the agent tool loop without persisting opaque output in conversation history', async (t) => {
  const requests = []
  const { ctx } = await fixture(t, (request, body) => {
    requests.push(body)
    assert.equal(request.url, '/v1/responses')
    return { body: requests.length === 1 ? { status: 'completed', output } : completed('finished') }
  })
  const history = []
  const calls = []
  ctx.provide('session', { history: () => history, append: (message) => history.push(message) })
  ctx.provide('tools', {
    list: () => [tool],
    call: async (toolName, toolArguments) => {
      calls.push({ name: toolName, args: toolArguments })
      return 'found'
    },
  })
  ctx.llm.configure({ apiFormat: 'responses' })
  ctx.plugin(agentPlugin)
  await new Promise((resolve) => setTimeout(resolve, 0))
  assert.equal((await ctx.chat.send('hello')).content, 'finished')
  assert.equal(calls.length, 2)
  assert.deepEqual(requests[1].input.slice(-5, -2), output)
  assert.deepEqual(
    requests[1].input.slice(-2).map((entry) => entry.call_id),
    ['call_1', 'call_2'],
  )
  assert.equal(JSON.stringify(history).includes('opaque-test-value'), false)
})

test('Chat Completions still uses the saved base and normalizes the assistant response', async (t) => {
  const { ctx } = await fixture(t, (request, body) => {
    assert.equal(request.url, '/v1/chat/completions')
    assert.equal(body.messages[0].content, 'hello')
    return { body: { choices: [{ message: { content: 'legacy reply' } }] } }
  })
  assert.equal((await ctx.llm.chat([{ role: 'user', content: 'hello' }])).content, 'legacy reply')
})

test('provider HTTP errors remain visible without triggering protocol fallback', async (t) => {
  let requests = 0
  const { ctx } = await fixture(t, () => {
    requests++
    return { status: 429, body: { error: { message: 'local test quota exceeded' } } }
  })
  ctx.llm.configure({ apiFormat: 'responses' })
  await assert.rejects(
    ctx.llm.chat([{ role: 'user', content: 'hello' }]),
    /429.*local test quota exceeded/,
  )
  assert.equal(requests, 1)
})
