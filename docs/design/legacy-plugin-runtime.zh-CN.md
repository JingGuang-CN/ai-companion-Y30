# YoruPrism 插件系统运行原理与拓展路线

> 适用范围：截至 2026-08-30 的 Rust/Tauri 运行时记录。本文描述模块职责、接口、故障模式和设计方向。
> 配套文档：[插件开发指南](../reference/legacy-plugin-development.zh-CN.md)、[模块注入设计](injected-modules.zh-CN.md)。

---

## 0. 架构概述

YoruPrism 是一个**宿主 + 插件**的 AI 伴侣应用：

```mermaid
flowchart TD
  Frontend["React 前端与插件渲染组件"] --> Shell["Tauri 窗口与命令转发"]
  Shell -->|"stdio / NDJSON-RPC"| Session["Session 请求路由"]
  Session --> Assembly["AssemblyEngine 插件装配"]
  Session --> Chat["ChatEngine 对话处理"]
  Assembly --> Registry["资源、提示词、解析规则与事件注册表"]
  Assembly --> Lua["进程内 Lua 组件"]
  Assembly --> Sidecar["独立插件子进程"]
  Sidecar -->|"stdin / stdout"| Assembly
  Chat --> Tools["宿主工具服务"]
  Chat --> Events["事件发布与上下文收集"]
```

架构约束：

1. **平台不认识任何业务协议**。宿主只知道"delimited 规则用 open/close 摘片段"，不认识"日记"两个字；协议符号的所有权在声明它的插件。
2. **订阅方负责数据处理**。`chat.responded` 等事件是广播，宿主不持久化任何业务数据（日记/记忆/状态），插件自己从 `raw` 原文解析持久化。
3. **manifest 定义装配契约**。插件的一切能力（UI 槽位/提示词/解析规则/事件订阅/服务）都由 `manifest.json` 声明，宿主装配引擎按校验结果注册，不写死任何插件名（仅有的例外：`try_native_chat` 原生拦截 `ai-chat`/`api-config`，见 §3.4）。

---

## 1. 插件的生命周期

代码位置：`host/src/plugins.rs`（扫描/启停）、`host/src/plugin_runtime.rs`（装配引擎 `AssemblyEngine`）、`host/src/hotreload.rs`。

### 1.1 目录与启停

- 运行区：`{YORUPRISM_DATA_DIR}/plugins/`（本项目 = `.yoruprism-data/plugins/`）。`pack/plugins/` 是开发模板，**改了 pack 必须手动同步到运行区**（两者不会自动同步）。
- 启用标志：空文件 `{id}.enabled`（或兼容 `{目录名}.enabled`）放在 plugins 目录下。**没有标志 = 禁用**，禁用插件不注册、不启动、UI 不显示（`plugins.rs::is_enabled`）。历史上 `pack/` 里缺 `ai-diary.enabled` 造成的"插件消失"假象就出在这里——运行区决定实际加载的插件。
- manifest 校验（M1）：校验失败的插件不注册、不启动 sidecar，如实进失败清单并回收残留进程，杜绝"静默接受残缺清单"（`plugin_runtime.rs::validate_manifest`）。

### 1.2 装配（assemble）

每次启动/热重载，`AssemblyEngine::assemble` 执行：

1. 加载持久化提示词（PromptStore）+ 播种宿主内置提示词；
2. 校验 manifest，收集 invalid 清单；
3. **回收**：未启用/校验失败的插件 → terminate sidecar + 按前缀注销 services/parsers/events/ui/prompts/content；
4. 依赖健康检查（只 WARN 不阻断）；
5. **注册**：逐插件注册 theme / content / **parsers** / **events** / ui / **prompts** / services；
6. 检测崩溃 sidecar 并重启；启动新 sidecar（`RuntimeDecl.command` 经占位符展开，`{runtime:python}` 指向 resource 型 python 插件）；
7. 汇总计数写日志：`插件装配完成：启动 N 个，失败 N 个，提示词 N 条，解析规则 N 条，…`——**排查"插件为什么没生效"永远先看这行**。

