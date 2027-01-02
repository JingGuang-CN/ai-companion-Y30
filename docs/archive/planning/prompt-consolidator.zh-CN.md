# 提示词整合插件 规划文档

> Historical archive / 历史归档：保留原始结论及验证记录；当前开发入口见 [Documentation](../../README.md)。
>
> 插件 ID：`prompt-consolidator`
> Kind：`lua`（L3 高权限）
> 目标：将 Y30 中分散在各插件的提示词进行统一管理与展示，并提供用户自定义入口。

---

## 一、设计前提（基于 Y20/Y30 架构分析）

### 1.1 当前提示词架构

Y30 当前提示词系统分两层：

- **PromptStore**（`plugin_runtime.rs`）：内存态，存储所有提示词条目
  - `prompts`：全部条目（含用户自有 + 插件贡献）
  - 插件贡献条目：`readonly: true`，ID 格式 `{plugin_id}.{prompt_id}`
  - 卸载插件时调用 `drop_plugin_prompts()` 从内存移除
- **`core.runtime.prompts`**（RPC 端点）：仅返回**启用中**的提示词列表，无 CRUD 操作
- **Y20 有 `core.prompts`**：提供 `list_all`、`add`、`update`、`remove`、`toggle`、`validate`、`restore_backup` 等完整 CRUD
- **Y30 暂无**：`core.prompts` 的 CRUD 端点（这是一个缺口）

### 1.2 关键差异

| 维度                   | Y20                             | Y30 当前                       |
| ---------------------- | ------------------------------- | ------------------------------ |
| 提示词 CRUD            | `core.prompts`（完整）          | `core.runtime.prompts`（只读） |
| 回收站/备份            | 有（`prompt_backups.json`）     | 无                             |
| 工厂备份（恢复出厂）   | 有（`factory_entries`）         | 无                             |
| 稳定性校验（validate） | 有                              | 无                             |
| 插件扫描其他插件提示词 | 无（由 host 直接加载 manifest） | 无（需插件自己发现）           |

### 1.3 L3 权限含义

L3 = 较高权限，允许：

- 读写 `{DATA_DIR}` 目录（持久化配置和缓存）
- 读取其他插件的 manifest（扫描其 `prompts` 字段）
- 调用宿主白名单 RPC（`core.ui.*`、`core.plugins.*`）
- 修改宿主装配引擎中的 PromptStore（通过 RPC 回调）

---

## 二、插件整体架构

```text
┌─────────────────────────────────────────────────────┐
│  prompt-consolidator (Lua L3)                        │
│                                                       │
│  ┌──────────────┐  ┌──────────────┐  ┌───────────┐  │
│  │  Lua Script  │  │  renderer.jsx│  │ manifest  │  │
│  │  (theme.lua) │  │              │  │           │  │
│  └──────┬───────┘  └──────┬───────┘  └──────┬────┘  │
│         │                 │                   │       │
│         ▼                 ▼                   ▼       │
│  ┌──────────────────────────────────────────────────┐ │
│  │  y30_dispatch(method, params, cfg)               │ │
│  │  ├─ prompt.list       列出所有提示词              │ │
│  │  ├─ prompt.scan       扫描所有插件的提示词         │ │
│  │  ├─ prompt.user.add   新增用户自定义提示词         │ │
│  │  ├─ prompt.user.update 更新用户提示词              │ │
│  │  ├─ prompt.user.remove 删除用户提示词              │ │
│  │  ├─ prompt.factory.reset 恢复出厂（针对插件提示词） │ │
│  │  └─ prompt.backup.restore 从本地备份恢复           │ │
│  └──────────────────────────────────────────────────┘ │
└─────────────────────────────────────────────────────┘
           │
           ▼
┌─────────────────────────────────────────────────────┐
│  宿主 PromptStore (内存，只读感知)                     │
│  - 插件贡献提示词（readonly）                          │
│  - 用户自有提示词（通过 prompt.user.* 操作写回）       │
└─────────────────────────────────────────────────────┘
```

---

## 三、功能设计

### 3.1 核心功能

#### F1：提示词整合展示（默认两栏）

**用户提示词**（用户自有，可增删改）

