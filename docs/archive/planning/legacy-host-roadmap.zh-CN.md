# Y30 宿主源码笔记与未来规划

> Historical archive / 历史归档：保留原始结论及验证记录；当前开发入口见 [Documentation](../../README.md)。
>
> 撰写时间：2026-08-30（基于宿主与内核源码的静态分析）
> 用途：记录宿主源码的现状、来龙去脉，以及以"宿主（源码）"为主线的未来规划，供后续接手者直接续写。
> 原则：**只记录现状与方向，不编造**；未验证之处按"存疑/待复测"标注。

---

## 0. 阅读范围与相关资料

- 这是一份**宿主源码笔记 + 规划**，主线是 `host/`（Rust 后端），也就是用户说的"宿主源码"。
- 源码结构见第 B 节，设计方向见第 D 节。
- 相关资料及其职责如下：
  - `docs/design/injected-modules.zh-CN.md` —— "命令注册 → 模块注入"的架构演进设想
  - `core/`（seams）—— 可撤销扩展点实验（所有权模型）源码
  - `docs/archive/reports/legacy-gaps.txt` —— 全能力压力测试逐条登记的协议缺口（记录≠修补）
  - `docs/archive/reports/desktop-analysis.zh-CN.md` —— 既有深度分析
  - `y30-v1.0.0/` —— 分册速查手册（插件开发/manifest/注入面/事件能力/生态边界等）

阅读约定：文中行号是**近似引用**，以 `模块` 名称为准；代码会继续演进，行号会漂移。

---

## A. 全景：这个项目是什么

Y30 是一个 **AI 桌面伴侣**。其插件系统采用以下约束：

> **插件贡献具有明确所有权，注册与注销必须可逆**：插件通过注册接口扩展宿主，基础状态保持只读；卸载时注销该插件持有的资源。

- **宿主（backend/内核）** = `host/`（Rust crate `y30-host`），负责装配插件、跑前端 IPC、执行插件对话与工具，是一个 **NDJSON-RPC over stdio** 的跨层后端。
- **插件** = `pack/plugins/`（python / js / 自制 runtime），以 **sidecar 子进程**形态存在，通过 stdin/stdout 与宿主通信。
- **前端** = `frontend/`（React/Vite）。
- **更先进的内核实验** = `core/seams`（Rust），把"扩展作用域与所有权 + 依赖协调"做成正式的扩展点库，是宿主后续演进方向（见 D 节）。

---

## B. 宿主源码笔记（主线：`host/`）

### B0. 依赖与分界（`host/src/lib.rs`）

- crate 名叫 `y30-host`，注释明确其边界：**补 G-15（RPC/NDJSON 消息层）与 G-16（持久化/回收站/重启恢复）**，是"跨层后端"；`core` 的 seams 装配归内核工作区副本，backend 不再重复持有装配。
- `lib.rs` 声明公共模块：`json / session / state / plugins / config / log / plugin_runtime`，以及 host 层服务模块 `filesystem / shell / screen / device / hardware / home / tools / network / chat / hotreload`。

### B1. 入口与装配流程

- `main.rs`：可执行入口，解析 `area` 后进入 `y30_host::run_stdio(&area)`；另有 `--echo` sidecar 返回显示模式（自包含，供侧车治理验证）。
- `lib.rs` 的 `run_stdio`：**Reader / Worker / Writer 三线程架构**——
  - Reader：从 stdin 逐行读请求；
  - Worker 线程 + :**单线程事件循环**：`Session::new` 初始化，`handle_line` + `dispatch` 串行处理；
  - Writer：写 stdout 返回。
  - 退出时 `terminate_plugins` 清扫。
- **这条单一线程事件循环，是所有"UI 短暂未响应"的根源地点**（见 B10 与 C 节）。

### B2. 会话与会话分发（`session.rs`）

- `Session` 结构体**集中持有**：插件注册表、配置、日志、装配引擎、各类宿主沙箱、`ChatEngine`、热加载标志。
- `Session::new`：创建后立即完成 **plugins 装配** + 热载监听。
- `assemble_plugins`：读插件描述符 → `AssemblyEngine::assemble` → 记录失败项 → 装配后**刷新 ChatEngine 的后台召回装配器**（相关组件，见 B10）。
- `dispatch`：主分发器。消费热加载信号、记 RPC 日志、路由请求、校验出站 `request_id`、调用 `drain_host_cmds` 服务插件积压的宿主命令。
- `assemble_system_prompt`：组装系统提示词（角色 + 提示词存储基础框架）。**注意**：它在旧设计里会同步 `collect_topic_memory`（`system/combined` 召回）——这是导致 RPC 线程阻塞的路径之一，采用后台执行（见 B9）。
- `collect_topic_memory`：同步向插件做系统召回；已 `#[allow(dead_code)]` 保留下（见 D1-1 的字段不一致缺陷）。