### 1.3 热重载

`session.rs::maybe_hot_reload` 在每个 RPC 进来前检查 reload 标志；`core.hot.reload` RPC 或文件变化监测（hotreload.rs）触发重装配，语义等同重启装配但 sidecar 保活。注意：**改 Rust 代码必须重编译 + 重启**（热重载只管插件/提示词）；**改插件 manifest/py 需要同步到运行区**，热重载才会感知。

### 1.4 五种插件形态（PluginKind）

| kind          | 进程                                       | 用途                      | 例子                                        |
| ------------- | ------------------------------------------ | ------------------------- | ------------------------------------------- |
| `python`      | 独立 sidecar 进程，stdin/stdout NDJSON-RPC | 有持久化/计算的业务插件   | ai-diary、vector-memory、persona-state      |
| `lua`         | 宿主内嵌解释器（无独立进程）               | 纯声明贡献（提示词/主题） | theme-color-changer、prompt-consolidator    |
| `js`          | 前端渲染                                   | 轻 UI 碎片                | js-note-sample                              |
| `resource`    | 无进程                                     | 给其他插件提供运行时/模型 | python（嵌入式解释器）、vector-memory/model |
| `rust`/`wasm` | 预留                                       | —                         | —                                           |

python sidecar 协议：启动即向 stdout 打一行 `plugin.ready`（ capabilities 列表），此后每行一个 JSON-RPC 请求，逐行回响应。嵌入式 python 带 `._pth` 处于隔离态，**插件内 `sys.path.insert(0, 插件目录)` 必须显式做**，否则本地模块 import 直接崩（ai-diary/plugin.py 开头就是教训）。

---

## 2. manifest 字段速查（宿主视角）

完整第三方作者版见 `docs/reference/legacy-plugin-development.zh-CN.md` §2，这里只记宿主怎么消费：

| 字段                  | 消费者                                 | 说明                                                                        |
| --------------------- | -------------------------------------- | --------------------------------------------------------------------------- |
| `provides`            | ServiceRegistry                        | 服务名 → 插件，`core.plugin.service.resolve/invoke`                         |
| `subscribes`          | EventBus（`plugin_runtime.rs`）        | topic → (plugin_id, method)，支持 `前缀:*` 通配                             |
| `prompts`             | PromptStore → `assemble_system_prompt` | system/role/user_template 三种 kind，注入系统提示词                         |
| `parses`              | ParserRegistry → ChatEngine 解析引擎   | 见 §4，**本报告 §6 记录了这里曾发生过的最严重 bug**                         |
| `ui.entries/overlays` | UiRegistry                             | sidebar.menu 等槽位 + renderer.jsx 源码加载                                 |
| `permissions`         | 声明性（read_path/write_path 等）      | 目前主要供宿主内置工具与审计参考，不是硬沙箱                                |
| `runtime`             | SidecarEngine                          | command/args/env 占位符展开：`{PLUGIN_DIR}` `{DATA_DIR}` `{runtime:python}` |
| `theme` / `content`   | UiRegistry / ContentRegistry           | 主题变量层 / 锚点 iframe 组件                                               |

暂停（pause）≠ 禁用（disable）：暂停插件的解析规则、提示词、订阅、UI 在各自消费点被过滤（`paused_plugins`），但 manifest 和目录原样保留。

---

## 3. 聊天管线（最重要的数据流）

### 3.1 全链路

