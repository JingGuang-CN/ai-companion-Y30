# DSH 基础框架嫁接设计方案：可组合插件运行时

> Historical archive / 历史归档：保留原始结论及验证记录；当前开发入口见 [Documentation](../../README.md)。
>
> 状态：架构修订建议
> 适用范围：Y20 Rust 核心、Tauri 外壳、React 前端、Python/JS/Rust 插件
> 目标：让插件可以修改页面、插入内容、参与逻辑和性能优化，同时保持行为可预测、可协调、可撤销。
>
> 本文不讨论安全、沙箱和权限。它们属于另一条设计线。本文只讨论扩展能力、生命周期、组合规则、兼容性和故障隔离。

---

## 1. 结论

Y20 不应把 DSH 简化为：

```text
一个插件 = 一个 SeamDescriptor + 一个 apply() + 一个 revert()
```

更合适的模型是：

```text
Plugin
  -> Package / Manifest revision
    -> Activation
      -> Host runtime
      -> Client runtime
      -> 多个 Registration
        -> 各自的 disposer
```

Y20 应借鉴 DeepSeek Harness / Cordis 的四个核心思想：

1. **每次插件运行都有独立的 Activation。**
2. **每个注册行为都有明确的 owner。**
3. **每个副作用都返回自己的 disposer。**
4. **依赖变化会传播到消费者，而不是只在启动时做一次拓扑排序。**

因此，Y20 的核心不应叫作单纯的 `SeamManager`，而应逐渐形成：

```text
ActivationManager
RegistrationHandle
DependencyCoordinator
Extension Pipeline
```

`Seam` 可以作为概念名保留，但它不应成为吞下所有扩展类型的万能对象。

---

## 2. 对真实应用目标的解释

### 2.1 插件完全支持修改

“所有插件都可以修改页面”不能理解成插件可以随意改写宿主源码或任意替换 React 树。

最终定义应是：

> 宿主不负责设计具体页面的主题、风格和功能；宿主只提供稳定的渲染基底、页面结构接口、扩展运行时和生命周期。插件可以针对任意已暴露的页面节点注册内容、视图、事件处理器、转换器或策略实现。未暴露的内部实现不属于兼容承诺，但宿主应持续扩大可扩展表面。

这和 Fabric 的思路相似：模组可以深度改变游戏，但改变是通过稳定的生命周期、事件、注入点和 API 完成的，而不是每个模组直接互相覆盖源代码。

因此，Y20 需要从“插件声明 UI 条目”升级为“插件注册扩展行为”。页面节点不是宿主设计的页面内容，而是宿主提供给插件的稳定挂载基底。

### 2.2 插件只需调用内容即可插入内容

插件不应直接操作一个全局 HTML 字符串，也不应直接修改另一个插件的组件实例。

插件应提交结构化内容动作：

```text
ContentAction {
    target: ExtensionTarget,
    operation: Append | Prepend | Replace | Wrap | Transform,
    content: ContentNode,
    order: i32,
    owner: ActivationId,
}
```

宿主协调器负责：

- 确定插入目标；
- 按阶段和顺序组合内容；
- 检查多个插件的冲突；
- 在插件停用时移除该 owner 的所有内容；
- 在单个插件失败时保留其他插件的贡献；若两个扩展无法组合，则暂停冲突扩展并报告冲突双方。

### 2.3 页面不混乱

页面清晰不是通过限制插件能力实现的，而是通过明确的组合规则实现的：

```text
目标明确
操作明确
阶段明确
顺序明确
冲突明确
所有权明确
撤销明确
```

插件越自由，越需要这些规则。发生不可协调的冲突时，不应静默覆盖，而应暂停冲突扩展并通知用户；宿主必须保留急停和恢复能力。

---

## 3. 从 DSH / Cordis 应借鉴什么

### 3.1 借鉴 Fiber 的运行实例思想

DSH/Cordis 中真正承担生命周期的是 Fiber，而不是一个静态插件描述对象。

Y20 可以采用等价的 `Activation`：

