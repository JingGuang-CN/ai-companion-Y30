# 模型 API 配置

[English](model-api.md) | **简体中文**

Electron 桌面端与 Android 支持 Chat Completions、Responses 两种格式。请按服务商及模型的实际支持情况选择。已有配置默认继续使用 Chat Completions；升级不会修改其格式、密钥或模型。

## Electron 桌面端

1. 打开 **API 设置**，将 **API 格式**设为 **Responses**。
2. 填写带版本号的 Base URL，例如 `https://api.openai.com/v1`，以及服务商提供的模型名和 API Key。也可填写完整接口地址。
3. 保存后点击**测试连接**。测试使用已经保存的配置。

桌面端根据所选格式拼接 `/responses` 或 `/chat/completions`。如果地址已经包含这两个接口后缀之一，则替换后缀，避免重复拼接。服务商自定义前缀和查询参数会保留；不会猜测或补上缺失的 `/v1`。例如，`https://example.com/proxy/v1` 会对应 `https://example.com/proxy/v1/responses`。

配置保存在数据目录的 `llm.json` 中，界面仅接收密钥掩码。密钥输入框留空会保留已有密钥，**清除 Key**会删除已保存的密钥。保存值和环境变量都没有密钥时，桌面端继续使用离线演示。

## Android

1. 打开**设置 → API 配置**，将 **API 格式**设为 **Responses**。
2. 填写**完整**接口地址，例如 `https://api.openai.com/v1/responses`，以及模型名和密钥，保存并启用。
3. 使用独立图片识别模型时，单独设置它的**图片识别 API 格式**和完整接口地址。

Android 原样使用填写的地址。切换格式不会改写 URL，因此 Chat Completions 应填写服务商的聊天接口，Responses 应填写对应的 Responses 接口。

主聊天、图片直通、电话、心跳判断、记忆提取、角色裁决、语音文本补选和脚本问答统一跟随主 API 格式。辅助用途只替换模型名，仍共用主接口地址、密钥和格式，因此应选择支持同一种 API 的模型。独立视觉配置使用自己的格式。对话档案快照包含两种格式；旧快照未覆盖的新字段继续继承全局配置。

Responses 使用服务端默认的采样与推理设置。Android 的随机度和 DeepSeek 思考控制作用于 Chat Completions。输出上限仍对 Responses 生效；服务商计入推理 token 时，它们也占用该上限。如果提示因 `max_output_tokens` 未完成，请提高输出上限。

F3 和轻量辅助调用请调整**设置 → 参数调整 → 辅助调用 → Responses 辅助调用输出上限**。这份独立的 Responses 预算默认 4096 token，范围 16–32000，包含推理与最终正文，适用于 F3、模型门判断与主动消息生成、记忆、角色裁决、语音文本补选及脚本问答。主聊天输出上限不会改变它。如果因 `max_output_tokens` 耗尽而未完成，请提高这项辅助预算；更高的上限可能增加耗时与费用。未完成时 F3 跳过本轮，模型门保守判否，均不自动重试。Chat Completions 保留各调用原有上限，包括 F3 的 60 token 和模型门判断的 80 token。

## 常见问题

- 返回 404 或网页时，优先检查服务商 API 地址与所选格式。
- 连接测试失败会显示服务商错误或响应格式问题。重试前检查已保存的密钥、模型、接口和格式。
- Responses 流中断或返回未完成状态时会报告失败，不会执行尚未完整返回的工具调用。
- Token 仪表盘依赖服务端实际返回的用量，缺少计量时不会估算补齐。

字段映射与支持范围见[协议参考](../reference/model-api.zh-CN.md)，测试命令和平台依赖见[开发指南](development.zh-CN.md)。真实服务仍需使用自己配置的接口和密钥验证。
