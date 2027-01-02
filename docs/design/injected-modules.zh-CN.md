# 注入式模块架构设计方案

## 1. 核心理念

**从"命令注册"到"模块注入"**

| 对比项     | 命令式（当前）        | 注入式（目标）   |
| ---------- | --------------------- | ---------------- |
| 扩展方式   | 修改 `HANDLERS` 字典  | 新增模块目录     |
| 参数解析   | 每个 handler 手动解析 | 模块声明解析规则 |
| 数据读写   | 分散在各函数          | 模块自带读写器   |
| 响应格式   | 手动构造              | 模块声明返回格式 |
| 主入口变化 | 每次扩展都要改        | 零修改           |

---

## 运行流程

以下为模块注入方案的组件关系，不表示所有模块均已集成到当前运行时。

```mermaid
flowchart LR
  Request["命令请求"] --> Router["模块路由"]
  Manifest["模块 manifest"] --> Loader["模块加载器"]
  Loader --> Router
  Router --> Parser["参数解析器"]
  Parser --> Executor["操作执行器"]
  Executor --> Storage[("模块存储")]
  Executor --> Returner["返回值转换"]
  Returner --> Response["结构化响应"]
```

## 2. 模块结构

每个模块是一个自包含目录：

```text
modules/
├── diary/                    # 日记模块
│   ├── manifest.json         # 模块元数据
│   ├── parser.py             # 解析器
│   ├── executor.py           # 执行器
│   ├── storage.py            # 读写器
│   └── returner.py           # 返回器
├── state/                    # 状态模块
│   ├── manifest.json
│   ├── parser.py
│   ├── executor.py
│   ├── storage.py
│   └── returner.py
└── character/                # 角色模块
    ├── manifest.json
    ├── parser.py
    ├── executor.py
    ├── storage.py
    └── returner.py
```

---

## 3. 模块 manifest.json

```json
{
  "id": "diary",
  "name": "日记管理",
  "version": "1.0.0",
  "description": "管理 AI 日记的读取、写入、锁定、删除",

  "parameters": {
    "type": "object",
    "properties": {
      "action": {
        "type": "string",
        "enum": ["list", "add", "delete", "lock", "summaries"],
        "description": "操作类型"
      },
      "content": {
        "type": "string",
        "description": "日记内容（action=add 时必需）"
      },
      "summary": {
        "type": "string",
        "description": "日记摘要（可选）"
      },
      "entry_id": {
        "type": "string",
        "description": "日记 ID（action=delete 时必需）"
      },
      "limit": {
        "type": "integer",
        "default": 7,
        "description": "返回最近 N 条"
      }
    },
    "required": ["action"]
  },

  "returns": {
    "type": "object",
    "properties": {
      "success": { "type": "boolean" },
      "data": { "type": "object" },
      "error": { "type": "string" }
    }
  },

  "storage": {
    "type": "json_file",
    "path": "{DATA_DIR}/diary.json",
    "schema": {
      "entries": {
        "type": "array",
        "items": {
          "id": "string",
          "date": "string",
          "content": "string",
          "summary": "string",
          "locked": "boolean"
        }
      }
    }
  }
}
```

---

## 4. 模块接口规范

### 4.1 parser.py

```python
"""
解析器：将 AI 的自然语言或结构化输入转换为模块参数
"""
from typing import Any, Dict, Optional

def parse(input_text: str) -> Optional[Dict[str, Any]]:
    """
    解析输入，返回结构化参数

    Args:
        input_text: AI 的原始输入（可能是自然语言或 JSON）

    Returns:
        结构化参数字典，解析失败返回 None
    """
    # 示例：支持自然语言和 JSON 两种输入
    import json

    # 尝试 JSON 解析
    try:
        params = json.loads(input_text)
        if "action" in params:
            return params
    except:
        pass

    # 尝试自然语言解析
    text = input_text.strip().lower()
    if text.startswith("记录日记"):
        content = input_text.replace("记录日记", "").strip()
        return {"action": "add", "content": content}
    elif text == "查看日记":
        return {"action": "list"}
    elif text.startswith("删除日记"):
        entry_id = input_text.replace("删除日记", "").strip()
        return {"action": "delete", "entry_id": entry_id}

    return None


def validate(params: Dict[str, Any]) -> tuple[bool, str]:
    """
    验证参数是否符合 manifest 声明

    Returns:
        (是否有效, 错误信息)
    """
    if "action" not in params:
        return False, "缺少必需参数: action"

    action = params["action"]
    if action not in ["list", "add", "delete", "lock", "summaries"]:
        return False, f"未知操作: {action}"

    if action == "add" and not params.get("content"):
        return False, "添加日记需要提供 content"

    if action == "delete" and not params.get("entry_id"):
        return False, "删除日记需要提供 entry_id"

    return True, ""
```