```rust
pub struct PluginActivation {
    pub plugin_id: String,
    pub package_id: String,
    pub activation_id: String,
    pub state: ActivationState,
    pub registrations: Vec<RegistrationHandle>,
    pub sidecar: Option<SidecarHandle>,
}
```

每次启用、重试、升级都创建新的 `activation_id`。旧实例和新实例不能共用模糊的插件 ID 状态。

### 3.2 借鉴 Effect / Disposer

DSH 中每个 effect 可以返回自己的撤销函数。Y20 应把这个思想落到所有注册 API：

```text
register_service() -> RegistrationHandle
register_event()   -> RegistrationHandle
register_parser()  -> RegistrationHandle
register_prompt()  -> RegistrationHandle
register_ui()      -> RegistrationHandle
register_overlay() -> RegistrationHandle
start_sidecar()    -> RegistrationHandle
```

`RegistrationHandle` 至少应携带：

```text
owner: ActivationId
kind: RegistrationKind
key: String
generation: u64
dispose(): Result<()>
```

撤销必须针对句柄或 owner，而不是只靠字符串前缀扫描。

### 3.3 借鉴动态依赖注入

静态 `topo_sort()` 只能决定一次启动顺序，不能处理运行期服务出现和消失。

Y20 应支持：

```text
消费者先启动 -> Waiting
提供者出现   -> Active
提供者停止   -> 消费者回到 Waiting
提供者恢复   -> 重新 Active
```

这需要：

- 服务提供者索引；
- 消费者依赖索引；
- 服务变化事件；
- 依赖状态传播；
- 消费者的局部 revoke/reapply。

### 3.4 借鉴事件执行模式

Y20 当前事件总线适合广播，但页面和逻辑扩展需要更丰富的事件语义：

```text
observe    只观察，不改变结果
transform  修改当前值
waterfall  按顺序逐个转换
bail       任一插件可以提前结束
parallel   并发通知多个插件
serial     顺序执行多个插件
```

不是所有事件都需要全部模式，但事件契约必须标明自己是哪一种。

---

## 4. 不应照搬 DSH 的部分

### 4.1 不把 Cordis 代码直接移植进 Rust

DSH 的 Context、Fiber、Effect 是 TypeScript 运行时的实现。Y20 只能借鉴语义，不能直接照搬代码结构。

### 4.2 不把所有扩展折叠为一个 Service Definition

`SeamDescriptor` 可以作为 manifest 的聚合视图，用于诊断、展示和静态分析，但不应替代各类 Registry。

建议保留：

```text
ServiceRegistry
EventRegistry
ParserRegistry
PromptRegistry
UiRegistry
OverlayRegistry
ContentPipeline
StrategyRegistry
```

它们共享 owner 和生命周期协议，但各自处理自己的语义。

### 4.3 不把 Plugin、Package、Run 压成一个对象

插件身份、插件版本和一次运行实例是三个不同概念：

```text
PluginId       长期稳定身份
PackageId      某一版本的不可变内容
ActivationId   某一次运行实例
```

没有这三个层次，更新失败回滚、热加载、并行测试和错误追踪都会混乱。

### 4.4 不保留新旧两套装配逻辑作为运行时双保险

新 `SeamManager` 失败后再调用旧 `assemble_plugin_set()`，会造成重复注册和状态分裂。

迁移期可以保留旧实现作为：

- 对照测试；
- feature flag；
- 临时回退分支。

但同一次运行中不能让两套装配器各自执行一遍。

正确流程是：

```text
apply
  -> 成功：保留 handles
  -> 失败：逆序 dispose 已成功注册的 handles
  -> dispose 失败：进入 PartialFailed 并报告残留
```

---

## 5. 推荐的四层架构

### 5.1 第一层：Activation 层

负责一次插件运行实例：

```text
Declared
WaitingForDependencies
Applying
Active
Stopping
Failed
PartialFailed
Disposed
```

职责：

- 创建和销毁 Activation；
- 保存该实例的所有 RegistrationHandle；
- 管理 Sidecar 生命周期；
- 保存失败原因和状态变化；
- 保证 stop/dispose 幂等。

