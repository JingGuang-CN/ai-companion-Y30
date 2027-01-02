# 模型 API 协议

[English](model-api.md) | **简体中文**

本参考适用于 Electron/Cordis 桌面端与 Android。旧版 Rust/Tauri 桌面端保留现有接口约定。操作说明见[模型 API 配置指南](../guides/model-api.zh-CN.md)。

## 配置

| 范围 | 持久化字段 | 取值与默认值 |
| ---- | ---------- | ------------ |
| 桌面端 `llm.json` | `apiFormat` | `chat-completions`（默认）、`responses` |
| Android `yoruprism_api` 偏好设置及 API 档案覆盖 | `api_format` | 同上；缺失或未知值回落到 Chat Completions |
| Android 独立视觉偏好设置及 API 档案覆盖 | `vision_api_format` | 同上，与主 API 独立 |
| Android `yoruprism_params` 偏好设置及参数档案覆盖 | `aux_responses_max_tokens` | 默认 4096，范围 16–32000 token；仅用于 Responses 格式的 F3 与 `PlainLlm` 调用 |

桌面端 `llm.view()` 暴露 `apiFormat`、`defaults.apiFormat`，`llm.configure(patch)` 接受 `apiFormat` 并拒绝不支持的值。插件标识与 IPC 方法不变。

## 请求与响应映射

| 行为 | Chat Completions | Responses |
| ---- | ---------------- | --------- |
| 历史消息 | `messages` | `input` |
| 用户图片 | `image_url: { url, detail? }` | `input_image`，字符串 `image_url` 和可选 `detail` |
| 文本分块 | `text` | `input_text` / assistant 的 `output_text` |
| 工具定义 | 嵌套 `function` | 平铺的 `function` 工具，使用 `strict: false` 保留可选参数语义 |
| 工具调用 | `tool_calls` | 输出中的 `function_call` 项 |
| 工具回填 | `role: tool`、`tool_call_id` | `function_call_output`、对应的 `call_id` |
| 输出上限 | `max_tokens` | `max_output_tokens` |
| 随机度与思考 | 保留现有字段 | 使用服务端默认值，不发送 `temperature` 或 DeepSeek 的 `thinking` 字段 |
| 正文 | `choices[0].message.content` | 所有消息的 `output_text` 与 `refusal` 分块 |
| 用量 | `prompt_tokens` / `completion_tokens` | `input_tokens` / `output_tokens` |
| OpenAI 缓存明细 | `prompt_tokens_details.cached_tokens` | `input_tokens_details.cached_tokens` |

Responses 请求设置 `store: false`，并请求 `reasoning.encrypted_content`。在当前工具循环内，将原始输出项（包括不透明推理数据）与对应工具结果一起原样回传；它们不会写入对话历史，也不依赖 `previous_response_id`。Android 可显示服务端返回的推理摘要，加密推理不会被当作正文解读。

使用 Responses 时，Android F3 与 `PlainLlm` 在协议转换前选择 `aux_responses_max_tokens`，不再沿用 Chat Completions 的短输出上限。适配器将其映射为 `max_output_tokens`，由推理与可见正文共同占用。该参数沿用现有参数的保存、恢复默认与对话档案快照机制。主聊天、通话和独立视觉保留各自现有的输出上限行为。

## 传输与失败处理

桌面端保留非流式 JSON 请求。Android 主聊天与通话支持 Responses SSE，包括文本与拒绝分片、推理文本和最终响应。主聊天也接受忽略流式参数的网关返回 JSON。视觉与轻量用途使用 JSON。连接取消和静默读取超时沿用现有机制。

只有 `response.completed` 给出完整输出后，工具调用才交给执行层。失败、未完成、格式错误或过早断开的响应会使请求失败。Android 从最终响应读取 Responses 用量，交给既有记账流程。Responses 不发送 Chat Completions 的 `stream_options`；流式用量开关仅作用于 Chat Completions。

辅助 JSON 调用返回 `incomplete` 时，即使部分正文看起来是有效结论，也按失败处理。F3 返回 `ok = false`，不产生日期类型覆盖；模型门将失败的 `PlainLlm` 调用按保守判否处理。服务端返回的用量在解析前记账，预算耗尽也不例外。这些调用不会自动重试，也不会在未修改配置的情况下自行提高预算。

支持范围为文本、图片输入及现有自定义函数工具。不包含托管工具、后台轮询响应、音频输入输出和服务端托管会话。不会失败后自动换协议重试。

协议依据 OpenAI 的[迁移指南](https://platform.openai.com/docs/guides/migrate-to-responses)、[函数调用指南](https://platform.openai.com/docs/guides/function-calling)、[流式指南](https://platform.openai.com/docs/guides/streaming-responses)及[推理预算说明](https://developers.openai.com/api/docs/guides/reasoning)。兼容服务可能只实现其中一部分，需要确保接口和模型支持所选格式。