### 4.2 executor.py

```python
"""
执行器：业务逻辑核心
"""
from typing import Any, Dict
from storage import DiaryStorage

class DiaryExecutor:
    def __init__(self, storage: DiaryStorage):
        self.storage = storage

    def execute(self, params: Dict[str, Any]) -> Dict[str, Any]:
        """执行操作"""
        action = params.get("action")

        if action == "list":
            return self._list(params)
        elif action == "add":
            return self._add(params)
        elif action == "delete":
            return self._delete(params)
        elif action == "lock":
            return self._lock(params)
        elif action == "summaries":
            return self._summaries(params)
        else:
            return {"success": False, "error": f"未知操作: {action}"}

    def _list(self, params: Dict[str, Any]) -> Dict[str, Any]:
        entries = self.storage.list_entries()
        return {"success": True, "data": {"entries": entries}}

    def _add(self, params: Dict[str, Any]) -> Dict[str, Any]:
        entry = self.storage.add_entry(
            content=params["content"],
            summary=params.get("summary", "")
        )
        return {"success": True, "data": {"entry": entry}}

    def _delete(self, params: Dict[str, Any]) -> Dict[str, Any]:
        ok = self.storage.delete_entry(params["entry_id"])
        return {"success": ok, "data": {"deleted": ok}}

    def _lock(self, params: Dict[str, Any]) -> Dict[str, Any]:
        ok = self.storage.lock_today()
        return {"success": ok, "data": {"locked": ok}}

    def _summaries(self, params: Dict[str, Any]) -> Dict[str, Any]:
        limit = params.get("limit", 7)
        summaries = self.storage.recent_summaries(limit)
        return {"success": True, "data": {"summaries": summaries}}
```

### 4.3 storage.py

```python
"""
读写器：数据持久化
"""
import json
import uuid
from pathlib import Path
from datetime import datetime
from typing import Any, Dict, List, Optional

class DiaryStorage:
    def __init__(self, data_dir: Path):
        self.data_dir = data_dir
        self.file_path = data_dir / "diary.json"
        self.entries: List[Dict[str, Any]] = []
        self._load()

    def _load(self):
        """加载数据"""
        if self.file_path.exists():
            try:
                data = json.loads(self.file_path.read_text(encoding="utf-8"))
                self.entries = data.get("entries", [])
            except:
                self.entries = []

    def _save(self):
        """保存数据"""
        self.file_path.write_text(
            json.dumps({"entries": self.entries}, ensure_ascii=False, indent=2),
            encoding="utf-8"
        )

    def add_entry(self, content: str, summary: str = "") -> Optional[Dict[str, Any]]:
        """添加日记"""
        today = datetime.now().strftime("%Y-%m-%d")
        if self.is_date_locked(today):
            return None

        entry = {
            "id": str(uuid.uuid4())[:8],
            "date": today,
            "content": content,
            "summary": summary,
            "created_at": datetime.now().isoformat(),
            "locked": False,
            "source": "ai"
        }
        self.entries.append(entry)
        self._save()
        return entry

    def delete_entry(self, entry_id: str) -> bool:
        """删除日记"""
        before = len(self.entries)
        self.entries = [e for e in self.entries if e.get("id") != entry_id]
        if len(self.entries) != before:
            self._save()
            return True
        return False

    def lock_today(self) -> bool:
        """锁定今日日记"""
        today = datetime.now().strftime("%Y-%m-%d")
        changed = False
        for e in self.entries:
            if e.get("date") == today and not e.get("locked"):
                e["locked"] = True
                changed = True
        if changed:
            self._save()
        return changed

    def is_date_locked(self, date: str) -> bool:
        """检查日期是否锁定"""
        return any(e.get("date") == date and e.get("locked") for e in self.entries)

    def list_entries(self) -> List[Dict[str, Any]]:
        """列出所有日记"""
        return self.entries

    def recent_summaries(self, n: int = 7) -> str:
        """最近 N 条摘要"""
        summaries = [e.get("summary") for e in self.entries[-n:] if e.get("summary")]
        return "\n".join(summaries)
```

