# Y30 — 手机上的 AI 伴侣

Y30 是一个本地优先的 AI 伴侣项目：**Android 主端**负责聊天、语音、看图、工具调用与角色情绪；**桌面端**（Rust host/内核 + React 前端 + Tauri Shell + Electron 重写版）先把"宿主 + 插件"那套能力跑通。两端共享同一份插件/提示词/角色设计。

> 早期开发中的个人项目，接口与存储结构仍在变动，不保证向后兼容。

## 仓库结构

| 路径 | 说明 |
|---|---|
| `android/` | Android 主端（Kotlin + Jetpack Compose，minSdk 26 / targetSdk 35） |
| `android/vmem/` | 本地向量记忆模块（ONNX embedding + Room，独立 APK/服务） |
| `host/` | Rust 宿主进程：NDJSON-RPC over stdio、插件运行时、持久化/快照/回收站 |
| `core/` | Rust 内核（纯 std、零依赖），被 host 以 workspace 路径依赖 |
| `shell/` | Tauri Shell（Rust + 配置） |
| `frontend/` | React + Vite 前端（Tauri 用） |
| `desktop-next/` | 桌面端重写版：Electron 外壳 + Cordis 运行时，全部能力插件化 |
| `docs/` | 设计文档、架构说明、工作流程 |
| `scripts/`、`samples/`、`ext/` | 脚本、样例与扩展 |
| `y30-v1.0.0/`、`ai-companion-Y30设计样本/` | 早期版本与设计留档 |
| 根目录 `*.md` | 阶段总结、心跳设计、远程渲染方案等长文 |

## Android 主端要点

- **聊天主循环**：发送 → 历史裁剪 → 组装请求（system + 本轮状态块）→ 模型回复 → 收尾旁支（L3 情绪裁决 / 即时记忆提取 / 周期总结）
  - 历史裁剪走 `net/TokenScheduler.kt` 的锚定窗口（条数 + token 预算双闸，成块腾窗口，保住前缀缓存）
  - 每轮会变的内容（情绪正文、通知摘要、图片索引、当前时间）拼在最后一条 user 消息末尾，不进 system，同样是为了前缀缓存
- **工具调用**：`tools/` 下 33 个内置工具（文件、读屏/操作、应用管理、通知、通话、脚本、记忆等），同轮多轮循环上限 `tool_rounds`
- **角色系统**：`domain/character/` 维护 26 个变量，L3 根据每轮对话裁决增减（默认关）
- **语音**：本地 sherpa-onnx TTS/ASR；`<tts>` 标签由 `net/SpokenPhrase.kt` 本地识别，漏标签时从正文提取首句
- **记忆**：向量记忆（vmem）+ 事实提取 + 周期总结，带 `%W^…^W%` 意图刻录
- **图片**：发送时视觉首看生成速览；主模型通过 `inspect_image` 工具按需复查细节

## 桌面端要点

- `host/` 通过 stdio 的 NDJSON-RPC 与前端/壳通信，`core/` 提供插件模型与内核能力
- `desktop-next/` 是后续方向：薄 Electron 壳 + 单 Cordis 运行时，`plugins/` 下有 `agent-loop`、`llm-deepseek`、`prompts`、`session-store`、`tools-shell`、`tts`、`ui-bridge`、`vector-memory` 等插件

## 构建

### Android

需要 JDK 17、Android SDK 35、Gradle 8.14.x（仓库不含 gradle wrapper jar）。在 `android/` 下：

```
gradle :app:compileDebugKotlin
gradle :app:assembleDebug
gradle :vmem:assembleDebug
```

**需要自备的文件**（体积原因未入库）：

- `android/app/src/main/assets/sherpa-asr-zh_en/`：sherpa-onnx 中文 ASR 模型（`encoder-*.int8.onnx`、`decoder-*.onnx`、`joiner-*.int8.onnx`、`tokens.txt`）
- `android/app/src/main/assets/sherpa-tts-zh_en/`：sherpa-onnx 中文 TTS 模型（`model.onnx` + `tokens.txt`、`lexicon.txt`、`dict/`、`*.fst`）
- `android/app/src/main/assets/vmem/onnx/model.onnx`：向量记忆用的 embedding 模型（词表 `tokenizer.json` 已随仓库提供）
- `android/vmem/src/main/assets/vmem/onnx/model.onnx`：同上（vmem 模块独立打包用）
- `android/app/libs/sherpa-onnx-nort.aar`：sherpa-onnx Android AAR（已剔除自带的 `libonnxruntime.so`，与 `onnxruntime-android` 共用）

缺少这些文件时，Kotlin 代码仍可编译，但语音/记忆相关功能不可用或会在运行时缺资源。

### 桌面端

```
# Rust 宿主 / 内核 / 壳
cd core && cargo build
cd host && cargo build
cd shell && cargo build

# 前端（Tauri）
cd frontend && npm install && npm run build

# desktop-next
cd desktop-next && npm install && npm run dev / npm run build
```

## 文档

- `docs/00-当前状态.md`：当前进度总览
- `docs/提示词架构-简化版.md`：提示词系统（现行：三条规则、请求结构、入口函数、文件地图）
- `docs/内置提示词清单.md`、`docs/提示词-key-全表.md`：改造前的提示词清单（已废弃，仅存档）
- `docs/参数与对话档案-工作流程.md`、`docs/对话档案-v2-数据模型.md`：对话与参数流程
- `docs/心跳重设计-v2.md`：心跳与主动消息设计
- `docs/插件开发指南.md`、`docs/插件系统运行原理与拓展路线.md`：插件系统

## 说明

- 仓库**不包含**任何 API Key、账号配置、聊天记录或设备数据；密钥在应用设置里自行填写。
- 模型权重、`.aar`、APK、构建产物与本地数据不入库（见 `.gitignore`）。
- `docs/` 与根目录长文中保留了项目过程中的设计取舍与问题记录，仅作参考。