```text
用户输入
  → frontend ai-chat renderer (renderer.jsx: rpc('chat.send'))
  → shell → host: core.plugin.rpc {plugin_id:"ai-chat", method:"chat.send"}
  → session.rs::try_native_chat   ← ★ 原生拦截，Python 版 ai-chat 被绕过
      ├─ assemble_system_prompt(query)
      │    ├─ config.role / system_prompt
      │    ├─ PromptStore 全部启用条目（含插件 prompts、宿主 Agent 引导）
      │    └─ （system/combined 召回已移到 worker，见下）
      ├─ parse_rules ← ParserRegistry（暂停插件过滤，kind 空的声明跳过）
      └─ ChatEngine::send → job 入队，立即返回 job_id
  → worker 线程 run_reply_batch：
      ├─ 合并窗口（同会话连发并成一批，只回一次）
      ├─ ChatCollector.collect("system/combined", query)   ← 向量召回/记忆回注
      │    经 set_assembler_view 注入的最小共享快照，后台限时降级
      ├─ run_agent：function calling 循环（OpenAI tools 格式）
      │    工具沙箱 = tools.rs 内置 11 件（文件读写删/shell/进程/时间/…）
      │    超过 MAX_AGENT_ROUNDS 强制收尾；调用审计写 agent_audit.json
      ├─ parse_output_with_rules(raw, rules)               ← 输出解析引擎
      │    产出 dialogue / action / thought / state_block
      ├─ 对话历史落盘 conversations.json（content=dialogue，meta 带动作/内心）
      └─ job 状态写回
  → 前端轮询 chat.result → 首次读到 done 时携带 broadcast 载荷
  → session.rs 把 broadcast 经 EventBus 广播 chat.responded
  → 订阅插件（ai-diary/vector-memory/persona-state）各自从 raw 解析落库
```

### 3.2 关键不变量

- **历史文件是唯一权威**：上下文从 conversations.json 重建，"发送即写入磁盘"。所有读写必须持 `hist_lock`（Windows rename 并发冲突教训写在 chat.rs 注释里）。
- **broadcast.raw 一定是模型原文**（解析前的），插件持久化永远以此为据，不要用 dialogue。
- `chat.result` 响应必须带 `request_id` 包装，否则 shell 按 id 匹配失败，前端永久转圈（历史第一现场的教训，`session.rs` 出站缺口探针就是为此）。
- 前端 → 宿主 RPC 信封字段是 `request_id`/`method`/`params`，不是 JSON-RPC 的 `id`（本报告写作时发现过）。

### 3.3 记忆体系（current）

| 系统                     | 写入                                                | 读取                                                                          | 存储                                       |
| ------------------------ | --------------------------------------------------- | ----------------------------------------------------------------------------- | ------------------------------------------ |
| 向量记忆 (vector-memory) | AI 输出 `%W^类型\|权重\|陈述^W%`，插件从 raw 持久化 | worker 经 system/combined 召回 Top-K（S=Sim×w×T，bge-small-zh onnx 本地推理） | `{DATA_DIR}/vector-memory`                 |
| 日记 (ai-diary)          | AI 输出 `<{标题：正文 over/}>`                      | system/combined 回注最近 N 篇（编号/标题/日期/摘要）                          | `{DATA_DIR}/ai-diary/diary.json` 原子写    |
| 删除日记                 | AI 输出 `%D^编号^D%`（仅用户明确要求）              | 编号来自记忆回注                                                              | 同上                                       |
| 角色状态 (persona-state) | 回复末尾 `----` 状态区（心情/好感度/信任值增量）    | system/combined 回注当前状态 + 协议声明                                       | `{DATA_DIR}/persona-state`                 |
| 对话历史                 | ChatEngine 写入磁盘                                 | context_messages_from_history                                                 | `{plugins_dir}/ai-chat/conversations.json` |

### 3.4 try_native_chat：唯一的硬编码例外

`session.rs::try_native_chat` 把 `ai-chat`/`api-config` 的核心方法（chat.send/result/history/config.*）拦截到宿主原生引擎。原因：Python sidecar 冷启动与同步阻塞扛不住聊天主路径（详见源码注释"消除发送后窗口未响应"）。**后果要知道**：ai-chat 的 plugin.py 里 `_collect("chat.memory"/"chat.prompt"/"chat.character")` 调用的 `core.event.collect` 宿主根本没有实现（宿主只有 fire-and-forget 的 `core.event.dispatch`），那段 Python 聊天代码实际是死代码——保留它只是兼容参考。新的收集需求一律走 `ChatCollector`（system/combined 主题）。

---

## 4. 解析引擎（parses 的执行语义）

`chat.rs::parse_output_with_rules`，按声明顺序执行：