### 4.4 returner.py

```python
"""
返回器：格式化输出
"""
from typing import Any, Dict

class DiaryReturner:
    """日记模块的返回格式器"""

    def format(self, result: Dict[str, Any]) -> str:
        """
        将执行结果格式化为 AI 可读的文本

        Args:
            result: 执行器的返回结果

        Returns:
            格式化的文本
        """
        if not result.get("success"):
            return f"❌ 操作失败: {result.get('error', '未知错误')}"

        data = result.get("data", {})

        if "entries" in data:
            return self._format_list(data["entries"])
        elif "entry" in data:
            return self._format_entry(data["entry"])
        elif "summaries" in data:
            return self._format_summaries(data["summaries"])
        elif "locked" in data:
            return "✅ 今日日记已锁定" if data["locked"] else "❌ 锁定失败"
        elif "deleted" in data:
            return "✅ 日记已删除" if data["deleted"] else "❌ 删除失败"

        return str(result)

    def _format_list(self, entries: list) -> str:
        if not entries:
            return "📔 日记为空"

        lines = ["📔 日记列表："]
        for e in entries[-10:]:  # 最近10条
            lines.append(f"- [{e['date']}] {e.get('summary', e['content'][:20]}...)")
        return "\n".join(lines)

    def _format_entry(self, entry: dict) -> str:
        return f"✅ 已记录日记:\n日期: {entry['date']}\n内容: {entry['content']}"

    def _format_summaries(self, summaries: str) -> str:
        if not summaries:
            return "📔 暂无日记摘要"
        return f"📔 最近日记摘要:\n{summaries}"
```

---

## 5. 模块加载器（框架核心）

```python
"""
模块加载器：自动发现、加载、路由模块
"""
import importlib.util
import json
from pathlib import Path
from typing import Any, Dict, Optional, Type

class ModuleLoader:
    def __init__(self, modules_dir: Path, data_dir: Path):
        self.modules_dir = modules_dir
        self.data_dir = data_dir
        self.modules: Dict[str, Dict[str, Any]] = {}

    def discover(self):
        """发现所有模块"""
        for module_dir in self.modules_dir.iterdir():
            if not module_dir.is_dir():
                continue

            manifest_path = module_dir / "manifest.json"
            if not manifest_path.exists():
                continue

            self._load_module(module_dir, manifest_path)

    def _load_module(self, module_dir: Path, manifest_path: Path):
        """加载单个模块"""
        with open(manifest_path, encoding="utf-8") as f:
            manifest = json.load(f)

        module_id = manifest["id"]

        # 动态导入模块组件
        parser = self._import_component(module_dir, "parser.py")
        executor_cls = self._import_component(module_dir, "executor.py")
        storage_cls = self._import_component(module_dir, "storage.py")
        returner = self._import_component(module_dir, "returner.py")

        # 初始化存储
        storage = storage_cls(self.data_dir / module_id) if storage_cls else None

        # 初始化执行器
        executor = executor_cls(storage) if executor_cls and storage else None

        self.modules[module_id] = {
            "manifest": manifest,
            "parser": parser,
            "executor": executor,
            "storage": storage,
            "returner": returner,
        }

    def _import_component(self, module_dir: Path, filename: str) -> Optional[Any]:
        """动态导入组件"""
        filepath = module_dir / filename
        if not filepath.exists():
            return None

        spec = importlib.util.spec_from_file_location(
            f"{module_dir.name}.{filename}",
            filepath
        )
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        return module

    def route(self, module_id: str, input_text: str) -> str:
        """
        路由请求到对应模块

        Args:
            module_id: 模块 ID
            input_text: AI 的输入

        Returns:
            格式化后的响应文本
        """
        if module_id not in self.modules:
            return f"❌ 未找到模块: {module_id}"

        module = self.modules[module_id]

        # 1. 解析
        params = module["parser"].parse(input_text)
        if params is None:
            return "❌ 无法解析输入，请使用正确的格式"

        # 2. 验证
        if hasattr(module["parser"], "validate"):
            valid, error = module["parser"].validate(params)
            if not valid:
                return f"❌ 参数错误: {error}"

        # 3. 执行
        result = module["executor"].execute(params)

        # 4. 返回
        return module["returner"].format(result)
```

