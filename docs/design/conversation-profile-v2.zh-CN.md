# 对话档案 v2 数据模型

对话档案用于隔离不同对话的参数、角色状态与功能开关。`ConversationProfile` 负责序列化及存储，`ProfileV2` 负责点分键访问、预设和兼容迁移。产品中的人格、情绪、关系与主动互动均通过对应配置和状态保留。

## 1. 组件关系

```mermaid
flowchart LR
  Settings["设置界面与新建对话"] --> ProfileV2["ProfileV2 配置接口"]
  ProfileV2 --> Profile["ConversationProfile"]
  Profile --> Preferences[("SharedPreferences / p:cid")]
  ProfileV2 --> Parameters["YoruPrismParams"]
  ProfileV2 --> Character["角色状态与提示词注入"]
  ProfileV2 --> Memory["记忆配置"]
  ProfileV2 --> Heartbeat["心跳与主动消息"]
  ProfileV2 --> Notify["通知配置"]
```

## 2. 存储结构

偏好文件为 `yoruprism_conversation_profiles`，记录键为 `p:<cid>`。以下 JSON 展示主要字段；数值配置以字符串形式存储。

```json
{
  "v": 2,
  "preset": "companion",
  "inject": true,
  "whitelistMode": false,
  "whitelist": [],
  "values": "trust=100|...",
  "overrides": {
    "param:hb_peak_hours": "1.5",
    "api:model": "deepseek-chat"
  },
  "cfg": {
    "character.inject": "1",
    "character.l3": "0",
    "character.tick": "1",
    "character.behavior": "1",
    "memory.enabled": "1",
    "memory.summaryEvery": "12",
    "params.hb_peak_hours": "1.5",
    "heartbeat.proactive": "1",
    "heartbeat.enabled": "1",
    "notify.enabled": "1",
    "diag.logLevel": "常规",
    "storage.imageLimit": "200"
  },
  "lastConfigHash": "",
  "lastFullHash": "",
  "lastExitAt": 0,
  "exitCount": 0,
  "lastExitReason": ""
}
```

| 字段                                        | 含义                                             |
| ------------------------------------------- | ------------------------------------------------ |
| `v`                                         | JSON 模型版本                                    |
| `preset`                                    | `companion`、`codex` 或 `custom`；旧数据可能为空 |
| `cfg`                                       | 按功能前缀组织的扁平配置表                       |
| `values`                                    | 角色变量序列化快照                               |
| `overrides`                                 | 保留兼容的域覆盖数据                             |
| `inject`、`whitelistMode`、`whitelist`      | 兼容角色注入与白名单字段                         |
| `lastConfigHash`、`lastFullHash`            | 配置与完整状态摘要                               |
| `lastExitAt`、`exitCount`、`lastExitReason` | 对话退出结算信息                                 |

## 3. 配置分组

| 前缀               | 范围                           | 代表字段                                           |
| ------------------ | ------------------------------ | -------------------------------------------------- |
| `character.*`      | 角色注入、演化、行为与可见性   | `inject`、`l3`、`tick`、`behavior`、`hungerHidden` |
| `memory.*`         | 向量记忆与总结                 | `enabled`、`summaryEvery`、`summaryTop`            |
| `params.*`         | 参数定义表的值                 | `params.hb_peak_hours`                             |
| `heartbeat.*`      | 心跳与主动消息开关             | `enabled`、`proactive`                             |
| `notify.*`         | 通知捕获与后处理               | `enabled`、`proactive`、`toMemory`                 |
| `diag.*`           | 日志和诊断显示                 | `logLevel`、`openBox`、`overlay`                   |
| `storage.*`        | 存储相关配置                   | `imageLimit`                                       |
| `prompts.keys.*`   | 按内置 key 配置提示词开关      | `prompts.keys.gate.system`                         |
| `prompts.custom.*` | 按正文摘要配置自定义提示词开关 | `prompts.custom.<sha>`                             |

