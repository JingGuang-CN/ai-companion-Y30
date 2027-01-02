# YoruPrism 插件开发指南（第三方作者版）

> 定位：**只看本文档，不读宿主源码，即可写出能被 YoruPrism 装配并完成端到端集成的插件。**
> 版本：对应 M1/M2/M3 里程碑完成后的宿主契约（2026-08-25）。
> 若你的插件被装配引擎拒绝，请以本文"manifest 字段参考"与"常见校验错误"为准定位原因。

---

## 1. 插件是什么

插件 = 一个目录 + 一份 `manifest.json`。放在插件目录 `.yoruprism-data/plugins/<插件id>/` 下，
启动时宿主会：

1. **校验 manifest**（结构化检查，不通过则不装配、不启动，并给出可定位原因）；
2. 按 `depends` 拓扑排序后**装配**（注册服务/提示词/解析规则/事件订阅/UI/主题）；
3. 为声明了 `runtime.command` 的插件**启动 sidecar 进程**（NDJSON-RPC over stdio 通信）；
4. 进程崩溃时**自动重启**；插件被停用/卸载时**回收**其进程与全部贡献（注销插件贡献）。

### 1.1 启停控制

- 插件目录同级放一个 `<插件id>.enabled` 文件（可为空）表示**启用**；
- **兼容**：也接受 `<目录短名>.enabled`（历史样例用目录名命名，如目录 `config-demo` 配 `config-demo.enabled`）；
- 删除该文件并重启/重新装配 = 停用（进程被回收、贡献消失）；
- 也可以在应用设置里通过 `core.plugins.set_enabled` 控制（停用会同时清掉两种命名形式的标志）。

### 1.2 目录约定

允许访问的目录（占位符在装配时展开）：

| 占位符                                | 含义                                                |
| ------------------------------------- | --------------------------------------------------- |
| `{PLUGIN_DIR}`                        | 本插件目录（只读参照）                              |
| `{DATA_DIR}`                          | 宿主数据目录（持久化数据放这里）                    |
| `{runtime:python}`                    | python 解释器路径（自动探测；找不到保持字面量）     |
| `{runtime:python:exec}`               | 同 `{runtime:python}`（`:exec` 后缀仅为兼容旧格式） |
| `{runtime:node}` / `{runtime:nodejs}` | node 解释器路径（自动探测）                         |
| `{runtime:rustc}`                     | rustc 路径（自动探测）                              |
| `{runtime:插件id:env:KEY}`            | 读取**资源插件**声明的 env 里某个键（见 §2.2）      |

---

## 2. manifest.json 字段参考

```jsonc
{
  "id": "my-plugin",          // 必填。全局唯一。
  "name": "我的插件",          // 必填。展示名。
  "version": "1.0.0",         // 必填。
  "description": "说明",       // 可选。
  "author": "作者",            // 可选。
  "icon": "icon.png",          // 可选。
  "kind": "python",            // 必填。python / js / rust / wasm / resource（见 §3）。
  "entry": "main.py",          // 可选（与 runtime.command 二选一或都给，以 runtime 为准）。

  "depends": ["resource-live2d-sdk"],          // 可选。依赖的插件 id（数组，或 [{id,version}]）。
  "provides": [                                 // 可选。本插件提供的能力名。
    { "name": "live2d", "version": "1.0" }
  ],

  "runtime": {                                  // 进程型插件必填（resource 可省）。
    "command": "{runtime:python}",              // 可执行命令（支持占位符）。
    "args": ["{PLUGIN_DIR}/main.py"],           // 可选。启动参数。
    "env": { "KEY": "value" },                  // 可选。环境变量（支持占位符）。
    "protocol": "1.0.0"                         // 可选。RPC 协议版本（默认 1.0.0）。
  },

  "ui": {                                       // 可选。UI 声明。
    "slots": ["my-panel"],                      // ★ 自定义槽位必须在这里声明（见 §4）。
    "entries": [                                 // 侧边栏菜单/页面条目。
      {
        "id": "viewer", "slot": "my-panel", "order": 0,
        "kind": "panel", "title": "查看器",
        "service": "live2d", "method": "render", "renderer": "canvas"
      }
    ],
    "overlays": [                                // 覆盖层（背景/浮层，见 §4.2）。
      { "id": "status", "slot": "float", "title": "状态", "content": "<div>{x}</div>" }
    ]
  },

  "theme": {                                    // 可选。主题贡献（CSS 变量/整段 CSS）。
    "name": "主题名", "description": "...",
    "layer": "colors",                          // colors / buttons / chat / layout / default。
    "order": 10,                                 // 同层内排序（小者先）。
    "tokens": { "light": { "--accent": "#123456" }, "dark": { "--accent": "#abcdef" } },
    "css": "theme.css"                           // 可选。相对插件目录的 CSS 文件，整段注入。
  },

  "permissions": [                              // 可选。声明型权限（当前记录并展示，不做强制）。
    { "type": "read_path",  "path": "{PLUGIN_DIR}/models" },
    { "type": "write_path", "path": "{DATA_DIR}/out" },
    { "type": "network" },
    { "type": "secret",     "name": "mqtt_broker_url" },
    { "type": "service",    "name": "command" },
    { "type": "ui_slot",    "slot": "my-panel" }  // 槽位权限：槽位须在 ui.slots 声明过。
  ],

  "subscribes": [                               // 可选。事件订阅（RPC 通知，见 §5）。
    { "topic": "core.session.start", "method": "on_session_start" }
  ],

  "prompts": [                                  // 可选。提示词贡献。
    { "id": "intro", "name": "介绍", "kind": "system", "content": "...", "tags": [] }
  ],

  "parses": [                                   // 可选。内容解析规则。
    { "id": "cmd", "name": "命令", "pattern": "^/start", "description": "" }
  ],

  "content": [                                  // 可选。前端内容组件（锚点管线）。
    { "id": "quick-settings", "anchor": "sidebar.top", "order": 0,
      "title": "快捷设置", "html": "<div>...</div>" }
  ]
}
```