| kind            | 语义                                                                       | 例子                       |
| --------------- | -------------------------------------------------------------------------- | -------------------------- |
| `section_split` | pattern 的分隔行（如 `----`）把回复切成 正文/状态区                        | persona-state              |
| `delimited`     | open…close 成对片段从正文整体摘除，原位放 `replacement`                    | 日记块、%W^ 写入、%D^ 删除 |
| `wrapped`       | 独立成行被 open/close 包裹 → 归入 field（action 累积「；」/ thought 覆盖） | （动作）、【内心】         |
| `inline`        | 行内 open…close 片段摘除并归入 field（只取首个）                           | 行内动作/内心              |
| `state_key`     | 状态区按 key 提取（心情/好感度/信任值）                                    | persona-state              |
| 空 kind         | 纯声明（意图描述），不进执行引擎                                           | image-renderer             |

显示转换与持久化属于不同阶段：宿主解析协议片段以生成显示文本，持久化由声明插件解析 `chat.responded` 的 raw。**两者使用的匹配条件不同**（宿主只看首尾符号，插件正则校验内容），所以存在"宿主显示已保存、插件实际丢弃"的假成功窗口——这是已知尚未解决的设计限制（§7）。

---

## 5. 事件总线

- **dispatch**（fire-and-forget）：`core.event.dispatch` / 宿主内部广播。发布方不等回执（避免慢订阅者拖垮、避免互等死锁）。chat.responded 每轮由 worker 在前端首次读 chat.result 时广播一次。
- **collect**（同步收集）：目前只存在于宿主内部两条路径——`collect_topic_memory`（RPC 线程，已被 worker 取代）和 `ChatCollector::collect`（worker 线程，system/combined）。**没有对插件开放的通用 collect RPC**——插件想做"发消息前注入"，正确姿势是订阅 `system/combined` 并返回 `{"content": ...}` 或 `{"memory": ...}`（宿主两者都认）。
- 已有主题：`core.session.start`、`chat.responded`、`system/combined`、`user.upload_image`、`system.render_request`。新增主题直接在 manifest subscribes 声明 + 在产生事件的代码处 dispatch 即可，无需注册表改动。

---

## 6. 已知故障模式与约束

| 故障模式              | 原因与影响                                       | 检查要求                                                 |
| --------------------- | ------------------------------------------------ | -------------------------------------------------------- |
| manifest 转换遗漏字段 | 手动转换未传递解析器字段，导致执行规则退化为声明 | 通过 `core.runtime.parsers` 检查注册结果，并覆盖新增字段 |
| 上下文返回键不一致    | 提供方返回 `memory`，消费方只读取 `content`      | 保持跨组件字段契约，兼容规则需显式说明                   |
| 事件主题不一致        | 订阅主题与实际发布路径不同                       | 对照 `system/combined` 等实际调用点                      |
| 模板与运行目录不同步  | 修改 `pack/plugins` 不会自动更新运行区           | 校验加载路径与启用标记                                   |
| Python 模块无法导入   | 嵌入式环境的 `sys.path` 未包含脚本目录           | 显式配置模块搜索路径                                     |
| RPC 响应未关联        | `request_id` 缺失或不匹配                        | 同时检查入站请求与出站响应                               |
| 工具限制未生效        | `allow_tool` 配置未接入运行路径                  | 检查服务初始化和权限执行点                               |

## 7. 技术限制

1. 显示替换文本不包含插件持久化回执，可能与实际保存结果不一致。
2. 工具白名单及写操作确认需要接入运行配置。
3. 记忆协议标记依赖模型输出，格式不符合要求时可能被拒绝或误分类。
4. 原生对话处理与旧 Python 路径并存，需要明确实际调用入口。
5. 开发模板与运行区缺少统一同步契约。
6. 通用同步收集 RPC 尚未对插件开放。
7. 解析器单元测试不能替代“清单转换、注册、执行”全流程的集成测试。

---

## 8. 拓展路线（按依赖关系分组）

### 近期（补齐现有抽象，不需要新架构）

