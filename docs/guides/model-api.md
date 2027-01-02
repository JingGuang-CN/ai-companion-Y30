# Model API setup

**English** | [简体中文](model-api.zh-CN.md)

The Electron desktop and Android application support Chat Completions and Responses. Choose the format supported by your provider and model. Existing configurations default to Chat Completions; updating the application does not change their format, key, or model.

## Electron desktop

1. Open **API settings** and choose **API format → Responses**.
2. Enter a versioned base URL such as `https://api.openai.com/v1`, the provider's model name, and your API key. A complete endpoint is also accepted.
3. Save the configuration, then use **Test connection**. The test uses saved settings.

The desktop appends `/responses` or `/chat/completions` according to the format. If the supplied URL already ends in either endpoint, that suffix is replaced rather than duplicated. Provider-specific prefixes and query parameters remain intact; a missing `/v1` is not inferred. For example, a base of `https://example.com/proxy/v1` becomes `https://example.com/proxy/v1/responses`.

Settings are saved in `llm.json` under the data directory. The renderer receives a masked key. Leaving the key field empty preserves the saved key; **Clear key** removes it. With no saved or environment key, the desktop uses its existing offline demonstration.

## Android

1. Open **设置 → API 配置** and choose **API 格式 → Responses**.
2. Enter the **complete** endpoint, such as `https://api.openai.com/v1/responses`, and the model name and key. Save and enable the configuration.
3. If using the separate image recognition model, select its **图片识别 API 格式** and complete endpoint independently.

Android sends the configured URL unchanged. Changing the format does not rewrite the URL. Chat Completions endpoints must therefore end at the provider's chat route, and Responses endpoints at its Responses route.

Main chat, inline images, phone calls, heartbeat judgments, memory extraction, character judgments, speech text selection, and script questions follow the main API format. Auxiliary model names still use the main endpoint, key, and format; select models that support that same API. The separate vision configuration has its own format. Conversation profile snapshots include both formats; older snapshots inherit the global format until overridden.

Responses uses the service's default sampling and reasoning settings. Android's temperature and DeepSeek thinking controls apply to Chat Completions. The configured output limit still applies to Responses, including reasoning tokens where the provider counts them. Increase it if the service reports an incomplete response due to `max_output_tokens`.

For F3 and lightweight auxiliary calls, open **设置 → 参数调整 → 辅助调用 → Responses 辅助调用输出上限**. This separate Responses budget defaults to 4096 tokens, accepts 16–32000, and includes reasoning as well as final text. It covers F3, GATE judgment/message generation, memory, character judgments, speech text selection, and script questions. The main chat output limit does not change it. If `max_output_tokens` is exhausted, increase this auxiliary budget; larger limits can increase latency and cost. An incomplete F3 result is skipped, and an incomplete GATE result conservatively denies sending. Neither retries automatically. Chat Completions retains each caller's existing limit, including 60 tokens for F3 and 80 for GATE judgment.

## Troubleshooting

- A 404 or HTML response usually requires checking the provider's API URL and selected format.
- A failed connection test shows the provider error or invalid response. Check the saved key, model, endpoint, and selected format before retrying.
- An incomplete or disconnected Responses stream is reported as a failure. Partial function calls are not executed.
- Token statistics require usage returned by the provider. Missing counters are not estimated.

See the [protocol reference](../reference/model-api.md) for mappings and supported behavior, and [development guide](development.md) for tests and platform prerequisites. Real service behavior requires a user-configured endpoint and key.