- 分组：系统提示词 / 用户提示词 / 角色人设
- 支持新增、编辑、删除、启用/停用
- 删除时创建本地备份（Lua 层管理，写入磁盘 `{DATA_DIR}/prompt-consolidator/backups.json`）

**系统提示词**（插件贡献的只读部分）

- 来自各插件 manifest 的 `prompts` 字段
- 只读展示（`readonly`）
- 支持「恢复出厂」：回到插件 manifest 声明的原始内容

#### F2：扫描其他插件提示词

- 启动时扫描所有已装配插件的 manifest，收集 `prompts` 数组
- 实时更新：监听 `y30:plugins-changed` 事件后重新扫描
- 每个插件贡献的提示词以**来源插件**为分组标题
- 显示格式：`[插件名] 提示词名` — 内容预览

#### F3：自定义提示词模块

- 用户可在页面上直接新增一条提示词
- 选择类型（系统提示词 / 用户提示词 / 角色人设）
- 新增内容即时生效（通过 `core.prompts.add` 或本地持久化后同步）

#### F4：变更与撤销

**撤销（Undo）**：

- 本地维护一个操作历史栈（`{DATA_DIR}/prompt-consolidator/history.json`）
- 最多保留 20 条历史记录
- 支持「撤销上一步操作」（重新插入被删除的条目，或恢复覆盖前的内容）

**恢复出厂（Reset to Factory）**：

- 仅针对**插件贡献的提示词**
- 从扫描到的原始 manifest 内容恢复（不依赖宿主内存中的 factory_entries，因为 Y30 没有）
- 用户自拟提示词不支持此操作

**回收站**：

- 删除的提示词进入本地回收站（`backups.json`）
- 最多保留 10 条，旧的自动丢弃
- 支持一键恢复

#### F5：侧边栏注册

- 注册到 `sidebar.menu` 槽位
- 入口标题：「提示词整合」
- 图标：使用 `edit` 或 `chat` 图标

---

### 3.2 数据持久化

```text
{DATA_DIR}/prompt-consolidator/
├── config.json        # 插件配置（默认展开状态、过滤条件等）
├── backups.json       # 用户删除/覆盖操作的备份（回收站）
└── history.json       # 操作历史（支持撤销）
```

---

## 四、manifest.json 设计

```json
{
  "id": "prompt-consolidator",
  "name": "提示词整合",
  "version": "1.0.0",
  "description": "整合所有插件提示词与用户自定义提示词，提供统一编辑界面。扫描其他插件提示词，支持新增/编辑/删除/撤销/恢复出厂。",
  "author": "Y30",
  "kind": "lua",
  "permissions": [
    { "type": "read_path", "path": "{DATA_DIR}/prompt-consolidator" },
    { "type": "write_path", "path": "{DATA_DIR}/prompt-consolidator" },
    { "type": "read_path", "path": "{DATA_DIR}/plugins" },
    { "type": "service", "name": "core.runtime.prompts" },
    { "type": "service", "name": "core.plugins.list" },
    { "type": "ui_slot", "slot": "sidebar.menu" }
  ],
  "ui": {
    "slots": ["sidebar.menu"],
    "entries": [
      {
        "id": "prompt-consolidator.page",
        "slot": "sidebar.menu",
        "order": 20,
        "kind": "flag",
        "title": "提示词整合",
        "service": "prompt-consolidator",
        "method": "invoke",
        "renderer": "prompt-consolidator",
        "source": "renderer.jsx",
        "icon": "edit"
      }
    ],
    "overlays": []
  },
  "prompts": [
    {
      "id": "intro",
      "name": "提示词整合介绍",
      "kind": "system",
      "content": "【提示词整合】本插件整合并管理所有提示词，包括用户自定义提示词和插件贡献的提示词。支持新增、编辑、删除、恢复出厂等操作。",
      "tags": ["提示词", "整合", "管理"]
    }
  ],
  "subscribes": [
    { "topic": "core.session.start", "method": "on_session_start" }
  ]
}
```

---

## 五、Lua 脚本设计（`theme.lua`）

### 5.1 契约

```lua
-- 宿主注入：
--   y30_dispatch(method, params, cfg) -> { result, persist }
--   y30_probe(tag, stat, data)       -- 探针，落盘 debug 日志
--
-- cfg = 宿主注入的持久化配置（{ backups, history, filter }），Lua 只读
-- persist = 需要宿主写入的配置补丁，宿主负责持久化

local PLUGIN_ID = "prompt-consolidator"
```

