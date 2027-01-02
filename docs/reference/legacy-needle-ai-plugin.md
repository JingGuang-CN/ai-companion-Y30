# Needle AI 执行中枢 - 使用文档

> 为云端 AI 提供本地执行能力的 YoruPrism 插件

## 📋 目录

- [概述](#概述)
- [快速开始](#快速开始)
- [钩子 API 参考](#钩子-api-参考)
- [插件调用示例](#插件调用示例)
- [配置文件](#配置文件)
- [故障排查](#故障排查)

---

## 概述

Needle AI 执行中枢是 YoruPrism 的**本地执行代理**，为云端 AI 提供：

| 能力        | 说明                       |
| ----------- | -------------------------- |
| 🧠 记忆管理 | 存储、搜索、检索记忆       |
| 📁 文件操作 | 读取、写入、监控文件       |
| ⚡ 命令执行 | 执行系统命令、后台进程     |
| 🔧 工具调用 | 注册和调用各种工具         |
| 📊 数据提取 | 结构化提取、摘要、实体识别 |
| 🌐 网络请求 | HTTP 请求、文件下载        |
| 📡 事件总线 | 订阅和发布事件             |
| 🔍 上下文   | 管理对话上下文             |

---

## 快速开始

### 1. 安装依赖

```powershell
# 进入 YoruPrism 插件目录
cd .yoruprism-data\plugins

# 创建插件目录
mkdir needle-ai
cd needle-ai

# 安装 Needle Python 包
pip install cactus-needle
```

### 2. 创建插件文件

将以下文件放入 `needle-ai/` 目录：

```text
needle-ai/
├── manifest.json      # 插件清单（见上文）
├── plugin.py          # 主程序（见上文）
└── needle.png         # 图标（可选）
```

### 3. 启用插件

```powershell
# 创建启用标志
echo. > needle-ai.enabled

# 重启 YoruPrism
```

### 4. 验证安装

在 YoruPrism 中执行：

```json
{
  "jsonrpc": "2.0",
  "id": 1,
  "method": "core.plugins.list"
}
```

应看到 `needle-ai` 在列表中。

---

## 钩子 API 参考

### 🧠 记忆钩子

#### `memory.store` - 存储记忆

```json
{
  "hook": "memory.store",
  "args": {
    "content": "用户偏好深色模式",
    "name": "界面偏好",
    "tags": ["偏好", "界面"]
  }
}
```

响应：

```json
{
  "id": "abc123",
  "name": "界面偏好",
  "compressed": "用户偏好深色模式",
  "status": "stored"
}
```

#### `memory.search` - 搜索记忆

```json
{
  "hook": "memory.search",
  "args": {
    "query": "深色模式",
    "limit": 5
  }
}
```

#### `memory.get` - 获取记忆

```json
{
  "hook": "memory.get",
  "args": {
    "memory_id": "abc123"
  }
}
```

#### `memory.delete` - 删除记忆

```json
{
  "hook": "memory.delete",
  "args": {
    "memory_id": "abc123"
  }
}
```

#### `memory.list` - 列出所有记忆

```json
{
  "hook": "memory.list"
}
```

---

### 📁 文件钩子

#### `file.read` - 读取文件

```json
{
  "hook": "file.read",
  "args": {
    "path": "D:\\ai-companion-Y30\\config.json"
  }
}
```

#### `file.write` - 写入文件

```json
{
  "hook": "file.write",
  "args": {
    "path": "D:\\ai-companion-Y30\\output.txt",
    "content": "Hello World"
  }
}
```

#### `file.append` - 追加内容

```json
{
  "hook": "file.append",
  "args": {
    "path": "D:\\ai-companion-Y30\\log.txt",
    "content": "新的一行\n"
  }
}
```

#### `file.exists` - 检查文件

```json
{
  "hook": "file.exists",
  "args": {
    "path": "D:\\ai-companion-Y30\\config.json"
  }
}
```

#### `file.delete` - 删除文件

```json
{
  "hook": "file.delete",
  "args": {
    "path": "D:\\ai-companion-Y30\\temp.txt"
  }
}
```

#### `file.list_dir` - 列出目录

```json
{
  "hook": "file.list_dir",
  "args": {
    "path": "D:\\ai-companion-Y30"
  }
}
```

---

### ⚡ 命令钩子

#### `command.exec` - 执行命令

```json
{
  "hook": "command.exec",
  "args": {
    "command": "dir",
    "timeout": 30
  }
}
```

响应：

```json
{
  "exit_code": 0,
  "stdout": "驱动器 D 中的卷是...",
  "stderr": "",
  "command": "dir"
}
```

#### `command.exec_bg` - 后台执行

```json
{
  "hook": "command.exec_bg",
  "args": {
    "command": "python server.py"
  }
}
```

#### `command.kill` - 终止进程

```json
{
  "hook": "command.kill",
  "args": {
    "proc_id": "abc123"
  }
}
```

#### `command.status` - 查询状态

```json
{
  "hook": "command.status",
  "args": {
    "proc_id": "abc123"
  }
}
```

---

### 🔧 工具钩子

#### `tool.call` - 调用工具

```json
{
  "hook": "tool.call",
  "args": {
    "name": "set_light",
    "arguments": {
      "room": "客厅",
      "state": "on"
    }
  }
}
```

#### `tool.list` - 列出工具

```json
{
  "hook": "tool.list"
}
```

#### `tool.register` - 注册工具

```json
{
  "hook": "tool.register",
  "args": {
    "name": "set_light",
    "description": "控制灯光",
    "parameters": {
      "type": "object",
      "properties": {
        "room": {"type": "string", "description": "房间名"},
        "state": {"type": "string", "enum": ["on", "off"]}
      },
      "required": ["room", "state"]
    }
  }
}
```

---

### 📊 提取钩子

#### `extract.structured` - 结构化提取

```json
{
  "hook": "extract.structured",
  "args": {
    "text": "发票来自 Acme Corp，金额 $1,200.00，到期日 2026-09-01",
    "schema": {
      "type": "object",
      "properties": {
        "vendor": {"type": "string"},
        "amount": {"type": "number"},
        "due_date": {"type": "string"}
      }
    }
  }
}
```

#### `extract.summary` - 文本摘要

```json
{
  "hook": "extract.summary",
  "args": {
    "text": "这是一段很长的文本...",
    "max_length": 30
  }
}
```

#### `extract.entities` - 实体识别

```json
{
  "hook": "extract.entities",
  "args": {
    "text": "张三在北京大学学习了计算机科学"
  }
}
```

---

### 🌐 网络钩子

#### `network.request` - HTTP 请求

```json
{
  "hook": "network.request",
  "args": {
    "url": "https://api.example.com/data",
    "method": "GET",
    "headers": {"Authorization": "Bearer token"},
    "params": {"page": 1}
  }
}
```

#### `network.download` - 下载文件

```json
{
  "hook": "network.download",
  "args": {
    "url": "https://example.com/file.zip",
    "path": "D:\\downloads\\file.zip"
  }
}
```

---

### 📡 事件钩子

#### `event.subscribe` - 订阅事件

```json
{
  "hook": "event.subscribe",
  "args": {
    "topic": "ai.memory.stored",
    "handler": "on_memory_stored"
  }
}
```

#### `event.publish` - 发布事件

```json
{
  "hook": "event.publish",
  "args": {
    "topic": "ai.memory.stored",
    "payload": {
      "memory_id": "abc123",
      "name": "界面偏好"
    }
  }
}
```

---

### 🔍 上下文钩子

#### `context.get` - 获取上下文

```json
{
  "hook": "context.get",
  "args": {
    "key": "current_user"
  }
}
```

#### `context.set` - 设置上下文

```json
{
  "hook": "context.set",
  "args": {
    "key": "current_user",
    "value": "张三"
  }
}
```

#### `context.clear` - 清除上下文

```json
{
  "hook": "context.clear"
}
```

---

### ⚙️ 系统钩子

#### `system.info` - 系统信息

```json
{
  "hook": "system.info"
}
```

#### `system.config` - 配置信息

```json
{
  "hook": "system.config"
}
```

#### `system.log` - 写入日志

```json
{
  "hook": "system.log",
  "args": {
    "level": "INFO",
    "message": "操作完成"
  }
}
```

---

## 插件调用示例

### 示例 1: 智能家居插件

```python
# 智能家居插件代码
def handle_voice_command(command: str):
    # 调用 Needle 理解并执行
    result = call_needle_hook("command.exec", {
        "command": f"smart-home-cli {command}"
    })

    if result.get("exit_code") == 0:
        return {"success": True, "output": result.get("stdout")}
    return {"success": False, "error": result.get("stderr")}
```

### 示例 2: 记忆插件

```python
# 记忆插件代码
def store_conversation_memory(user_msg: str, ai_response: str):
    # 调用 Needle 压缩并存储
    summary = call_needle_hook("extract.summary", {
        "text": f"用户: {user_msg}\nAI: {ai_response}",
        "max_length": 50
    })

    return call_needle_hook("memory.store", {
        "content": summary.get("summary"),
        "name": "对话记忆",
        "tags": ["对话"]
    })
```

### 示例 3: 数据分析插件

```python
# 数据分析插件代码
def analyze_report(file_path: str):
    # 读取文件
    file_data = call_needle_hook("file.read", {"path": file_path})

    # 提取结构化数据
    data = call_needle_hook("extract.structured", {
        "text": file_data.get("content"),
        "schema": {
            "type": "object",
            "properties": {
                "revenue": {"type": "number"},
                "growth": {"type": "number"}
            }
        }
    })

    return data
```

---

## 配置文件

### 环境变量

| 变量                          | 默认值                | 说明              |
| ----------------------------- | --------------------- | ----------------- |
| `NEEDLE_LIB_PATH`             | 自动检测              | Needle 引擎库路径 |
| `NEEDLE_WEIGHTS_PATH`         | 空                    | 微调模型路径      |
| `NEEDLE_CONFIDENCE_THRESHOLD` | `0.7`                 | 置信度阈值        |
| `NEEDLE_MAX_CONTEXT`          | `256`                 | 最大上下文长度    |
| `NEEDLE_MEMORY_DIR`           | `{DATA_DIR}/memories` | 记忆存储目录      |
| `YORUPRISM_DATA_DIR`                | 插件目录              | YoruPrism 数据目录      |

---

## 故障排查

### 问题 1: 插件未加载

**症状**: `core.plugins.list` 中看不到 `needle-ai`

**解决**:

1. 检查 `needle-ai.enabled` 文件是否存在
2. 检查 `manifest.json` 格式是否正确
3. 查看 YoruPrism 日志中的错误信息

### 问题 2: 钩子调用失败

**症状**: 返回 `{"error": "未知钩子: xxx"}`

**解决**:

1. 检查钩子名称是否正确（见 [钩子 API 参考](#钩子-api-参考)）
2. 使用 `hook.system.info` 查看已注册的钩子列表

### 问题 3: Needle 引擎未就绪

**症状**: 返回 `{"error": "Needle 引擎未就绪"}`

**解决**:

1. 安装 Needle Python 包: `pip install cactus-needle`
2. 检查 `NEEDLE_LIB_PATH` 环境变量
3. 查看插件日志: `data/needle.log`

### 问题 4: 文件操作失败

**症状**: 返回 `{"error": "访问被拒绝"}`

**解决**:

1. 检查 `manifest.json` 中的 `permissions` 配置
2. 确保操作的文件在允许的路径范围内

---

## 性能优化

### 批量操作

```json
{
  "hook": "batch.execute",
  "args": {
    "operations": [
      {"hook": "file.read", "args": {"path": "file1.txt"}},
      {"hook": "file.read", "args": {"path": "file2.txt"}},
      {"hook": "memory.store", "args": {"content": "记忆内容"}}
    ]
  }
}
```

### 缓存策略

- 记忆数据自动缓存在内存中
- 文件内容可设置缓存时间
- 上下文数据常驻内存

---

## 安全注意事项

1. **权限控制**: 在 `manifest.json` 中声明必要的权限
2. **路径限制**: 只允许访问特定目录
3. **命令白名单**: 限制可执行的命令
4. **日志审计**: 所有操作记录日志

---

## 更新日志

### v2.0.0 (2026-08-25)

- 初始版本
- 支持 8 大类钩子
- 集成 Needle AI 引擎
- 完整的事件总线

---

## 许可证

Apache-2.0 (Needle) + MIT (YoruPrism 集成部分)