兼容提示：旧 `plugin.json`（同结构）同样支持；`subscribes` 也接受 `event`/`handler` 键名；
提示词 `kind` 也接受 `role`（映射为 Role）。

---

## 3. 五种插件形态

| kind       | 含义                                                                                | 是否需要 runtime.command            |
| ---------- | ----------------------------------------------------------------------------------- | ----------------------------------- |
| `python`   | Python 插件，装配时以 `{runtime:python}` 启动 sidecar                               | 需要                                |
| `js`       | Node 插件，以 `{runtime:node}` 启动                                                 | 需要                                |
| `rust`     | Rust 插件，`command` 指向已编译的可执行文件                                         | 需要                                |
| `wasm`     | 声明为 WASM 形态（当前仍以 sidecar 进程方式启动，真实沙箱后续补齐）                 | 需要                                |
| `resource` | **资源包**：不提供进程，只提供能力（provides）与环境变量，供其它插件 `depends` 引用 | 不需要（runtime 可省/command 可空） |

> 实现边界：`wasm`/`js` 形态目前仍是"普通 sidecar 进程"的启动方式，并非沙箱；
> 权限（permissions）当前是**声明与展示**，宿主不强制拦截。二者都会在生态成熟后补安全层。

**进程协议（sidecar 插件）**：stdin/stdout 走 NDJSON-RPC 行协议。
宿主发给插件：`{"jsonrpc":"2.0","method":"事件方法名","params":{...},"id":N}`。
插件回复（按 id 匹配响应）：`{"jsonrpc":"2.0","id":N,"result":...}`。
事件通知（订阅分发）：`"id":0` 的广播，插件不必回执；插件也可向宿主回 `{"host":true,...}` 反向调用。

---

## 4. 槽位（插件能"画"在哪）

槽位是宿主承诺的 UI 注入点。**两档固定 + 自定义开放**，另有一层**内容组件锚点管线**（见 §4.3）。

### 4.1 固定槽位

| 槽位         | 宿主如何处理                                                  |
| ------------ | ------------------------------------------------------------- |
| `background` | 铺最底、不挡交互（pointer-events:none），装 Live2D/粒子等背景 |
| `float`      | 可拖浮层卡片（默认右上）                                      |

### 4.2 自定义槽位（M2：槽位可注册）

想往宿主**没有预留**的区域输出？**在 `ui.slots` 里声明即可**，宿主自动放行：

```jsonc
"ui": { "slots": ["my-panel", "device-list"], "entries": [ ... ] }
```

- 声明即注册：前端会把未知槽位的内容渲染进带 `data-overlay-slot="my-panel"` 的通用容器，不丢弃；
  菜单条目（`entries`）会出现在顶部导航栏，可点击打开。
- **凡是在 `ui.entries[*].slot` / `ui.overlays[*].slot` / `permissions ui_slot` 里出现的槽位，
  都必须已在 `ui.slots` 声明**（或属于固定槽位），否则装配校验直接拒绝并提示你补声明。

> 已知语义边界：所有覆盖层内容都以沙箱 iframe（opaque origin）渲染；
> 插件不能直接改宿主 DOM，只能通过覆盖层/条目/主题/`core.ui.hook` 注入。

### 4.3 内容组件锚点（前端组件级扩展）

插件可以往宿主**内容锚点**投递自包含 HTML 组件（manifest `content` 字段）：

```jsonc
"content": [
  { "id": "quick-settings", "anchor": "sidebar.top", "order": 0,
    "title": "快捷设置", "html": "<div>...</div>" }
]
```