### 5.2 方法列表

| 方法             | 参数                             | 返回值                                        | 说明                            |
| ---------------- | -------------------------------- | --------------------------------------------- | ------------------------------- |
| `invoke`         | `{}`                             | `{ status, plugin, version }`                 | 入口方法，提示前端使用其他方法  |
| `list`           | `{ kind? }`                      | `{ prompts: [...], groups: [...] }`           | 列出所有提示词，按类型分组      |
| `scan`           | `{}`                             | `{ plugins: [{ id, name, prompts: [...] }] }` | 扫描所有插件的 manifest.prompts |
| `user.add`       | `{ name, kind, content, tags? }` | `{ id }`                                      | 新增用户提示词                  |
| `user.update`    | `{ id, name, content, tags? }`   | `{ ok }`                                      | 更新用户提示词                  |
| `user.remove`    | `{ id }`                         | `{ ok, backup_id }`                           | 删除用户提示词，创建备份        |
| `factory.reset`  | `{ id }`                         | `{ ok, original_content }`                    | 恢复出厂（插件提示词）          |
| `backup.restore` | `{ backup_id }`                  | `{ ok, restored_id }`                         | 从回收站恢复                    |
| `undo`           | `{}`                             | `{ ok, restored_action }`                     | 撤销上一步操作                  |
| `get_backups`    | `{}`                             | `{ backups: [...] }`                          | 列出回收站                      |
| `get_history`    | `{}`                             | `{ history: [...] }`                          | 列出操作历史                    |

### 5.3 提示词分组

```lua
local KIND_GROUPS = {
  system    = { label = "系统提示词", emptyHint = "..." },
  role      = { label = "角色人设",   emptyHint = "..." },
  user_template = { label = "用户提示词", emptyHint = "..." },
}
```

---

## 六、renderer.jsx 设计

### 6.1 页面结构

```text
┌─────────────────────────────────────────────────────────┐
│  提示词整合                              [+ 新增提示词]   │
├─────────────────────────────────────────────────────────┤
│  [系统提示词]  [用户提示词]  [角色人设]  [插件贡献]      │  ← 标签页
├─────────────────────────────────────────────────────────┤
│                                                         │
│  ┌─ 系统提示词 (2条) ──────────────────────────────┐    │
│  │                                                   │    │
│  │  ┌─ 我的系统指令 ───────────────────────┐        │    │
│  │  │ [系统] 已启用  编辑  删除              │        │    │
│  │  │ 这是用户自定义的系统提示词内容...      │        │    │
│  │  └──────────────────────────────────────┘        │    │
│  │  ┌─ 工具调用说明 ───────────────────────┐        │    │
│  │  │ [系统·插件:ai-chat] 🔒               │        │    │
│  │  │ 你有权调用 run_command 工具...        │        │    │
│  │  └──────────────────────────────────────┘        │    │
│  └───────────────────────────────────────────────────┘    │
│                                                         │
│  ┌─ 插件贡献提示词 (来自 ai-chat) ───────────────┐      │
│  │  [只读，可恢复出厂]                             │      │
│  │  ...                                           │      │
│  └──────────────────────────────────────────────────┘      │
│                                                         │
│  [撤销]  [回收站]  [扫描其他插件]                         │
└─────────────────────────────────────────────────────────┘
```

### 6.2 与宿主通信

```javascript
// 通过 core.plugin.service.invoke 调用宿主服务
function rpc(method, params = {}) {
  return window.Y30.rpc("core.plugin.service.invoke", {
    service: "prompt-consolidator",
    method,
    params
  })
}

// 扫描其他插件提示词
async function scanPlugins() {
  const res = await rpc("scan", {})
  // 返回 { plugins: [{ id, name, prompts: [...] }] }
}

// 获取所有提示词
async function listPrompts() {
  const res = await rpc("list", {})
  // 返回 { prompts: [...], groups: [...] }
}
```

### 6.3 状态管理

