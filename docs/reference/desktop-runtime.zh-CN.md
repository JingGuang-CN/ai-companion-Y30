# Electron 桌面运行时参考

本参考描述 `desktop-next` 的组件、服务、持久化与 IPC。构建和环境配置见[开发指南](../guides/development.zh-CN.md)，跨端边界见[架构说明](../architecture.zh-CN.md)。角色设定与提示词由对应插件管理，运行时负责装配和调用。

## 1. 组件与约束

```mermaid
flowchart LR
  UI["Vue 页面"] --> Preload["preload.cjs"]
  Preload --> Main["main.cjs / IPC"]
  Main --> Host["host.mjs / Cordis"]
  Host --> Plugins["插件组件与服务"]
  Plugins --> Storage[("本地持久化")]
  Plugins -. "状态回调" .-> Host
  Host -. "ui:state 与 host:event" .-> UI
```

1. Electron 应用使用单一 Cordis 上下文作为组件装配入口。
2. 对话循环与其他功能均由插件提供服务。
3. 插件行为位于 `index.mjs`，`package.json` 保存元数据。
4. 每个注册、监听、计时器和子进程都需要对应的释放路径。
5. 必需服务通过 `inject` 声明；服务失效时依赖组件进入等待状态。

## 2. 目录与服务

| 路径或插件         | 服务或职责                               |
| ------------------ | ---------------------------------------- |
| `electron/`        | 窗口、preload 白名单与 IPC 转发          |
| `runtime/host.mjs` | 插件发现、装配、请求路由和状态发布       |
| `session-store`    | `session`：对话历史读写                  |
| `llm-deepseek`     | `llm`：兼容模型接口及离线演示            |
| `tools-shell`      | `tools`：工具注册和 `shell_exec`         |
| `agent-loop`       | `chat`：请求组装、工具循环和响应处理     |
| `prompts`          | 内置提示词、自定义覆盖及只读插件提示词   |
| `vector-memory`    | 本地向量化、检索、反馈和维护             |
| `tts`              | Python worker 生命周期、合成与音频缓存   |
| `ui-bridge`        | `theme` 和 `ui`：CSS 变量及页面扩展节点  |
| `theme`            | `appearance`：主题颜色与背景配置         |
| `src/pages/`       | 独立功能页面                             |
| `src/components/`  | Markdown、扩展节点、确认框与服务状态组件 |

## 3. 模型接口

`llm-deepseek` 根据保存的 `apiFormat` 调用 `POST /chat/completions` 或 `POST /responses`。默认格式为 Chat Completions，默认模型配置为 DeepSeek；Responses 需填写支持该格式的模型与地址。两种格式均支持既有函数工具调用，未配置 API Key 时使用离线演示。配置步骤见[模型 API 配置](../guides/model-api.zh-CN.md)，字段映射见[协议参考](model-api.zh-CN.md)。

| 项目       | 规则                                     |
| ---------- | ---------------------------------------- |
| 配置优先级 | 本地保存值、环境变量、内置默认值         |
| 保存位置   | `.data/llm.json`                         |
| Base URL   | HTTP 或 HTTPS 地址                       |
| 模型名     | 长度与字符范围由配置校验器约束           |
| API Key    | 本地保存；渲染视图仅包含掩码和是否已配置 |
| 测试连接   | 使用最小请求返回状态、模型、耗时或错误   |
| 清空字段   | 按对应字段语义恢复默认或清除 Key         |

`llm` 服务提供 `view`、`configure`、`test` 和 `chat`；宿主通过 `llmConfigure`、`llmTest` 及对应 IPC 暴露配置功能。

## 4. 向量记忆

### 4.1 模型与评分

默认嵌入模型为本地 `bge-small-zh-v1.5`。WordPiece 输入上限为 256 token，ONNX 输出经平均池化和 L2 归一化得到向量。资源缺失或推理失败时，服务报告不可用状态。

$$
\lambda=\frac{\ln 2}{H},\qquad
T=e^{-\lambda\max(0,\Delta t)},\qquad
S=\operatorname{Sim}\,I\,T\,w_{\mathrm{state}}.
$$

| 记忆类型     | 半衰期 $H$ |
| ------------ | ---------- |
| 事实 `FACT`  | 180 天     |
| 偏好 `PREF`  | 30 天      |
| 事件 `EVENT` | 1 小时     |

候选需满足 $\operatorname{Sim}\ge0.55$，初排保留最多 $4k$ 条，再按词面重合重排：

$$
\ell=\begin{cases}
\dfrac{|Q\cap C|}{|Q|}, & |Q|>0,\\
0, & |Q|=0,
\end{cases}
\qquad
S_{\mathrm{final}}=S(1+0.35\ell).
$$

$Q$ 和 $C$ 分别表示查询与内容的英文/数字词及中文二元组集合。`probe` 用于管理界面，可显示低于对话注入阈值的候选；`search` 使用注入阈值。

### 4.2 状态与反馈

```mermaid
stateDiagram-v2
  [*] --> ACTIVE: 写入
  ACTIVE --> DORMANT: T 小于 0.5
  DORMANT --> OVER: T 小于 0.01
  DORMANT --> ACTIVE: 命中确认或强相关检查
  OVER --> [*]: 超过保留期后回收
```

`DORMANT` 参与检索时使用 $0.3$ 的状态权重。`confirmHit` 仅在内容已加入提示词后执行，将重要度增加 $0.02$、累计命中次数并刷新时间锚点。强相关检查使用大于 $0.9$ 的相似度阈值。周期维护负责状态推进、重要度衰减与过期回收。

