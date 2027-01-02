# Y30 项目深度分析报告

> Historical archive / 历史归档：保留原始结论及验证记录；当前开发入口见 [Documentation](../../README.md)。
>
> **⚠ 历史归档（2026-08-25，已标注于 2026-11-07）**
> 本文只覆盖桌面端 `core/host/shell/frontend`，**完全不涉及安卓陪伴端**；文中「AI Companion 核心 AI 对话零实现」等结论已不成立。
> 当前仓库现状请以 [docs/00-当前状态.md](status-2026-11.zh-CN.md) 为准。本文保留作历史决策证据，勿当现状引用。
>
> 分析日期：2026-08-25
> 分析对象：`D:\ai-companion-Y30`（Y30 可组合插件运行时）
> 分析方式：全量源码阅读（core / host / shell / frontend）+ 全部设计文档与缺口登记薄交叉核对 + 测试规模实测复核

---

## 1. 项目定位与概览

Y30 是一个 **可组合插件运行时**（名义上的"AI Companion"桌面应用），核心命题是：

> 宿主不设计页面内容，只提供稳定的渲染基底、扩展运行时与生命周期；插件通过结构化动作修改页面、插入内容、参与逻辑，且行为可预测、可协调、可撤销。

它借鉴 DSH / Cordis 的四个思想，并用 Rust 从零实现：

1. 每次插件运行都有独立的 **Activation**（运行实例）；
2. 每个注册行为都有明确的 **owner**（属主）；
3. 每个副作用都返回自己的 **disposer**（撤销凭证）；
4. 依赖变化**动态传播**到消费者，而非只在启动时做一次拓扑排序。

### 四层架构

| 层   | 目录        | 技术                | 职责                                                             |
| ---- | ----------- | ------------------- | ---------------------------------------------------------------- |
| 内核 | `core/`     | 纯 Rust std，零依赖 | 所有权/生命周期/内容管线/布局仲裁/能力事件的设计原语（"图纸库"） |
| 宿主 | `host/`     | Rust（y30-host）    | NDJSON-RPC over stdio 协议、插件运行时、系统能力、持久化         |
| 外壳 | `shell/`    | Tauri               | 桌面窗口，启动 y30-host 子进程并桥接前端                         |
| 前端 | `frontend/` | React 18 + Vite     | PageRuntime 槽位渲染、主题覆盖层、内容注入管线                   |

运行方式：`启动Y30.bat` 一键启动——先起 Vite（:5173），再 `cargo run` Tauri 外壳，外壳以 stdio 驱动 y30-host。

### 项目规模（实测）

| 语言             | 文件数 | 行数   |
| ---------------- | ------ | ------ |
| Rust（.rs）      | 54     | 15,382 |
| JSON 配置/schema | 28     | 6,006  |
| React（.jsx）    | 12     | 1,581  |
| JS（.js）        | 5      | 699    |
| Markdown 文档    | 15     | 1,615  |

测试规模（逐文件计数复核）：

| crate | 内联单测 | 集成测试             | 合计    |
| ----- | -------- | -------------------- | ------- |
| core  | 23       | 140（12 个测试文件） | **163** |
| host  | 64       | 34（6 个测试文件）   | **98**  |
| 合计  |          |                      | **261** |

该数字与发布资料（`y30-v1.0.0/09-工程与缺口记录`）声称的"host 98 + core 163 全绿"**完全吻合**——项目的自我陈述是可核验的。

---

## 2. 内核层（core）：设计落实度评估

### 2.1 模块全景

`core/src/seams/` 共 15 个模块，职责划分清晰：

- **身份与所有权**：`identity`（三层身份：插件/激活/注册种类）、`handle`（轻量属主凭证，无 drop 副作用）、`registry`（(kind,target) 独占槽位 + owner 校验 + 代际幂等）、`activation`（可逆作用域，LIFO 逆序释放）、`scope`（显式依赖注入）
- **协调**：`coordinator`（拓扑排序 + 运行期 readiness，requires/optional/after 三类依赖）、`layout`（User > Plugin > HostDefault 优先级阶梯，被覆盖者如实标 yielded）、`events`（CapabilityBus 能力变化推送）、`supervisor`（急停/回滚/恢复三态）
- **内容管线**：`extend`（ContentAction 提交/分桶/冲突诊断/绑定键回收/常驻载体）、`apply`（Operation 执行语义：Append/Replace/Wrap/Transform/Veto）、`runtime`（ViewDriver 开放 trait，驱动失败时返回 Gap，避免直接 panic）、`host`（HostAssembly 装配门面）、`ui`、`resource`

### 2.2 四大设计思想的实现核验