### 5.2 第二层：资源 Registry 层

每种资源由自己的 Registry 管理：

```text
ServiceRegistry
EventRegistry
ParserRegistry
PromptRegistry
UiRegistry
OverlayRegistry
```

所有 Registry 统一遵守：

```text
register -> 返回句柄
unregister -> 只接受有效 owner/generation
list -> 返回可诊断信息
dispose -> 幂等
```

### 5.3 第三层：Dependency Coordinator

负责把静态依赖和运行期依赖连接起来。

manifest 中建议区分：

```text
requires   硬依赖，没有则不能 Active
optional   软依赖，有则增强
after      只要求执行顺序
conflicts  不能同时启用
provides   提供的服务或能力
```

不要把所有关系都填入 `depends`。

### 5.4 第四层：Extension Pipeline

负责页面、内容、逻辑和性能扩展。

建议拆成几个稳定阶段：

```text
request.before_send
request.after_build
response.after_receive
content.before_parse
content.after_parse
content.before_render
view.register
view.render
logic.transform
strategy.select
```

每个扩展点应定义：

```text
输入类型
输出类型
是否允许修改
执行顺序
失败策略
超时策略
是否可以提前终止
```

---

## 6. 页面扩展模型

### 6.1 页面不应只暴露 page entry

当前 `ui.entries` 适合注册一个页面入口，但不够支持深度扩展。

建议页面由稳定目标组成：

```text
chat.root
chat.header
chat.toolbar
chat.message_list
chat.message
chat.message.actions
chat.composer
sidebar.primary
sidebar.secondary
workspace.main
workspace.overlay
```

插件可以对目标注册：

```text
append
prepend
replace
wrap
transform
observe
```

### 6.2 内容节点应结构化

建议不要让所有插件只提交裸 HTML。可以支持多种内容形态：

```text
Text
Markdown
HtmlFragment
ComponentRef
IframePanel
CommandButton
DataView
```

每种内容节点都应有明确的 renderer 和生命周期。

### 6.3 宿主仍然需要提供前端运行时

“插件可以修改页面”必然要求前端有稳定的扩展 API。Rust 负责：

- 插件发现；
- Activation；
- RPC；
- 生命周期；
- owner 和注册句柄。

React 前端负责：

- SlotRegistry；
- ComponentRegistry；
- 页面扩展管线；
- 插件组件加载和卸载；
- 插件页面错误隔离。

因此“前端完全零改动”不符合最终目标。前端至少需要建设一次插件运行时，之后页面功能可以保持稳定。

---

## 7. 插件逻辑与性能扩展

### 7.1 逻辑扩展

逻辑插件不能直接修改核心状态，而应注册明确的流程钩子：

```text
before_request
after_request
before_tool_call
after_tool_call
before_session_save
after_session_load
before_render
```

对于可能改变结果的钩子，必须明确是：

```text
observe
transform
veto
replace
```

否则插件之间无法判断谁的结果应该生效。

### 7.2 性能扩展

性能插件可以提供：

- 缓存策略；
- 请求合并器；
- 批处理器；
- 调度器；
- 渲染策略；
- 解析器实现；
- 资源提供器。

这类插件应注册到 `StrategyRegistry`，而不是伪装成普通 UI 插件。

例如：

```text
strategy.cache.chat
strategy.render.message
strategy.parser.content
strategy.scheduler.tasks
```

每种策略需要一个明确选择规则：

```text
默认策略
优先级
能力标签
兼容版本
冲突处理
```

不能让最后加载的插件静默覆盖先加载的性能策略。

---

## 8. 插件冲突和排序

为了实现类似 Fabric 的协调能力，每个扩展注册至少需要：

```text
target
operation
phase
priority
owner
compatibility
```

建议排序规则固定为：

```text
phase
-> hard dependency
-> explicit after
-> priority
-> stable plugin id
-> registration sequence
```

必须保证同样的插件集合得到同样的执行结果。

冲突策略建议按操作类型决定：