### B3. 插件运行时（`plugin_runtime.rs`）

- **`AssemblyEngine`**：装配引擎，含 `sidecars`（通道）、`events`（事件总线）、`prompts`（提示词存储）、`paused_plugins` 等；整体含非 Send 的 Lua 片段，因此**不可跨线程共享整个对象**（这是后台化的主要约束）。
- **`EventBus`**：`dispatch` 是**非阻塞 fire-and-forget**（只 `notify` 写 stdin 不等响应）——所以"插件持久化/响应"本身不阻塞宿主响应；`match_topic` / `list` 供匹配订阅与快照。
- **`SidecarEngine` / `SidecarChannel`**：
  - `SidecarEngine::spawn`：解析插件 runtime → 建子进程 → 接 stdin/stdout/stderr 管道 → 起 stdout 读取线程，识别 `plugin.ready`、宿主命令与响应，建立 `SidecarChannel`。
  - `SidecarChannel` 字段**全为 `Arc<Mutex<…>>` / `mpsc::Sender`**，可浅共享→这是"线程安全地把通道交给后台线程"的基础。
  - `terminate`：撤通道并 `kill + wait` 回收；`wait_sidecar_ready` 等 `plugin.ready` 握手，避免首批 RPC 硬超时。

### B4. 聊天引擎（`chat.rs`）

- 常量：`MAX_AGENT_ROUNDS=6`、`TOOL_OUTPUT_LIMIT`、`CTX_MAX_MESSAGES/CHARS`、`DEFAULT_TIMEOUT_SECS`，以及 **`MERGE_WINDOW_MIN_MS=2500` / `MERGE_WINDOW_SPAN_MS=2500`**（合并窗口，见下）。
- **`ChatEngine`**：持有 `jobs` 状态表、`pending` 调度队列 + 条件变量、`tools`/`area`/`hist_lock`、以及使用的 `assemble: Arc<ChatCollector>`。
- **`send`**：只做两件事就**立即返回 task/job id**——① 用户消息写入磁盘+显示；② 推入调度队列。**不再在 RPC 线程等待模型或插件**。
- **后台 worker（`spawn_worker` → `run_reply_batch`）**：常驻调度线程。收到首批消息后先 **睡眠一个随机 2.5~5.0s 的"合并窗口"**，把窗口期内连发的多条并入同一批，然后发起**一次**模型调用、整批一次回一条。合并窗口用于将短时间内连续输入合为一次回复批次。
- **`ChatCollector`（相关组件）**：后台安全的召回装配器，见 B10。

### B5. 插件注册与热载（`plugins.rs` / `hotreload.rs`）

- `PluginRegistry`：按 `area` 定位插件目录（内存态用临时目录，持久态用 `<area>/plugins`），读取目录下的 `plugin.json` / `manifest.json`，记录解析/目录缺失错误。
- `hotreload.rs`：`reload_from_arcs` = 插件 rescan + **全量重装配**；`dir_fingerprint` 对插件目录与 `prompts.json` 生成变化指纹，递归扫描时排除 `__pycache__`、`model`、运行期数据与日志/字节码，避免无谓热重载。

### B6. 宿主沙箱服务集（host 层服务模块）

`filesystem` / `shell` / `screen` / `device` / `hardware` / `home` / `tools` / `network`——为插件与前端提供受控的宿主能力执行入口（系统命令、屏幕、网络、工具沙箱等）。

### B7. 公共设施

- `json.rs`：自研最小 JSON（`Value`/`parse`/`to_string`，ID 匹配用 `as_u64`）。
- `log.rs`：NDJSON 日志（`app.ndjson`）。
- `state.rs`：持久化快照/回收站（G-16）。
- `config.rs`：配置读写。

### B8. 质量与测试

- `host/tests/`：`content_ext`、`manifest_validation`、`pause_real`、`sidecar_governance`（真实子进程 spawn→list→terminate→shutdown）、`slots_registration`、`themes_smoke`。
- **当前量级参考**：`cargo test --lib` 计 79 个通过（0 失败）——这是后续处理时的一次实际结果，仅作印象参考，不构成契约。

### B9. 历史问题记录（"发送后窗口短暂未响应"修复，方案一）