心跳数值参数统一保存在 `params.hb_*` 中；`heartbeat.*` 保存布尔开关。自定义提示词标识由正文的 SHA-256 摘要前 12 个十六进制字符生成，用于稳定关联配置，不作为安全边界。

## 4. 读取与写入契约

数值参数的优先级依次为 v2 配置、旧覆盖、全局配置、代码默认值，随后执行范围限制。提示词开关缺少对话键时回退到全局值。

档案完整性由 `ProfileV2.isComplete` 判定：主要功能键必须存在，并且至少包含一个 `params.*` 参数。完整档案的参数写入使用 `cfg`；不完整档案保留旧覆盖和全局写入分支。详见[参数使用指南](../guides/conversation-profiles.zh-CN.md)。

`ConversationProfile.get` 使用对话 ID 与原始 JSON 的单槽缓存。原始字符串变化后重新解析；缓存不改变存储或优先级规则。

## 5. 预设与对话创建

```mermaid
sequenceDiagram
  participant UI as 对话列表
  participant VM as ChatViewModel
  participant DB as ConversationDao
  participant Profile as ProfileV2
  UI->>VM: newConversation(preset)
  VM->>DB: 创建对话记录
  DB-->>VM: cid
  VM->>VM: selectConversation(cid)
  VM->>Profile: applyPreset(cid, preset)
  Profile-->>VM: 配置快照
  VM-->>UI: 显示新对话
```

预设需要在选中目标对话后应用，以便依赖当前对话的设置接口使用正确的作用域。`companion` 启用角色注入并使用相应全局初始化值；`codex` 关闭角色演化、向量记忆和主动消息等功能。`custom` 表示配置已自定义。

## 6. 每对话心跳状态

```mermaid
flowchart TD
  Service["YoruPrismForegroundService"] --> Runner["HeartbeatRunner 基准循环"]
  Runner --> IDs["读取全部对话 ID"]
  IDs --> Enabled{"该对话心跳与主动消息已启用？"}
  Enabled -->|否| Next["检查下一对话"]
  Enabled -->|是| Due{"达到该对话采样间隔？"}
  Due -->|否| Next
  Due -->|是| Sample["按 cid 读取参数、关系与额度"]
  Sample --> Gate["采样、模型判定与生成"]
  Gate --> Persist["按 cid 保存消息与审计"]
  Persist --> Next
```

| 数据类别       | 键规则或组件                                                |
| -------------- | ----------------------------------------------------------- |
| 关系与时间锚点 | `c<cid>.k`、`.mood`、`.last_user`、`.last_proactive`        |
| 模型门状态     | `c<cid>.last_gate_at`、`.gate_attempts`、`.gate_allowed`    |
| 当日额度       | `DailyQuota` 中按 `cid` 保存的 `spent`、`debt`、`spent_day` |
| 审计           | `lines.c<cid>`                                              |
| 通知导航       | `PendingIntent` 包含对话 ID，并使用对应 requestCode         |

基准循环与各对话的 `hb_tick_sec` 分离。设置操作使用 `last_settings_touch`，不计作用户消息时间。角色变量写入使用状态所属的 `cid`，避免切换对话时写入错误作用域。

## 7. 兼容迁移

`ProfileV2.ensureMigrated` 根据迁移标志处理已有档案。迁移将旧 `param:*` 覆盖映射到 `params.*`，再补齐缺少的功能配置。完全没有配置和覆盖的旧档案保留回退行为。旧字段仍可读取。

心跳状态与额度的迁移由各自组件完成。迁移时需区分尚未提交的 Editor 修改与已存储值，避免覆盖原始时间锚点。

## 8. 界面分组

档案页按功能展示提示词、情感、记忆、参数、心跳与触达、消息助手、诊断及存储。心跳数值参数虽然存于 `params.hb_*`，在界面上与 `heartbeat.*` 开关同组。即时概率和判定计数属于运行状态，不应与配置默认值混淆。
