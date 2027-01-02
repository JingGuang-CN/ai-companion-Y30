# Model API protocols

**English** | [简体中文](model-api.zh-CN.md)

This reference covers the Electron/Cordis desktop and Android application. The legacy Rust/Tauri desktop retains its existing API contract. Setup instructions are in the [model API guide](../guides/model-api.md).

## Configuration

| Scope | Persisted field | Values and default |
| ----- | --------------- | ------------------ |
| Desktop `llm.json` | `apiFormat` | `chat-completions` (default), `responses` |
| Android `yoruprism_api` preferences / API profile overrides | `api_format` | Same values; missing or unknown values fall back to Chat Completions |
| Android independent vision preferences / API profile overrides | `vision_api_format` | Same values and fallback, independent of the main API |
| Android `yoruprism_params` preferences / parameter profile overrides | `aux_responses_max_tokens` | 4096 by default; 16–32000 tokens; applies only to F3 and `PlainLlm` callers using Responses |

Desktop `llm.view()` exposes `apiFormat` and `defaults.apiFormat`, and `llm.configure(patch)` accepts `apiFormat`. Unsupported values are rejected. The plugin identifier and IPC methods remain unchanged.

## Request and response mapping

| Behavior | Chat Completions | Responses |
| -------- | ---------------- | --------- |
| History | `messages` | `input` |
| User image | `image_url: { url, detail? }` | `input_image` with string `image_url` and optional `detail` |
| Text parts | `text` | `input_text` / assistant `output_text` |
| Tool schema | Nested `function` | Flat `function` tool, `strict: false` to preserve optional arguments |
| Tool request | `tool_calls` | `function_call` output items |
| Tool result | `role: tool` and `tool_call_id` | `function_call_output` and matching `call_id` |
| Output limit | `max_tokens` | `max_output_tokens` |
| Sampling / thinking | Existing request fields | Service defaults; no `temperature` or DeepSeek `thinking` field |
| Text result | `choices[0].message.content` | All message `output_text` and `refusal` parts |
| Usage | `prompt_tokens` / `completion_tokens` | `input_tokens` / `output_tokens` |
| OpenAI cache details | `prompt_tokens_details.cached_tokens` | `input_tokens_details.cached_tokens` |

Responses requests use `store: false` and request `reasoning.encrypted_content`. Original output items, including opaque reasoning, are replayed within the current tool loop with the matching results. They are not stored in conversation history, and requests do not depend on `previous_response_id`. Returned reasoning summaries can be displayed on Android; encrypted reasoning is never interpreted as display text.

Before protocol conversion, Android F3 and `PlainLlm` select `aux_responses_max_tokens` instead of their short Chat Completions output limits when using Responses. The adapter maps this budget to `max_output_tokens`, shared by reasoning and visible output. This parameter follows the existing parameter save/reset and conversation-profile snapshot behavior. Main chat, phone calls, and independent vision retain their existing output-limit behavior.

## Transport and failures

The desktop keeps its existing non-streaming JSON transport. Android main chat and phone calls accept Responses SSE events, including text/refusal deltas, reasoning text, and the final response. Main chat also accepts a JSON response when a gateway ignores the stream request. Vision and lightweight callers use JSON. Android's existing connection cancellation and idle-read timeout remain in effect.

Function calls become available only after `response.completed` supplies complete output. Failed, incomplete, malformed, or prematurely disconnected responses fail the request. Android reads Responses usage from the final response and records it through the existing usage pipeline. Responses does not send Chat Completions' `stream_options`; the stream usage preference remains specific to Chat Completions.

For auxiliary JSON calls, an `incomplete` response fails even if its partial text resembles a valid verdict. F3 returns `ok = false` without a day-type override; GATE treats the failed `PlainLlm` call as a conservative denial. Available usage is recorded before parsing, including exhausted budgets. These callers do not retry automatically or increase the budget without a configuration change.

Support covers text, image input, and existing custom function tools. Hosted tools, background/polling responses, audio input/output, and server-managed conversation state are outside this adapter. There is no automatic retry under a different protocol.

The wire format follows OpenAI's [migration guide](https://platform.openai.com/docs/guides/migrate-to-responses), [function calling guide](https://platform.openai.com/docs/guides/function-calling), [streaming guide](https://platform.openai.com/docs/guides/streaming-responses), and [reasoning budget guidance](https://developers.openai.com/api/docs/guides/reasoning). A compatible service may support a subset; its endpoint and model must support the selected format.
