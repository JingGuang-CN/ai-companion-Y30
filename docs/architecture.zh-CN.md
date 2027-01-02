# 架构说明

[English](architecture.md) | **简体中文**

YoruPrism 包含 Android 伴侣应用、Electron 桌面应用，以及旧版 Rust/Tauri 桌面实现。角色、情绪、关系状态与主动互动属于产品概念，运行时组件通过明确的状态、配置与模型输入表达这些概念。

## 应用边界

各应用使用独立的运行时与持久化格式。Android 共享源码分别编译进两个 APK，不代表共享数据库，也不构成跨平台插件 ABI。

```mermaid
flowchart TB
  subgraph Android["Android 应用"]
    App["伴侣应用 APK"] --> Domain["对话与角色领域"]
    Domain --> AppDB[("应用 Room 数据库")]
    Shared["共享记忆源码"] -. "编译到" .-> App
    Shared -. "编译到" .-> Vmem["记忆应用 APK 与 AIDL 服务"]
    Vmem --> MemoryDB[("记忆 Room 数据库")]
  end
  subgraph Desktop["Electron 桌面端"]
    Vue["Vue 渲染进程"] --> IPC["Preload 与 Electron IPC"]
    IPC --> Cordis["Cordis 插件运行时"]
    Cordis --> DesktopData[("本地 JSON 与音频文件")]
  end
  subgraph Legacy["旧版桌面端"]
    Frontend["React 前端"] --> Tauri["Tauri 外壳"]
    Tauri --> Host["基于 stdio 的 Rust 宿主"]
    Host --> Core["所有权与生命周期内核"]
    Host --> LegacyData[("宿主管理的持久化数据")]
  end
```

| 应用栈     | 应用入口                                  | 组件组织                             | 持久化                      |
| ---------- | ----------------------------------------- | ------------------------------------ | --------------------------- |
| Android    | `MainActivity` 与 `YoruPrismApp`                | Compose、ViewModel、领域与设备服务   | Room 与 SharedPreferences   |
| Electron   | `desktop-next/electron/main.cjs`          | Electron IPC 与 Cordis 上下文        | JSON 配置、会话、向量与音频 |
| 旧版桌面端 | `shell/src/main.rs` 与 `host/src/main.rs` | Tauri 命令与基于 stdio 的 NDJSON-RPC | 宿主管理的文件与快照        |

## Electron 组件组织

`runtime/host.mjs` 发现插件入口模块、创建 Cordis 组件、路由请求并发布状态。`package.json` 提供展示元数据，`index.mjs` 提供组件实现。必需服务使用 Cordis 依赖注入，可选服务在需要时解析。

```mermaid
flowchart LR
  Renderer["Vue 页面"] --> Preload["Preload 接口白名单"]
  Preload --> Main["Electron IPC 处理器"]
  Main --> Runtime["Cordis 宿主"]
  Runtime --> Agent["agent-loop / chat 服务"]
  Agent -->|必需| LLM["llm-deepseek / llm"]
  Agent -->|必需| Session["session-store / session"]
  Agent -->|必需| Tools["tools-shell / tools"]
  Agent -. "可选" .-> Prompts["prompts"]
  Agent -. "可选" .-> Memory["vector-memory"]
  Agent -. "可选" .-> TTS["tts"]
  Theme["theme / appearance"] --> Bridge["ui-bridge / theme 与 ui"]
  Runtime --> Theme
  Runtime --> Bridge
```

所有注册项、监听器、定时器与工作进程都归属对应插件的生命周期。组件注销时释放其资源。必需服务不可用时，Cordis 将依赖该服务的组件置于等待状态。

### 对话请求

```mermaid
sequenceDiagram
  participant UI as Vue 渲染进程
  participant IPC as Electron IPC
  participant Chat as agent-loop
  participant Store as session-store
  participant Memory as vector-memory
  participant LLM as llm 服务
  participant Tools as tools 服务
  UI->>IPC: 发送用户文本
  IPC->>Chat: chat.send(text)
  Chat->>Store: 追加用户消息
  opt 记忆服务可用
    Chat->>Memory: 检索相关记忆
    Memory-->>Chat: 上下文文本与命中元数据
  end
  loop 最多四轮模型调用
    Chat->>LLM: 消息与工具定义
    LLM-->>Chat: 文本或工具调用
    opt 返回工具调用
      Chat->>Tools: 执行请求的工具
      Tools-->>Chat: 工具结果
    end
  end
  Chat->>Store: 追加助手回复
  Chat-->>IPC: 回复与可选的语音元数据
  IPC-->>UI: 渲染回复
```