| 操作      | 冲突处理                   |
| --------- | -------------------------- |
| append    | 默认合并，按顺序排列       |
| observe   | 可以多个并存               |
| transform | 组成确定性管线             |
| replace   | 默认互斥，必须显式优先级   |
| veto      | 允许多个，任一拒绝即可停止 |
| strategy  | 默认只选择一个，冲突时报告 |

禁止静默覆盖。静默覆盖是插件系统产生不可解释行为的主要来源之一。

---

## 9. 生命周期和回滚

### 9.1 应采用句柄收集，而不是总撤销函数

推荐流程：

```text
创建 Activation
  -> 检查依赖
  -> 注册第一个资源，收集 handle
  -> 注册第二个资源，收集 handle
  -> 启动 Sidecar，收集 handle
  -> 状态变为 Active
```

失败时：

```text
逆序 dispose 已收集 handle
  -> 等待后台任务退出
  -> 关闭 Sidecar
  -> 清除 Activation
  -> 记录 Failed
```

### 9.2 停止和撤销需要分开

一个插件可能有正在执行的请求。停用流程应当是：

```text
停止接受新请求
  -> 等待或取消进行中的请求
  -> 停止后台任务
  -> 关闭 Sidecar
  -> 注销服务/UI/事件
  -> Activation 进入 Disposed
```

不能只删除注册表条目，然后把运行中的异步任务留在后台。

### 9.3 动态更新要保留旧版本

建议：

```text
旧 Package + 旧 Activation = 当前稳定版本
新 Package + 新 Activation = 尝试激活版本
```

新版本成功后再切换 current；失败则保留旧版本运行。

---

## 10. 与现有 Y20 的衔接方式

### 阶段 0：先做运行时模型

新增或整理：

```text
ActivationId
PluginActivation
RegistrationHandle
ActivationState
```

用纯内存测试验证：

- apply/revert 对偶；
- 逆序 dispose；
- dispose 幂等；
- 部分失败回滚；
- 重复注册处理；
- owner 不误删他人注册。

### 阶段 1：改造现有资源注册

不改变现有业务语义，只让以下 API 返回句柄：

```text
ServiceRegistry
EventBus
ParserRegistry
PromptStore plugin contributions
PluginUi
OverlayStore
```

先让所有注册行为有 owner，再考虑更复杂的页面扩展。

### 阶段 2：引入运行期依赖协调

增加：

- Waiting 状态；
- 服务提供者变化通知；
- 依赖反向索引；
- 消费者自动 revoke/reapply。

### 阶段 3：建设前端 SlotRegistry

把当前 `ui.entries` 和 `ui.overlays` 作为兼容层，逐步引入：

```text
页面目标
内容动作
组件注册
事件钩子
渲染器生命周期
```

### 阶段 4：开放逻辑和性能管线

在页面扩展稳定后，再开放：

```text
request pipeline
content pipeline
strategy registry
scheduler hooks
```

先开放观察和追加，再开放替换和策略接管。

---

## 11. 必须写进协议的内容

插件协议不应只写“提供了什么”，还应写清楚“怎样组合”。

每个扩展声明至少应能表达：

```json
{
  "target": "chat.message",
  "operation": "transform",
  "phase": "before_render",
  "priority": 100,
  "depends_on": ["some-capability"],
  "api_version": "1.0.0",
  "failure_policy": "continue",
  "timeout_ms": 1000
}
```

通信协议还需要区分：

```text
initialize
activate
register
invoke
event
deactivate
dispose
```

不要让插件通过一个模糊的 `initialize` 调用承担整个生命周期。

---

## 12. 评价标准

以后评价一个扩展设计，不应只问“能不能加载插件”，还应问：

1. 插件能否修改目标页面或流程？
2. 修改是否有明确 target 和 operation？
3. 两个插件同时修改时，结果是否确定？
4. 插件停用后是否能精确清理？
5. 新版本失败时旧版本能否继续运行？
6. 提供者消失时消费者是否正确进入等待状态？
7. 一个插件失败时是否只影响自身？
8. 前端是否能识别和隔离插件组件？
9. 扩展 API 是否可以版本化？
10. 是否可以通过测试复现相同的加载结果？