根因：`chat.send` 在 **RPC 线程同步 `assemble_system_prompt` → `collect_topic_memory`**，等待 vector-memory 这类 sidecar 做 ONNX 向量嵌入——单线程事件循环被堵，前端一切 IPC 排队 → 表现为"发送后短暂未响应"。

修复（全部已完成并通过 `cargo build` + 79 单测）：

1. `plugin_runtime.rs`：`SidecarChannel` 补 `#[derive(Clone)]`（支撑跨线程浅共享）。
2. `chat.rs`：新增 `ChatCollector`（后台 collect、限时降级、失败返回空串）+ `event_topic_match`；`ChatEngine` 增 `assemble` 字段与 `set_assembler_view`；worker 在 `run_reply_batch` 里用 `job.user_text` 作 query、后台做 `system/combined` 召回并按原 `content` 字段并入 system_prompt。
3. `session.rs`：`assemble_system_prompt` 移除同步 collect；新增 `refresh_chat_assembler()`，在 `assemble_plugins` / `hot_reload_now` 后把最小共享快照刷给 ChatEngine；`collect_topic_memory` 加 `#[allow(dead_code)]` 保守保留。
4. `trae.log` 记录了完整调查、方案与结果。

**行为变化**：发送即时返回不阻塞；召回仍在后台完成并注入、语义不变；后台超时或缺插件则跳过该阶段回召，不阻塞前台。

---

## C. 既有沉淀与更高层设计

### C1. `core/seams`（内核实验）：可撤销扩展注册库

`core/src/seams/` 把"插件贡献受可撤销作用域管理"正式实现为：`identity`（身份）、`handle`（属主凭证）、`registry`（资源注册表）、`activation`（可逆作用域、**按注册逆序释放资源**）、`coordinator`（依赖协调）、`extend`（扩展管线 + 冲突诊断 + Gap）、`ui`（UI 扩展点）、`resource`、`scope`、`runtime`（可扩展执行作用域 + Gap）、`host`（单一装配门面 mount/render/unmount）、`layout`（C 类协调器）、`supervisor`（失败监督）。**阶段 0~6 只做所有权与基础框架，不引入安全/沙箱/目录隔离**——正是用户既定原则"原则先行、实现后行"。

### C2. 既有文档定位

- `docs/design/injected-modules.zh-CN.md`：从"每插件改 HANDLERS 命令注册"走向"新增模块目录即扩展（声明式 parser/executor/storage/returner）"，主入口零修改。
- `docs/archive/reports/legacy-gaps.txt`：逐条登记（含已修补 G-01~…）：严重度/区域/首现轮/复现断言/当前行为/修补方向。代表条目：G-02 真实子进程治理、G-05 能力变化事件总线、G-01 Wrap/Transform 语义等；**仍有待决策的**：G-04 门面无自定义驱动器插槽、G-06 核心不诊断未知目标锚点。
- `y30-v1.0.0/` 分册手册：插件开发/manifest/注入面槽位/事件能力/生命周期调试/样例/生态边界/缺口分类整理。

---

## D. 未来规划：以宿主（源码）为主线

### D0. 总前提（延续既定原则）

1. **原则先行、实现后行**：现阶段只立架构原则，不做安全/沙箱/数据目录隔离（生态未定型，过早实现会用今天的约定锁死明天的扩展方式）。
2. **插件贡献受可撤销作用域管理**，是贯穿所有规划的最高原则。任何"改写底层式"集成一律视为负分/缺陷；确需直改底层的必须自带完整还原路径（修改操作需具备对应回滚步骤）。
3. 规划排序：**安全隐私优先、功能在后**；不编造数据、不套壳。

### D1. 第一优先级：修健康与正确性缺口（可立即做）

1. **`content` / `memory` 字段不一致缺陷（已登记，正确性高）**
   - 现象：vector-memory 在 `system/combined` 的 collect 里把写入协议/召回放在 `result.memory` 字段，宿主 `assemble_system_prompt` 却取 `result.content`。
   - 影响：写入协议声明**很可能从未真正进入 system prompt**，AI 不知晓 `%W^…^W%` 专有标记；同理该召回片段也读不到。当前实际靠"用户原话意图直接刻录"与 AI 碰巧输出的标记回退。
   - 修补：宿主取值改为"同时认 `content` 与 `memory`"，或插件字段改名——**明确字段契约并保留回退路径**。