```javascript
const [activeTab, setActiveTab] = useState('system') // system | role | user_template | plugin
const [prompts, setPrompts] = useState([])
const [pluginPrompts, setPluginPrompts] = useState([])
const [backups, setBackups] = useState([])
const [history, setHistory] = useState([])
const [expanded, setExpanded] = useState(null)
const [adding, setAdding] = useState(null) // kind or null
const [err, setErr] = useState('')
```

---

## 七、与 Y30 现有架构的对接缺口

### 7.1 需要补充的宿主能力

当前 Y30 的 `PromptStore` 缺少以下能力，需要在宿主侧补充（或通过 Lua 插件自己管理）：

| 能力                          | Y20                  | Y30 现状 | 插件侧方案                         |
| ----------------------------- | -------------------- | -------- | ---------------------------------- |
| `core.prompts.add`            | ✅                   | ❌       | 插件本地持久化 + 通知宿主重新装配  |
| `core.prompts.update`         | ✅                   | ❌       | 插件本地持久化 + 通知宿主重新装配  |
| `core.prompts.remove`         | ✅                   | ❌       | 插件本地持久化 + 通知宿主重新装配  |
| `core.prompts.restore_backup` | ✅                   | ❌       | 插件本地管理                       |
| `core.prompts.validate`       | ✅                   | ❌       | 插件不做强校验，仅提示             |
| 插件提示词出厂备份            | ✅ `factory_entries` | ❌       | 插件自己扫描 manifest 保存原始版本 |

### 7.2 方案选择

**推荐方案：插件自管理 + 异步同步**

Lua 插件自己管理全部 CRUD（本地持久化到 `{DATA_DIR}/prompt-consolidator/`），不依赖宿主 `core.prompts` 的缺失能力。

- **用户提示词**：插件本地读写，在每次聊天前通过 `core.event.collect` 收集并注入（如果需要实时生效）
- **插件贡献提示词**：启动时扫描所有已装配插件的 manifest，保存原始内容到本地（作为"出厂备份"）
- **恢复出厂**：从本地保存的原始 manifest 内容恢复，不依赖宿主内存

> **注意**：如果用户提示词需要真正注入到聊天的 System Prompt，则需要宿主侧支持 `core.prompts` 的 CRUD。若此能力暂不补齐，则本插件仅提供**管理和展示**能力，用户提示词的注入需等待宿主补齐。

---

## 八、目录结构

```text
pack/plugins/prompt-consolidator/
├── manifest.json          # 插件清单
├── theme.lua              # Lua 主逻辑（y30_dispatch 入口）
└── renderer.jsx           # 前端渲染器
```

---

## 九、实现步骤

1. **创建目录和 manifest**
   - 在 `pack/plugins/prompt-consolidator/` 创建 `manifest.json`
   - 声明 `kind: "lua"`、`ui.slots: ["sidebar.menu"]`、一个 sidebar entry

2. **编写 `theme.lua`**
   - 实现 `y30_dispatch` 入口
   - 实现 `list`、`scan`、`user.add/update/remove`、`factory.reset`、`backup.restore`、`undo` 等方法
   - 本地持久化：`{DATA_DIR}/prompt-consolidator/config.json`、`backups.json`、`history.json`

3. **编写 `renderer.jsx`**
   - 标签页切换（系统/用户/角色/插件）
   - 提示词卡片（编辑/删除/恢复出厂）
   - 新增表单
   - 回收站面板
   - 扫描其他插件按钮

4. **创建 `.enabled` 文件并测试**
   - 在目录同级创建 `prompt-consolidator.enabled`
   - 重启宿主，验证侧边栏入口、提示词列表、扫描功能

---

## 十、风险与边界

1. **Y30 缺少 `core.prompts` CRUD**：用户自定义提示词无法真正注入聊天 System Prompt，只能本地管理。这是宿主侧缺口，插件无法绕过。
2. **扫描其他插件 manifest**：需要读取 `{DATA_DIR}/plugins/<plugin_id>/manifest.json`，权限声明 `read_path`。
3. **恢复出厂**：依赖插件启动时保存的 manifest 副本，而非宿主内存中的 `factory_entries`（Y30 无此功能）。
4. **L3 权限**：当前 Y30 的 permissions 是声明型，不做强制拦截，所以 L3 不会带来额外安全限制，只需在 manifest 中声明即可。

---

_规划完毕，等待确认后再开始实现。_