1. **回执联动文案**（债 1）：chat.responded 广播后收集各插件回执，前端气泡内把静态 replacement 换成真实结果（"已记录日记 #12" / "写入失败：缺权重"）。使显示结果与持久化结果一致。
2. **Agent 工具接入插件服务**：ToolSandbox 增加一个 service 代理工具（`plugin_call(name, args)` → `core.plugin.service.invoke`），AI 就能 function calling 调 diary.search/memory.search——检索由显式工具请求触发，而不只依赖上下文注入。
3. **allow_tool 白名单配置化**：config 里一组工具名，ChatEngine 构建时 `ToolSandbox::new().allow_tool(...)`，写类工具默认关。
4. **记忆分拣层**：一个薄的"记忆路由"提示词段（或插件）：把"值得记的信息"统一收口为单一标记格式，再由它决定分发到向量记忆/日记/状态。消除符号混用的根源。

### 中期（新能力，复用现有管线）

1. **日记/记忆的主动检索工具**：基于近期计划的第 2 项，给 AI `diary_search(keyword)` / `memory_search(query)`，"你上次说过什么"类问题不再依赖回注的 Top-N。
2. **多角色/多会话人格**：PromptStore 已区分 system/role/user_template，角色卡可作为 resource 插件（role 提示词 + persona-state 数据目录隔离）。改动集中在 `{DATA_DIR}` 的会话级前缀。
3. **记忆衰减可视化**：vector-memory 的 S=Sim×w×T 数据都在，UI 页加一条时间轴（active→dormant→over 流转），方便调 λ。
4. **语音/图片输入**：`user.upload_image` 主题已存在；语音走宿主 `core.host.*` 能力 + 新 resource 插件（whisper onnx，照抄 vector-memory 的模型预热模式）。

### 分发与第三方扩展

1. **插件市场/一键安装**：`plugins.rs::install_dir` 已支持目录安装；缺的是打包格式（zip + manifest 签名）与源（git repo/URL）。
2. **权限真正实现**：permissions 字段从"声明"变"执行"——sidecar 的文件/网络访问经宿主代理（plugin_runtime 转发 core.host.* 调用时校验）。
3. **WASM 插件形态**：PluginKind::Wasm 已预留，适合跑不可信的第三方逻辑（配合本节第 2 项的权限控制）。
4. **多端**：host 是纯 stdio 服务，天然可被非 Tauri 前端复用（Web 服务壳 / 手机壳），只需要重写 shell 那一层。

---

## 9. 模块职责索引

| 修改范围              | 组件或入口                                                                          |
| --------------------- | ----------------------------------------------------------------------------------- |
| 新增/修改解析协议符号 | 插件 manifest `parses`（宿主零改动）；引擎语义在 `chat.rs::parse_output_with_rules` |
| 新增事件主题          | 产生事件的代码处 `events.dispatch` + 插件 manifest `subscribes`                     |
| 聊天前注入上下文      | 插件订阅 `system/combined`，返回 `{"content": ...}`；通过现有对话扩展接口集成       |
| 系统提示词注入        | manifest `prompts`（PromptStore 自动注入，可在提示词页编辑/撤销）                   |
| 新 UI 槽位/页面       | manifest `ui` + renderer.jsx；槽位渲染在 frontend `ContentSlot.jsx`                 |
| Agent 新工具          | `tools.rs::register_builtins`（注意 §7.2 白名单债）                                 |
| 聊天管线本身          | `chat.rs`（send/worker/run_agent/parse/history）                                    |
| RPC 新方法            | `session.rs::route` + try_native_chat（若属 ai-chat 域）                            |
| 装配/注册行为         | `plugin_runtime.rs`（assemble / 各 Registry）                                       |
| 插件启停/安装         | `plugins.rs`                                                                        |
| **改完 host**         | `cargo build --manifest-path host\Cargo.toml` + 重启（BAT 会自动）                  |
| **改完插件**          | 同步到 `.yoruprism-data/plugins/<id>/`（或删目录重新安装），等热重载或重启                |
