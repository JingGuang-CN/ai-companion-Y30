# Documentation

**English** | [简体中文](README.zh-CN.md)

Start with the [project overview](../README.md), [development guide](guides/development.md), [architecture](architecture.md), and [contributing guidelines](../CONTRIBUTING.md). These entry points are available in English and Simplified Chinese.

Guides describe setup and usage; references describe interfaces and configuration; designs describe implementation intent and proposals. Legacy plugin documents apply to the Rust/Tauri host. Cordis plugin behavior is documented separately in the Electron runtime reference. Documents linked below are in Simplified Chinese unless indicated otherwise.

## Guides

- [Model API setup](guides/model-api.md) — Chat Completions and Responses settings for desktop and Android; available in both languages.
- [Development](guides/development.md) — build commands, runtime configuration, model resources, and validation; available in both languages.
- [Conversation profiles](guides/conversation-profiles.zh-CN.md) — Android profile configuration and workflow.
- [Legacy AI Chat quick start](guides/legacy-ai-chat-quickstart.md) — setup for the Rust host plugin.

## Reference

- [Model API protocols](reference/model-api.md) — configuration fields, wire mappings, streaming, and failures; available in both languages.
- [Built-in prompts](reference/builtin-prompts.zh-CN.md)
- [Electron desktop runtime](reference/desktop-runtime.zh-CN.md)
- [Legacy AI Chat plugin](reference/legacy-ai-chat-plugin.md)
- [Legacy Needle AI plugin](reference/legacy-needle-ai-plugin.md)
- [Legacy plugin development](reference/legacy-plugin-development.zh-CN.md)
- [Android prompt keys](reference/prompt-keys.zh-CN.md)

## Design

- [Conversation profiles v2: data model](design/conversation-profile-v2.zh-CN.md)
- [Factor QI: reply probability model](design/factor-qi.zh-CN.md)
- [Proactive messages: probability and model gates](design/heartbeat-gates.zh-CN.md)
- [Heartbeat scheduling and proactive messages v2](design/heartbeat-v2.zh-CN.md)
- [Injected module architecture](design/injected-modules.zh-CN.md)
- [Legacy plugin runtime and extension plans](design/legacy-plugin-runtime.zh-CN.md)

Design proposals are identified in their respective documents and do not establish that a feature is implemented.

## Archive

The [archive index](archive/README.md) contains earlier reports, plans, desktop manuals, and reference snippets. Statements about “current” behavior in archived documents refer to their recorded versions. Use maintained guides and the relevant implementation to determine present behavior.