---

## 13. 最终方案

Y20 的 DSH 嫁接不应是“增加一个扩展点模块”，而应是一次插件运行时升级：

```text
稳定 PluginId
不可变 Package
独立 Activation
拥有者 RegistrationHandle
各类资源 Registry
运行期 DependencyCoordinator
前端 Extension Pipeline
确定性排序与冲突处理
```

其中最基础、最应该优先实现的是：

```text
ActivationId + RegistrationHandle + disposer
```

它们解决的是插件系统最容易失控的根问题：谁注册、谁负责、谁可以撤销、撤销后还能不能恢复。

在此基础上，Y20 才能逐步实现：

- 插件自由修改页面；
- 插件通过内容动作插入内容；
- 插件参与聊天和数据流程；
- 插件提供性能策略；
- 多插件确定性协作；
- 类似 Fabric 的兼容和扩展能力。

## 14. 用户需求校正后的最终定义

### 14.1 宿主不设计产品，宿主设计运行基底

Y20 宿主不决定以下内容：

- 主题颜色；
- 页面风格；
- 按钮样式；
- 背景和动态效果；
- Live2D、图片、视频等视觉内容；
- 具体的提示词、记忆、TTS 和业务逻辑。

这些都属于插件设计。

宿主只负责提供：

```text
窗口与渲染容器
稳定的页面结构树
插件运行时
扩展目标与操作协议
服务和事件传输
注册对象的所有权
加载、暂停、恢复、卸载
错误隔离与急停
```

因此，“源码固定、插件修改表现”不等于允许插件直接编辑宿主源码。正确实现是：宿主提供稳定的页面结构和渲染 API，插件通过 API 修改运行中的页面树。这样宿主可以修复内部实现，而插件仍然依赖稳定的公开目标。

### 14.2 页面必须是一棵可扩展结构树

当前主页面至少应明确暴露以下目标：

```text
app.root
sidebar.root
sidebar.primary
workspace.root
chat.root
chat.message_list
chat.message.user
chat.message.assistant
chat.message.actions
chat.composer
chat.composer.input
chat.composer.actions
```

每个目标不是一个死的 DOM 选择器，而是一个带稳定 ID 的扩展节点。插件不得依赖脆弱的 CSS 层级或 React 内部实现；插件只能依赖宿主承诺的目标 ID、节点类型和生命周期事件。

### 14.3 三类修改生命周期

#### 永久型

页面第一次渲染前生效，适用于：

- 全局主题；
- 基础色彩；
- 字体和尺寸系统；
- 页面初始布局；
- 默认背景；
- 默认渲染策略。

永久型插件应在页面创建前完成 `prepare`。如果准备失败，页面必须使用空白基础主题或上一次稳定主题，不得在半套样式下启动。

#### 半永久型

运行期间持续生效，适用于：

- 提示词注入；
- TTS 自动播放；
- 消息操作按钮；
- 内容解析器；
- 记忆和日志；
- 逻辑转换器；
- 性能策略。

关闭半永久型插件后，应立即撤销该插件拥有的注册项，并让页面从当前基础状态重新解析。

#### 临时型

只在一次操作、一次消息或一个任务期间生效，适用于：

- 一次性消息卡片；
- 临时浮层；
- 单次 TTS 播放；
- 临时背景；
- 一次模型请求的转换；
- 临时任务进度。

临时型对象必须绑定任务或消息 ID，任务结束、取消或失败时自动清理。

### 14.4 内容调用的统一形态

插件不直接改写全局 DOM，也不直接编辑宿主源码。插件提交内容动作：

```text
ContentAction {
    target: TargetId,
    operation: Append | Prepend | Replace | Wrap | Transform,
    content: ContentNode,
    phase: BeforeRender | AfterRender | OnAction,
    owner: ActivationId,
    lifetime: Permanent | SemiPermanent | Temporary,
}
```

例如：

```text
TTS 插件
  -> target: chat.message.assistant
  -> operation: Append
  -> content: SpeakerButton(message_id)

Live2D 插件
  -> target: workspace.root
  -> operation: Append
  -> content: Live2DPanel
  -> layout: left
```

