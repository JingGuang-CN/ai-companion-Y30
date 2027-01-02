# 文档索引

[English](README.md) | **简体中文**

从[项目概览](../README.zh-CN.md)、[开发指南](guides/development.zh-CN.md)、[架构说明](architecture.zh-CN.md)和[贡献规范](../CONTRIBUTING.zh-CN.md)开始阅读。这些入口均提供独立的中英文版本。

使用指南说明环境配置与操作流程，参考文档说明接口与配置项，设计文档说明实现意图与提案。旧插件文档适用于 Rust/Tauri 宿主；Cordis 插件行为见 Electron 运行时参考。以下文档除特别标注外均为简体中文。

## 使用指南

- [模型 API 配置](guides/model-api.zh-CN.md)：桌面端与 Android 的 Chat Completions、Responses 接入，提供中英文版本。
- [开发指南](guides/development.zh-CN.md)：构建命令、运行配置、模型资源与验证，提供中英文版本。
- [参数与对话档案](guides/conversation-profiles.zh-CN.md)：Android 对话档案配置与使用流程。
- [旧版 AI Chat 插件快速开始](guides/legacy-ai-chat-quickstart.md)：Rust 宿主插件的配置方法。

## 功能与接口参考

- [模型 API 协议](reference/model-api.zh-CN.md)：配置字段、协议映射、流式及失败处理，提供中英文版本。
- [内置提示词清单](reference/builtin-prompts.zh-CN.md)
- [Electron 桌面运行时](reference/desktop-runtime.zh-CN.md)
- [旧版 AI Chat 插件](reference/legacy-ai-chat-plugin.md)
- [旧版 Needle AI 插件](reference/legacy-needle-ai-plugin.md)
- [旧版插件开发指南](reference/legacy-plugin-development.zh-CN.md)
- [Android 提示词 Key 全表](reference/prompt-keys.zh-CN.md)

## 设计说明

- [对话档案 v2 数据模型](design/conversation-profile-v2.zh-CN.md)
- [Factor QI：回复概率模型](design/factor-qi.zh-CN.md)
- [主动消息的概率门与模型门](design/heartbeat-gates.zh-CN.md)
- [心跳调度与主动消息设计 v2](design/heartbeat-v2.zh-CN.md)
- [注入式模块架构](design/injected-modules.zh-CN.md)
- [旧版插件运行机制与扩展计划](design/legacy-plugin-runtime.zh-CN.md)

设计提案的实现状态在对应文档中标明；设计描述本身不代表功能已经实现。

## 历史归档

[归档索引](archive/README.md)收录早期报告、规划、桌面端手册与参考代码。归档文档中的“当前状态”仅指其记录时的版本；现行行为应结合维护中的指南与对应实现确认。