| 设计思想        | 落实状态 | 证据                                                                                   |
| --------------- | -------- | -------------------------------------------------------------------------------------- |
| 独立 Activation | ✅ 完整  | ActivationId 单调递增，重启必换新 id；每个激活持独立 handles 栈 + paused/failed 标志   |
| owner 注册      | ✅ 完整  | 注销只拆"属主+当前代"，重复注册返回 Duplicate 且携带 existing_owner 可诊断             |
| disposer        | ✅ 完整  | LIFO 逆序释放天然幂等；dispose 分门别类统计；binding 粒度与 permanent 载体各有回收通道 |
| 依赖动态传播    | ✅ 完整  | CapabilityBus 在注册/卸载时主动推送 Added/Removed，消费者订阅回调重算就绪，无需轮询    |

**结论：内核是设计文档的忠实实现，未发现思想层面的变形或缺失。**

### 2.3 内核层的具体瑕疵

- `host.rs:131` 的 `add_anchor` 用 `Box::leak` 把 String 转为 `'static`，锚点只增不减，长期运行有微量内存泄漏；
- `coordinator.rs` 拓扑排序内有 6 处 `.unwrap()`（约 95–137 行），依赖"刚插入的键必存在"的内部不变量，逻辑上安全但缺防御注释；
- 全程 `Rc<RefCell>` 单线程模型——对内核库合理，但意味着并发扩展需要重构共享层；
- 零 `unsafe`，命名分层一致（dispose=激活级 / unmount=门面级 / revert=管线级）。

---

## 3. 宿主层（host）：能力与实现质量

### 3.1 协议面

y30-host 通过 NDJSON-RPC over stdio 暴露约 70 个端点，按域分组：

- **生命周期**：initialize / activate / deactivate / pause / resume / dispose / reset / health / shutdown
- **插件运行时**：插件扫描安装（core.plugins._）、运行时注册表查询（core.runtime.sidecars/services/prompts/parsers/events/ui）、插件 RPC 透传（core.plugin.rpc）、主题/槽位/菜单/覆盖层（core.ui._）、内容锚点（core.content.list）
- **系统能力**（支撑"AI Companion"页面）：文件系统读写/压缩/加密、终端命令执行、屏幕捕获、音视频设备枚举、硬件摘要（WMI）、家电控制、网络探测、工具调用
- **持久化/配置/日志**：snapshot_save/list/get/delete、restore、core.config._、core.log._

协议鲁棒性做得好：坏行/未知方法回 error 不毁会话、缺字段回 error 不 panic、4 MiB 单行护栏、请求按 id 关联。

### 3.2 插件运行时（plugin_runtime.rs，约 1100+ 行）

- **双格式 manifest 解析**（manifest.json / 旧 plugin.json）：功能完整，但是手写逐字段 find/map 而非 serde 整体反序列化，新增字段易漏；
- **占位符展开**：`{PLUGIN_DIR}` / `{DATA_DIR}` / `{runtime:python}` 等，启动时跨平台 PATH 自动发现 python/node/rustc；短板是不支持嵌套占位符、未解析 token 原样保留不报错；
- **Sidecar 子进程治理**：真实 `Child` 句柄、stdin/stdout 独立线程、按 request_id 匹配响应（5s 超时）；短板是请求锁轮询（50ms sleep）导致并发请求串行化，无背压；
- **崩溃自动重启**：仅在装配（assemble）时 `try_wait` 检测，**运行期无 watchdog**，且无重启次数/退避上限。

### 3.3 持久化

`Store`（snapshots.ndjson）：原子写（tmp + rename）、重启重读、坏行跳过、快照 id 单调递增——边界清晰（空 area = 纯内存态）。短板：无并发锁、无大小上限；LogManager 每次 list 全量读文件，大日志下性能差。

---

## 4. 前端与外壳：产品形态判断

### 4.1 前端

- **PageRuntime 槽位机制**：插件内容按锚点（sidebar.top / workspace.header 等）经 `ContentSlot` 渲染进 **sandbox iframe**（opaque-origin 隔离），未知锚点有 `ContentHostFallback` 回退，未注册渲染器降级为 Gap 占位块——"扩展失败时返回 Gap，页面保持可渲染"的纪律在前端也成立了；
- 四条注入管线齐备：内容锚点（ContentSlot）、覆盖层（OverlayHost 双舱）、主题覆盖层（theme 发布/订阅 + hook）、渲染器注册（Workspace 可运行时注入页面组件）；
- 状态管理朴素（useState + 自定义事件），无路由库；错误处理全面走 `rpcSoft` 软降级。

### 4.2 Tauri 外壳

窗口 1280×800，`HostBridge` 以 stdio 同步阻塞方式驱动 y30-host，开发态连 :5173、打包后加载 `frontend/dist`。

### 4.3 关键判断