提示词组装还会使用可用的提示词与语音服务。存在待朗读片段时，语音合成先于回复持久化执行；记忆提取与摘要在回复处理之后执行。

Vue 渲染层通过 `src/ui.js` 使用 WinUIonWeb 控件。页面组件位于 `src/pages`，IPC 订阅与音频生命周期位于 `src/composables`，翻译文案位于 `src/i18n`。非默认页面按需加载。第三方组件源码及其许可声明保留在 `vendor/winui-on-web`。

LLM 插件将内部消息及工具约定转换为 Chat Completions 或 Responses。Responses 原始输出项仅在当前工具循环中保留，对话存储仍使用普通消息。详见[协议参考](reference/model-api.zh-CN.md)。

## Android 领域与存储

```mermaid
flowchart TB
  Compose["Compose 界面"] --> VM["ChatViewModel 与设置状态"]
  VM --> Profiles["ConversationProfile 与 ProfileV2"]
  VM --> Chat["LLM 请求组装与工具循环"]
  VM --> Character["CharacterStateEngine"]
  Character --> State["情绪与关系变量"]
  State --> Chat
  Profiles --> Chat
  Service["YoruPrismForegroundService"] --> Runner["HeartbeatRunner"]
  Profiles --> Runner
  State --> Runner
  Runner --> Gate["概率采样与模型决策"]
  Gate --> Messages[("按会话 ID 存储的消息")]
  Chat --> Messages
  Gate --> Notify["通知发送"]
```

后台调度使用显式的会话 ID。档案配置控制角色状态注入、记忆集成、主动消息、通知与诊断设置。这些配置选择产品行为，不改变角色变量的含义。

`:app` 与 `:vmem` 均编译 `android/shared/vmem/src/main/kotlin`。该源码集包含记忆数据模型、DAO、数据库、分词器、ONNX 嵌入模型、Parcelable 类型与检索引擎。各 APK 独立管理资源和应用数据；独立记忆 APK 通过 AIDL 暴露服务。

## 向量记忆

```mermaid
flowchart LR
  Query["查询文本"] --> Embed["本地 ONNX 嵌入"]
  Embed --> Score["余弦相似度与时间衰减"]
  Rows[("已存储的记忆条目")] --> Score
  Score --> Pool["候选选择"]
  Pool --> Rerank["词项重排"]
  Rerank --> Context["提示词上下文"]
  Context --> Feedback["确认采用的命中项"]
  Feedback --> Rows
  Timer["周期维护"] --> Rows
```

对于经过的时间 $\Delta t$ 与按记忆类型确定的半衰期 $H$，时间保留系数为：

$$
\lambda = \frac{\ln 2}{H}, \qquad
T(\Delta t) = e^{-\lambda\max(0,\Delta t)}.
$$

语义评分与词项调整为：

$$
S = \operatorname{cos}(q,v)\, I\, T\, w_{\mathrm{state}},
\qquad
S_{\mathrm{final}} = S\left(1+0.35\ell\right),
$$

其中，$I$ 为重要度，$w_{\mathrm{state}}$ 在条目处于活跃状态时为 $1$、休眠状态时为 $0.3$，$\ell$ 表示查询词元的重叠程度。对话注入使用的余弦相似度阈值为 $0.55$。只有记忆内容实际加入提示词后，才会对相应检索结果记录使用反馈。

## 相关文档

[开发指南](guides/development.zh-CN.md)说明命令与资源配置，[桌面运行时参考](reference/desktop-runtime.zh-CN.md)说明服务方法，[对话档案](design/conversation-profile-v2.zh-CN.md)说明 Android 配置。旧版插件文档适用于 Rust 宿主；`docs/archive` 中的文件描述对应的历史版本。