### 4.3 对话集成

| 方法            | 职责                                 |
| --------------- | ------------------------------------ |
| `recallForTurn` | 检索、生成上下文并确认实际使用的命中 |
| `ingestReply`   | 解析 `%W^…^W%` 标记并写入记忆        |
| `afterReply`    | 在真实模型模式执行提取及周期总结     |
| `maintain`      | 状态维护与过期回收                   |
| `probe`         | 管理检索与阈值诊断                   |

记忆配置和条目位于 `.data/memory/`。对话以可选依赖访问记忆服务。

## 5. 提示词服务

`prompts` 管理 `agent.system`、`agent.tools` 等内置条目，以及插件注册的只读条目。用户覆盖保存在 `.data/prompts/prompts.json`。

| 方法                | 用途                                 |
| ------------------- | ------------------------------------ |
| `list`、`get`       | 查询条目与正文                       |
| `render`            | 填充模板变量                         |
| `set`               | 保存允许编辑条目的覆盖值             |
| `reset`、`resetAll` | 删除覆盖，恢复默认正文               |
| `register`          | 注册插件拥有的只读条目，返回释放函数 |

`agent-loop` 从可用服务组装 system 内容。记忆与语音服务通过模板渲染生成各自输入；提示词服务不可用时使用插件内部默认文本。插件卸载时同步撤销其条目。

## 6. 语音服务

### 6.1 进程通信

```mermaid
sequenceDiagram
  participant UI as 语音页面
  participant TTS as tts 插件
  participant Worker as Python worker
  participant Genie as genie_tts
  TTS->>Worker: 启动进程并等待 ready
  Worker-->>TTS: ready
  UI->>TTS: startModel
  TTS->>Worker: load 与参考音频配置
  Worker->>Genie: 加载角色与模型
  Worker-->>TTS: loaded
  UI->>TTS: speak(text)
  TTS->>Worker: tts
  Worker->>Genie: 合成并保存 WAV
  Worker-->>TTS: 输出文件信息
  TTS-->>UI: 音频标识与元数据
  UI->>TTS: stopModel
  TTS->>Worker: unload
  Worker->>Genie: 释放角色与缓存
```

worker 通过 stdin/stdout 使用逐行 JSON 协议。stdout 仅包含协议响应，库日志写入 stderr。初始化导入运行库，模型加载由 `startModel` 单独触发。

### 6.2 配置与状态

| 配置                       | 说明                 |
| -------------------------- | -------------------- |
| `enabled`                  | 语音功能开关         |
| `voiceProb`                | 语音候选概率         |
| `autoPlay`、`playbackRate` | 自动播放与播放速率   |
| `activeEngine`、`engines`  | 当前引擎和引擎配置表 |
| `pythonExe`                | Python 解释器        |
| `genieDataDir`             | 本地语音基础资源路径 |

引擎字段包括 `id`、`name`、`character`、`language`、`modelDir`、`refAudioPath` 和 `refAudioText`。语言值为 `Chinese`、`English` 或 `Japanese`。默认资源目录为 `desktop-next/models/genie-tts/`；设置与环境变量按开发指南覆盖。

模型状态为 `unloaded`、`starting`、`loaded`、`stopping` 或 `error`。过渡期间重复请求直接返回当前状态。未加载模型时合成返回错误；对话语音失败保留文本响应。

### 6.3 服务接口与音频

`tts` 暴露 `view`、`updateSettings`、`upsertEngine`、`removeEngine`、`setActiveEngine`、`startModel`、`stopModel`、`speak`、`audioUrl` 和 `clearAudio`。宿主经 `ttsInvoke` 与 `tts:invoke` 转发，状态通过 `ui:state` 更新。

音频存储在 `.data/tts/audio/`。同文本及同引擎指纹可复用缓存。`audio.mjs` 解析音频格式与时长，播放内容经 `audioUrl` 返回渲染层。对话文本中的 `<tts>…</tts>` 作为产品语音标记解析，正文与语音片段分别展示。

## 7. 主题与 UI 扩展

`appearance` 提供颜色、模式和背景配置；`ui-bridge` 提供 CSS 变量与声明式页面节点。

| 接口或目标                         | 用途                   |
| ---------------------------------- | ---------------------- |
| `view`                             | 当前主题视图           |
| `setMode`、`setAccent`、`setColor` | 修改模式及颜色         |
| `resetColors`                      | 恢复默认配色           |
| `setBackground`、`clearBackground` | 设置或移除本地图片背景 |
| `sidebar.top`                      | 导航扩展区域           |
| `workspace.header`                 | 工作区页头扩展区域     |
| `chat.composer.actions`            | 对话输入操作区域       |

颜色使用 `#rrggbb`。背景支持 PNG、JPEG、WebP、GIF 和 BMP，保存于 `.data/theme/`。渲染层使用 `PluginSlot` 组件展示 `badge`、`text` 或 `button` 节点。按钮将 `ui.action` 发送回宿主；卸载时注销节点和事件处理器。

## 8. 开发检查

`npm test` 执行单元与契约检查，`npm run smoke:ui` 执行 Electron 场景检查，`npm run bench` 测量候选筛选。契约检查使用显式测试向量和模拟语音 worker；实际语义质量与模型延迟需要真实资源评估。运行要求与命令见[开发指南](../guides/development.zh-CN.md)。