**当前产品是一个"运行时框架 demo"，不是面向终端用户的产品。** 设置/插件管理/设备采集/关于四个页面与全部注入管线都可用，但"AI Companion"名义下的核心 AI 对话/陪伴功能**没有任何实现**——业务层为零，这是设计上的刻意留白（宿主不设计产品，业务归插件），但也是项目现状的最大事实。

---

## 5. 工程质量保障体系

### 5.1 缺口登记薄：问题登记与修复证据

`docs/archive/reports/legacy-gaps.txt` 记录了 16 轮压力测试发现的 **23 项缺口（G-01 ~ G-23），全部已修补**。值得注意的不是数字，而是方法论：

- 每条缺口有可复现断言，标注严重度/区域/发现轮次；
- 明确"记录 ≠ 修补"，修补需另行决策；
- 禁止伪装成功：测不出标 not_testable，表达不了标 gap；
- 静态质量债（7 条 clippy 警告）单独列出，不混入缺口清单。

### 5.2 测试金字塔

报告记录 261 项测试与约 15,382 行 Rust，数量比值不能直接衡量覆盖质量。已覆盖的范围包括所有权、管线排序、Operation 语义、子进程启停、消息尺寸限制、快照与暂停行为。薄弱处：占位符展开/拓扑装配/崩溃重启缺集成测试，无并发/长稳测试。

### 5.3 文档体系

设计样本（1165 行方案 + 铺垫日志）→ 插件开发指南 → v1.0.0 九件套（完整手册 + 7 份速查 + 不兼容清单 + 缺口整理），证据链完整、口径一致（实测未发现文档间矛盾），"wasm 非沙箱、permissions 声明型、Windows-only"等边界在三处以上文档中一致声明。

---

## 6. 已声明边界与风险记录

### 已声明范围外：安全与沙箱（尊重项目边界，非缺陷）

项目在多处反复明确声明安全 / 沙箱 / 权限不属于本设计线：

- 设计方案开篇："本文不讨论安全、沙箱和权限。它们属于另一条设计线。本文只讨论扩展能力、生命周期、组合规则、兼容性和故障隔离。"
- 铺垫日志落脚决策："先立所有权原语，不预焊安全层"；
- 08 已知不兼容清单：permissions 声明型、wasm 非沙箱。

本报告尊重该边界——安全与沙箱是**声明的非目标**，不计入缺口或待办。以下仅如实记录当前"信任调用方"模型下的残留状态，供将来启动"另一条设计线"时作输入：

| #   | 残留状态                                                                       | 位置                     |
| --- | ------------------------------------------------------------------------------ | ------------------------ |
| 1   | `spawn_sidecar` RPC 接受调用方传入的 `exec`+`args` 直接启动                    | session.rs               |
| 2   | filesystem/shell 沙箱默认 allow_roots 为空 = 全允许；命令白名单默认空 = 全允许 | filesystem.rs / shell.rs |
| 3   | permissions 仅声明型，无强制校验                                               | plugin_runtime.rs        |
| 4   | Tauri CSP 设为 null                                                            | tauri.conf.json          |
| 5   | 主题 hook 渲染使用 `innerHTML`                                                 | theme.js:375             |

### 范围内的工程问题（按关注程度排序）

**运行期稳定性**

- sidecar 崩溃仅装配时检测，无运行期 watchdog、无重启退避上限（崩溃循环会反复 spawn）；
- `send_request` 锁轮询串行化，无背压/队列上限；
- 自研递归下降 JSON 解析无深度限制，深层嵌套可致栈溢出；
- `core_call` 为同步 Tauri command，阻塞主线程；
- `Box::leak`（add_anchor）与 6 处拓扑排序 `unwrap`。

**工程维护**

- 仓库内混入运行时残留目录（`host\rpc_relay_config_*`、`host\slots_declared_*`、`host\host_cmd_*`、`host\pause_real_*` 等），可考虑清理并加入 .gitignore；
- manifest 解析未走 serde 整体反序列化，字段维护成本高；
- LogManager 全量读文件，大日志性能差；
- 仅支持 Windows（PATH 发现、WMI 硬件摘要、bat 启动均绑定 Windows）——与文档声明的 Windows-only 边界一致。

**产品定位**

- "AI Companion" 目前无 AI 能力，是纯框架；这与"宿主不设计产品、业务归插件"的设计主张自洽，下一步可做的是用官方示例插件把内容锚点与主题覆盖层的实战场景做实。

---

## 7. 评估范围与结论

该历史版本主要覆盖插件所有权、注册释放、冲突诊断、内容管线、子进程生命周期与持久化。报告中的 261 项测试对应当时的代码基线；用例数量不能直接代表代码覆盖率。

该阶段以运行时技术验证为主，业务集成、权限执行和长期稳定性仍需分别评估。后续工作应依据第 6 节的具体限制确定优先级。