---

## 6. 主入口（零修改扩展）

```python
"""
主入口：插件启动点
"""
import json
import sys
from pathlib import Path
from module_loader import ModuleLoader

# 初始化
MODULES_DIR = Path(__file__).parent / "modules"
DATA_DIR = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("./data")

loader = ModuleLoader(MODULES_DIR, DATA_DIR)
loader.discover()

print(json.dumps({
    "jsonrpc": "2.0",
    "method": "plugin.ready",
    "params": {
        "plugin_id": "ai-companion",
        "modules": list(loader.modules.keys()),
    }
}, ensure_ascii=False), flush=True)

# 处理请求
for line in sys.stdin:
    req = json.loads(line.strip())
    method = req.get("method", "")
    params = req.get("params", {})
    req_id = req.get("id")

    # 路由到模块
    if method.startswith("module."):
        parts = method.split(".")
        module_id = parts[1]
        input_text = params.get("input", "")

        result = loader.route(module_id, input_text)

        # 发送响应
        resp = {"jsonrpc": "2.0", "id": req_id, "result": {"output": result}}
        print(json.dumps(resp, ensure_ascii=False), flush=True)
    else:
        # 其他方法...
        pass
```

---

## 7. 使用示例

### AI 调用方式

**方式一：结构化调用**

```json
{
  "method": "module.diary",
  "params": {
    "input": "{\"action\": \"add\", \"content\": \"今天天气很好\", \"summary\": \"晴天\"}"
  }
}
```

**方式二：自然语言调用**

```json
{
  "method": "module.diary",
  "params": {
    "input": "记录日记：今天天气很好，和用户聊了很多有趣的话题"
  }
}
```

**方式三：简洁调用**

```json
{
  "method": "module.diary",
  "params": {
    "input": "查看日记"
  }
}
```

---

## 8. 扩展示例：新增"任务"模块

只需创建 `modules/task/` 目录：

```text
modules/task/
├── manifest.json      # 声明参数：action (list/add/complete), task_name, due_date
├── parser.py          # 解析"添加任务：明天开会" → {action: "add", task_name: "开会", due_date: "明天"}
├── executor.py        # 执行添加、列表、完成操作
├── storage.py         # 读写 tasks.json
└── returner.py        # 格式化输出："✅ 已添加任务：开会（截止日期：明天）"
```

**无需修改任何现有代码！**

---

## 9. 优势总结

| 优势           | 说明                               |
| -------------- | ---------------------------------- |
| **零修改扩展** | 新增功能 = 新增目录，不改主入口    |
| **职责分离**   | 解析、执行、读写、返回各司其职     |
| **可测试性**   | 每个组件可独立测试                 |
| **可复用性**   | storage 可被多个模块共享           |
| **声明式**     | manifest 声明接口，框架自动验证    |
| **AI 友好**    | 支持自然语言输入，降低 AI 调用门槛 |

---

## 10. 下一步

1. 实现 `ModuleLoader` 核心框架
2. 将现有 `diary` 功能重构为模块
3. 将 `state`、`character` 重构为模块
4. 添加模块间通信机制（可选）
5. 添加模块依赖管理（可选）