对于需要给左侧动画或图片腾出空间的插件，插件不应直接把聊天区域改成某个固定像素。它应提交布局约束：

```text
LayoutRequest {
    target: workspace.root,
    region: left,
    preferred_size: ...,
    min_size: ...,
    resizable: true,
    owner: ActivationId,
}
```

布局协调器负责把聊天区、侧边栏和插件区域组合成最终布局。用户可以手动拖动或调整；关闭插件后，该布局请求消失，页面恢复没有该插件时的布局。

### 14.5 TTS 兼容不是 TTS 插件本身的职责

宿主应提供稳定的两个扩展目标：

```text
chat.after_response
chat.message.actions
```

TTS 插件只需注册：

```text
chat.after_response -> 自动合成并播放
chat.message.actions -> 注入喇叭按钮
```

宿主负责保证：

- AI 回答完成事件稳定发出；
- 每条消息有稳定 ID；
- 消息操作区可扩展；
- 插件关闭后按钮立即消失；
- 正在播放的任务可以取消或自然结束；
- 插件失败不会让聊天页面崩溃。

这样宿主提供的是兼容面，不是 TTS 产品设计。

## 15. C 类插件：协调器，而不是最终裁判

用户提出的 C 插件是合理方向，但必须分清两种职责。

### 15.1 宿主级裁判必须存在

以下事情不能交给普通 C 插件决定：

- 注册是否重复；
- owner 是否真实存在；
- 插件是否已暂停；
- 是否需要急停；
- 已注册对象如何撤销；
- 页面树是否保持有效；
- 插件崩溃后如何清理。

这些属于宿主运行时的最低职责，否则 C 插件自己崩溃时没有任何东西可以处理 C 插件。

### 15.2 C 插件负责领域协调策略

C 插件可以作为某一类型扩展的领域协调器，例如：

```text
聊天消息修改器
主题协调器
布局协调器
TTS 调度器
背景协调器
性能策略选择器
```

它接收 A、B 等普通插件提交的声明，负责：

- 检查业务语义是否冲突；
- 合并可以合并的内容；
- 判断哪个策略生效；
- 把冲突报告给用户；
- 生成确定性的最终结果。

### 15.3 C 插件不能成为单点故障

C 插件失败时，宿主应执行：

```text
暂停 C
暂停由 C 管理的逻辑和性能扩展
撤销这些扩展的注册项
恢复最近一次稳定页面结果
保留基础聊天能力
通知用户可替换或重新启用 C
```

“关闭逻辑插件和性能插件，恢复原主 DOM”可以作为 C 插件失败时的默认策略，但宿主仍应保留基础渲染和基础输入输出，不应让整个应用退出。

## 16. 冲突处理与急停

### 16.1 冲突分级

不是所有冲突都要停掉整个应用：

```text
可合并冲突：合并
可排序冲突：按规则排序
UI 布局冲突：交给用户调整
同一节点互斥替换：暂停冲突扩展
同一策略互斥接管：暂停冲突插件或交给 C 协调器
页面结构破坏：立即急停相关 Activation
```

### 16.2 冲突报告

冲突报告至少包含：

```text
冲突目标
冲突操作
涉及插件
涉及 Activation
当前采用的处理方式
可以暂停或替换的插件
恢复按钮
```

### 16.3 急停装置

宿主需要提供全局急停和局部急停：

```text
EmergencyStop::plugin(activation_id)
EmergencyStop::group(extension_group)
EmergencyStop::all_non_core()
```

急停顺序：

```text
禁止新调用
取消临时任务
停止后台任务
关闭 Sidecar
撤销注册句柄
重新解析页面树和布局
更新插件状态
```

急停必须幂等。重复点击不能再次破坏其它插件或宿主状态。

## 17. 新的装配系统选择

不继续使用原来的“手写整表装配”作为主系统，也不采用新旧两套系统同时回退。

推荐新系统命名为 `ActivationCoordinator`，由以下部分组成：