2. **失败回退缺口（沿用缺口簿口径）**
   - 确保装配失败、热载失败、sidecar 启动失败都进 `refresh_chat_assembler` 后仍能**优雅降级**（现有实现提供空视图/超时跳过，需加端到端复测）。
3. **接口集成 `core/seams` 已修补项到 host 层**：把 G-05 能力变化事件总线、G-02 进程治理等，在 host/backend 契约化（不是把 backend 重写，而是**把协议说清楚并让 host 复用**）。

### D2. 第二优先级：宿主插件运行时向"单一装配门面"收敛（中期）

- 把 `Session::assemble_plugins` + `hotreload.reload_from_arcs` 统一为类似 `HostAssembly::mount / render / unmount / reload` 的**原子装配流程**，让"装配/卸载/热载"成为同一语义、可逆、可监督的一步。
- 让 **sidecar 生命周期与 `RegistrationHandle` 所有权对齐**：登记/撤登记单点，卸载=注销插件贡献无残留（含子进程回收、Task 撤销）。
- 事件总线对齐 `CapabilityBus`：提供者登记即 `Added`、注销插件贡献即 `Removed`，消费者 `watch_capability` 重算就绪，避免宿主反复轮询能力集。
- 目标：让 backend 的行为与 `core/seams` 的语义**一一对应**，为最终迁移铺路，但**不引爆式重写**。

### D3. 第三优先级：将 `core/seams` 的扩展作用域与所有权"落到 host"（长期主线）

- 逐步把 `AssemblyEngine` 的插件影响面改造为 **"基础状态只读、扩展独立注册、按逆序释放资源"**：确需直改底层的，必须自带还原路径（为该次修改定义回滚路径）。
- 引入 **依赖协调** 与 **Gap 上报**：插件装配冲突、未知目标、无法表达的 driver/effect，一律如实上报 `Gap`，禁止伪成功（承接 G-04/G-06 待决策项）。
- 收敛方向：宿主最终以 `HostAssembly` 为**单一注入面**，插件以 `RegistrationKind` 统一纳入所有权（service/prompt/parser/event/task/sidecar…）。

### D4. 安全与沙箱（时机成熟后，非现在）

- **现在明确不做**：不实现权限强制、不锁定沙箱隔离方案、暂不做数据目录隔离。
- **待生态成形后**：依据扩展作用域补充权限校验和执行隔离，避免将未验证的隔离策略固定为接口约束。

### D5. 路线图（阶段 / 目标 / 验收）

| 阶段         | 目标                       | 验收（可测）                                                                              |
| ------------ | -------------------------- | ----------------------------------------------------------------------------------------- |
| P0（立即）   | 修 D1-1 字段不一致缺陷     | 复测"把它保存到向量日记里…"消息：写入协议进入 system prompt，`%W^` 标记被 AI 采用并持久化 |
| P1           | 装配/卸载/热载原子化收敛   | backend 与 `HostAssembly` 语义对齐；失败均能优雅回滚                                      |
| P2           | 依赖协调 + Gap 上报落 host | 未知目标/无法表达的 effect 如实报 Gap，无伪成功（替代 G-06 决策）                         |
| P3           | 扩展作用域与所有权全面接入 | 任一插件卸载，宿主回到装载前；修改基础状态的路径包含回滚操作                              |
| P4（时局到） | 安全层                     | 按既定原则补，不改架构方向                                                                |

### D6. 短期待办清单（确定性最高、建议按序做）

1. D1-1 字段缺陷 + 端到端复测。
2. 在 `trae.log` / 缺口簿补登 `content/memory` 缺陷与分档。
3. 拉通"合并窗口 + 后台召回"后的聊天端到端冒烟（window 期连发并入一批、单条即时不阻塞）。
4. 决定 G-04（自定义驱动器插槽）、G-06（未知目标诊断）两案的取舍并立契入文档。

---

## E. 适用范围与风险

- 本文档基于对现有源码的**静态梳理**，未对宿主 + 真实插件边车 + 前端做端到端运行验证；标注"存疑/待复测"处必须实测后再视为事实。
- 行号近似、随代码演进漂移；判断行为以 `模块` 名称与注释为准。
- 规划中 P2/P3 涉及"把 backend 与 seams 对齐"，风险为 scope 膨胀与回归，应逐阶段小步推进、每步过单测与缺口簿。

---

## F. 维护约束

- 架构调整需注明影响的契约、组件与验证方式。
- 涉及架构/契约取舍：登记进 `docs/archive/reports/legacy-gaps.txt`，不擅自改内核协议。
- 模块定位以源码目录、类型和接口为准。