- **宿主预留锚点**（渲染进真实 UI 孔位）：`sidebar.top`（侧栏顶部）、`workspace.header`（工作区头部）、`workspace.footer`（工作区底部）；
- **未预留锚点**自由声明，宿主不拒绝：内容渲染进带 `data-content-anchor="<锚点名>"` 的通用回退容器；
- 组件以**沙箱 iframe（opaque origin）**承载 `html` 字段内容（自包含文档），可运行轻量脚本，不能碰宿主 DOM；
- 停用/暂停/卸载 = 注销插件贡献：孔位清空，宿主布局不受影响。

查询端点：`core.content.list` 返回全部条目（暂停插件的条目自动隐藏）与 `known_anchors`。
宿主在线重扫插件目录：`core.plugins.rescan`（新增/删除插件目录后无需重启宿主）。

---

## 5. 事件订阅

`subscribes` 声明 `topic + method`。事件经宿主广播：只有匹配 topic 的插件会被通知
（精确匹配，或订阅 `xxx:*` 前缀通配）。插件侧收到后在 `method` 里处理。

**暂停语义（M3）**：插件被 `pause` 后，宿主不再向它派发事件，它的服务/提示词/解析/UI/主题
贡献对查询端隐藏（进程保留，resume 后恢复）。

---

## 6. 生命周期与失败处理

- **装配**：校验 → 拓扑排序 → 注册贡献 → 启动进程。校验失败 → 进入"失败清单"，
  原因可通过日志查看（`Error` 级，含具体字段定位）。
- **崩溃重启**：进程意外退出会被自动启动（日志含"崩溃后已重启"）。
- **暂停/恢复（M3）**：
  - `pause {"plugin_id":"x"}`：软暂停 —— 冻结事件分发、隐藏其全部贡献（服务/提示词/解析/UI/主题）、
    拒绝直调（resolve/invoke 报"已暂停"），进程保留；
  - `resume {"plugin_id":"x"}`：恢复。也可以查 `core.runtime.readiness` 看暂停提供者导致的依赖缺失。
- **停用/卸载**：回收进程 + 卸掉全部贡献（卸载 = 注销插件贡献，宿主本体只读，无需"还原"）。

---

## 7. 调试

1. **日志**：宿主日志（`ERROR`/`WARN`）会给出装配失败与 `manifest 校验失败` 的具体原因；
2. **查询端点**（均可 RPC 调用）：
   - `core.plugins.list`：插件清单与状态；
   - `core.runtime.services` / `prompts` / `parsers` / `events` / `sidecars`：已注册贡献；
   - `core.ui.slots.list`：当前全部槽位（固定 + 已注册自定义 + 使用者列表）；
   - `core.ui.hook.list`：插件注册的 DOM 钩子。
3. **边跑边看**：python 插件的 `print` 会进进程 stdout，宿主按 NDJSON 行读取；非法行不会毁会话。

---

## 8. 一个最小可跑样例（python）

```jsonc
// .yoruprism-data/plugins/hello-world/manifest.json
{
  "id": "hello-world",
  "name": "Hello World",
  "version": "1.0.0",
  "kind": "python",
  "runtime": { "command": "{runtime:python}", "args": ["{PLUGIN_DIR}/plugin.py"] },
  "subscribes": [ { "topic": "core.session.start", "method": "on_start" } ],
  "prompts": [ { "id": "intro", "name": "介绍", "kind": "system",
                 "content": "你可以调用 hello.say 打招呼。" } ]
}
```

```python
# .yoruprism-data/plugins/hello-world/plugin.py
import sys

def on_start(_params):
    return {"pong": True}

if __name__ == "__main__":
    for line in sys.stdin:
        print(line, flush=True)  # NDJSON 回显：host 侧调试最小可用
```

然后在目录放一个空的 `hello-world.enabled` 文件，重启宿主即可被装配。

---

## 9. 常见校验错误速查

| 错误信息（节选）                                             | 修法                                          |
| ------------------------------------------------------------ | --------------------------------------------- |
| `name 不能为空` / `version 不能为空`                         | 补齐必填字段                                  |
| `形态 Python 必须声明 runtime.command`                       | 给 runtime.command 填可执行命令（可用占位符） |
| `槽位 'x' 未声明 —— 请在 ui.slots 数组里声明`                | 把槽位加进 `ui.slots`                         |
| `ui.entries: id 'x' 重复` / `ui.entries: 存在 id 为空的条目` | entry 的 id 全屋唯一且非空                    |
| `subscribes: topic 与 method 不能为空`                       | 订阅须成对给出                                |
| `未知插件形态`                                               | kind 只能是 python/js/rust/wasm/resource      |