```text
PluginCatalog
  读取插件和 Package

DependencyCoordinator
  管理 requires / optional / after / conflicts

ActivationManager
  创建、暂停、恢复、停止 Activation

RegistrationHub
  统一登记所有 owner 和 disposer

ExtensionCoordinator
  管理页面、内容、逻辑和策略扩展

FailureSupervisor
  急停、回滚、状态报告和恢复
```

装配流程：

```text
读取 Package
  -> 创建 Activation
  -> 检查依赖和冲突
  -> prepare 永久型扩展
  -> 注册资源并收集 handles
  -> 启动 Sidecar
  -> 注册半永久型扩展
  -> Activation = Active
```

失败流程：

```text
停止接受新请求
  -> 逆序 dispose 已注册 handles
  -> 取消临时任务
  -> 关闭 Sidecar
  -> 恢复上一次稳定页面树
  -> Activation = Failed 或 Paused
```

`SeamManager` 可以作为历史名称保留，但不再承担整个系统的装配职责。`assemble_plugin_set` 应被逐步删除，而不是与新系统并行执行。

## 18. 最终边界

### 宿主必须提供

```text
稳定页面结构
可扩展目标 ID
内容动作协议
布局协调器
事件和服务总线
插件 Activation
RegistrationHandle
急停和恢复
基础渲染兜底
```

### 普通插件负责

```text
主题设计
视觉样式
颜色
动态效果
背景
TTS
记忆
提示词
业务页面
内容转换
```

### C 类协调插件负责

```text
领域内的内容合并
相似功能的仲裁
插件间的业务冲突判断
最终策略选择
用户可见的冲突解释
```

### 宿主保留的最低判断权

```text
是否允许注册
是否暂停扩展
是否执行急停
是否恢复基础页面
是否销毁 Activation
```

这是为了让插件系统在 C 插件或任意普通插件失败时仍然能够恢复，而不是为了让宿主重新接管产品设计。

## 19. 最终验收案例

至少用以下插件验收架构：

```text
主题插件：页面首次显示前提供整套颜色和样式
Live2D 插件：向 workspace 左侧注册可调整大小的动态区域
TTS 插件：注册回答完成自动播放和消息喇叭按钮
消息修改插件 A：向 AI 消息追加内容卡片
消息修改插件 B：向 AI 消息追加操作按钮
聊天信息修改器 C：协调 A 与 B 的提交结果
性能插件：提供消息渲染或缓存策略
```

必须验证：

1. 插件可以在不修改宿主业务源码的情况下扩展页面。
2. Live2D 区域出现后，聊天区按约束缩放并可手动调整。
3. TTS 能同时支持自动播放和单条消息按钮。
4. A、B、C 可以按协议协作。
5. 不可协调的修改会报告冲突并暂停相关扩展。
6. 停用任意插件后，只撤销该插件拥有的内容和逻辑。
7. C 或性能插件失败后，基础聊天页面仍可用。
8. 急停后页面恢复到没有相关插件时的稳定 DOM 结构。
9. 重启后永久型、半永久型和临时型状态符合各自定义。
10. 同一插件集合每次加载都得到确定结果。

## 20. 最终结论

Y20 的最终定位是：

> 一个不替用户设计产品的插件宿主。它提供稳定的页面结构、渲染能力、扩展协议、插件生命周期和故障恢复；所有具体的主题、样式、内容、动态效果、页面功能、逻辑修改和性能策略都由插件完成。

为了实现这一定位，Y20 不能只提供几个预留钩子，也不能让插件直接互相改写 DOM。它必须提供一套足够宽的、结构化的、可组合的页面和逻辑扩展运行时。

最终采用：

```text
ActivationCoordinator
RegistrationHandle
ExtensionTarget
ContentAction
LayoutRequest
领域协调器 C 插件
宿主级 FailureSupervisor
```

其中，C 插件负责领域判决，宿主负责最低限度的运行时裁决、急停和恢复。二者结合，才能同时满足“插件拥有设计权”和“多插件不会把页面弄乱”。

---

## 署名

GitHub Copilot
