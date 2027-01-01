# Y30 AI Chat 插件实现方案

> 版本：v1.0.0
> 日期：2025-01
> 状态：设计稿（待实现）

---

## 一、插件定位

Chat 插件是 Y30 的**核心功能插件**，提供多模型 AI 对话能力。它采用「主插件 + 副生态」架构：

- **主插件**：`ai-chat` —— 基础对话、API 路由、对话历史
- **副生态插件**：记忆、日记、TTS、立绘、文件操作等（后续扩展）

### 架构图

```
┌─────────────────────────────────────────────────────────────┐
│                    Y30 宿主门面                               │
│  ┌───────────┐  ┌───────────┐  ┌───────────┐              │
│  │ Sidebar   │  │ Workspace │  │ Overlay   │              │
│  └─────┬─────┘  └─────┬─────┘  └───────────┘              │
│        │              │                                      │
│        └──────┬───────┘                                      │
│               │ 插件渲染器注入                                 │
└───────────────┼──────────────────────────────────────────────┘
                │
┌───────────────▼──────────────────────────────────────────────┐
│                   ai-chat 主插件                              │
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────┐         │
│  │ renderer    │  │ plugin.py   │  │ router.py   │         │
│  │ (前端UI)    │  │ (Sidecar)   │  │ (API路由)   │         │
│  └─────────────┘  └──────┬──────┘  └─────────────┘         │
│                          │                                   │
│                 ┌────────▼────────┐                         │
│                 │ NDJSON-RPC      │                         │
│                 │ over stdio      │                         │
│                 └────────┬────────┘                         │
└──────────────────────────┼──────────────────────────────────┘
                           │
┌──────────────────────────▼──────────────────────────────────┐
│                   云端 AI API                                │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────┐   │
│  │ DeepSeek │  │ OpenAI   │  │ Claude   │  │ Others   │   │
│  └──────────┘  └──────────┘  └──────────┘  └──────────┘   │
└─────────────────────────────────────────────────────────────┘
```

---

## 二、目录结构

```
.y30-data/plugins/ai-chat/
├── manifest.json              # 插件清单
├── plugin.py                  # Python Sidecar（NDJSON-RPC）
├── renderer.jsx               # 前端聊天界面
├── router.py                  # API 路由器（多上游降级 + Key 轮换）
├── conversation.py            # 对话历史管理
├── config.py                  # API 配置管理
├── audit.py                   # 调用审计日志
└── .env.example               # 环境变量示例
```

---

## 三、manifest.json

```json
{
  "id": "ai-chat",
  "name": "AI 对话",
  "version": "1.0.0",
  "description": "多模型 AI 对话插件，支持 DeepSeek/OpenAI/Claude 等主流提供商",
  "author": "Y30",
  "kind": "python",
  "depends": ["python"],
  "provides": [
    { "name": "chat.send", "version": "1.0" },
    { "name": "chat.stream", "version": "1.0" },
    { "name": "chat.history", "version": "1.0" },
    { "name": "chat.config", "version": "1.0" },
    { "name": "chat.audit", "version": "1.0" }
  ],
  "permissions": [
    { "type": "read_path", "path": "{DATA_DIR}/ai-chat" },
    { "type": "write_path", "path": "{DATA_DIR}/ai-chat" },
    { "type": "network" }
  ],
  "runtime": {
    "command": "{runtime:python}",
    "args": ["{PLUGIN_DIR}/plugin.py", "--data-dir", "{DATA_DIR}/ai-chat"],
    "env": {},
    "protocol": "1.0.0"
  },
  "ui": {
    "slots": ["sidebar.menu"],
    "entries": [
      {
        "id": "ai-chat-entry",
        "slot": "sidebar.menu",
        "order": 10,
        "kind": "page",
        "title": "🤖 AI 对话",
        "service": "chat.send",
        "method": "invoke",
        "renderer": "ai-chat",
        "source": "renderer.jsx"
      }
    ]
  },
  "subscribes": [
    { "topic": "core.session.start", "method": "on_session_start" }
  ],
  "prompts": [
    {
      "id": "ai_chat_intro",
      "name": "AI 对话介绍",
      "kind": "system",
      "content": "[AI 对话] 本插件提供多模型 AI 对话能力。支持 DeepSeek、OpenAI、Claude 等主流提供商。",
      "tags": ["ai", "chat", "llm"]
    }
  ],
  "parses": []
}
```

---

## 四、plugin.py（Sidecar 核心）

```python
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
AI Chat Plugin - Y30 核心对话插件

提供方法：
- chat.send: 同步发送消息
- chat.stream_start: 开始流式请求
- chat.stream_poll: 轮询流式内容
- chat.history: 获取对话历史
- chat.config.get: 获取配置
- chat.config.set: 设置配置
- chat.audit.query: 查询审计日志
- chat.conversation.list: 列出对话
- chat.conversation.delete: 删除对话
"""

import sys
import json
import argparse
import asyncio
import uuid
import time
from pathlib import Path
from typing import Dict, List, Any, Optional

from router import ChatRouter, UpstreamConfig
from conversation import ConversationManager
from config import ChatConfig
from audit import AuditLogger

# ─── 全局状态 ─────────────────────────────────────────────────

PLUGIN_ID = "ai-chat"
PLUGIN_VERSION = "1.0.0"

router: Optional[ChatRouter] = None
conversations: Optional[ConversationManager] = None
config: Optional[ChatConfig] = None
audit: Optional[AuditLogger] = None

# 流式会话状态
stream_sessions: Dict[str, Dict[str, Any]] = {}


# ─── RPC 响应工具 ─────────────────────────────────────────────

def send_response(req_id: Any, result: Any = None, error: Optional[str] = None):
    """发送 NDJSON-RPC 响应"""
    resp = {"jsonrpc": "2.0", "id": req_id}
    if error:
        resp["error"] = {"code": -32000, "message": error}
    else:
        resp["result"] = result
    print(json.dumps(resp, ensure_ascii=False))
    sys.stdout.flush()


# ─── RPC Handlers ─────────────────────────────────────────────

def chat_send(req_id: Any, params: Dict[str, Any]):
    """同步发送消息"""
    try:
        messages = params.get("messages", [])
        conversation_id = params.get("conversation_id", "default")
        
        if not messages:
            send_response(req_id, error="messages 不能为空")
            return
        
        # 记录审计
        audit.log("chat.send", {
            "conversation_id": conversation_id,
            "message_count": len(messages),
            "last_message": messages[-1]["content"][:100] if messages else ""
        })
        
        # 调用 API
        response = asyncio.get_event_loop().run_until_complete(
            router.chat(messages)
        )
        
        # 保存历史
        conversations.add(conversation_id, "user", messages[-1]["content"])
        conversations.add(conversation_id, "assistant", response["content"])
        
        send_response(req_id, {
            "content": response["content"],
            "model": response.get("model"),
            "conversation_id": conversation_id,
            "usage": response.get("usage"),
        })
        
    except Exception as e:
        audit.log("chat.send.error", {"error": str(e)})
        send_response(req_id, error=f"发送失败: {e}")


async def _collect_stream(messages: List[Dict], session_id: str):
    """后台收集流式内容"""
    try:
        async for chunk in router.chat_stream(messages):
            stream_sessions[session_id]["chunks"].append(chunk)
        stream_sessions[session_id]["done"] = True
    except Exception as e:
        stream_sessions[session_id]["error"] = str(e)
        stream_sessions[session_id]["done"] = True


def chat_stream_start(req_id: Any, params: Dict[str, Any]):
    """开始流式请求"""
    try:
        messages = params.get("messages", [])
        if not messages:
            send_response(req_id, error="messages 不能为空")
            return
        
        session_id = str(uuid.uuid4())
        stream_sessions[session_id] = {
            "task": None,
            "chunks": [],
            "done": False,
            "error": None,
            "created_at": time.time(),
        }
        
        # 启动后台任务
        task = asyncio.create_task(_collect_stream(messages, session_id))
        stream_sessions[session_id]["task"] = task
        
        audit.log("chat.stream_start", {"session_id": session_id})
        
        send_response(req_id, {"session_id": session_id})
        
    except Exception as e:
        send_response(req_id, error=f"流式请求失败: {e}")


def chat_stream_poll(req_id: Any, params: Dict[str, Any]):
    """轮询流式内容"""
    try:
        session_id = params.get("session_id")
        last_index = params.get("last_index", 0)
        
        session = stream_sessions.get(session_id)
        if not session:
            send_response(req_id, error="会话不存在或已过期")
            return
        
        new_chunks = session["chunks"][last_index:]
        
        send_response(req_id, {
            "chunks": new_chunks,
            "done": session["done"],
            "error": session.get("error"),
        })
        
    except Exception as e:
        send_response(req_id, error=str(e))


def chat_history(req_id: Any, params: Dict[str, Any]):
    """获取对话历史"""
    try:
        conversation_id = params.get("conversation_id", "default")
        messages = conversations.get(conversation_id)
        send_response(req_id, {"messages": messages})
    except Exception as e:
        send_response(req_id, error=str(e))


def chat_config_get(req_id: Any, params: Dict[str, Any]):
    """获取配置"""
    try:
        send_response(req_id, config.to_dict())
    except Exception as e:
        send_response(req_id, error=str(e))


def chat_config_set(req_id: Any, params: Dict[str, Any]):
    """设置配置"""
    try:
        updates = params.get("updates", {})
        config.update(updates)
        config.save()
        send_response(req_id, {"saved": True})
    except Exception as e:
        send_response(req_id, error=str(e))


def chat_audit_query(req_id: Any, params: Dict[str, Any]):
    """查询审计日志"""
    try:
        limit = params.get("limit", 50)
        offset = params.get("offset", 0)
        entries = audit.query(limit=limit, offset=offset)
        send_response(req_id, {"entries": entries, "total": audit.count()})
    except Exception as e:
        send_response(req_id, error=str(e))


def chat_conversation_list(req_id: Any, params: Dict[str, Any]):
    """列出对话"""
    try:
        convs = conversations.list()
        send_response(req_id, {"conversations": convs})
    except Exception as e:
        send_response(req_id, error=str(e))


def chat_conversation_delete(req_id: Any, params: Dict[str, Any]):
    """删除对话"""
    try:
        conversation_id = params.get("conversation_id")
        if not conversation_id:
            send_response(req_id, error="conversation_id 不能为空")
            return
        conversations.delete(conversation_id)
        send_response(req_id, {"deleted": True})
    except Exception as e:
        send_response(req_id, error=str(e))


def on_session_start(req_id: Any, params: Dict[str, Any]):
    """会话启动回调"""
    try:
        # 加载配置
        config.load()
        # 初始化路由器
        router.load_config(config)
        send_response(req_id, {"status": "ready"})
    except Exception as e:
        send_response(req_id, error=str(e))


# ─── 请求分发 ─────────────────────────────────────────────────

HANDLERS = {
    "chat.send": chat_send,
    "chat.stream_start": chat_stream_start,
    "chat.stream_poll": chat_stream_poll,
    "chat.history": chat_history,
    "chat.config.get": chat_config_get,
    "chat.config.set": chat_config_set,
    "chat.audit.query": chat_audit_query,
    "chat.conversation.list": chat_conversation_list,
    "chat.conversation.delete": chat_conversation_delete,
    "core.session.start": on_session_start,
}


def handle_request(req: Dict[str, Any]):
    """处理 RPC 请求"""
    method = req.get("method", "")
    params = req.get("params", {}) or {}
    req_id = req.get("id")
    
    handler = HANDLERS.get(method)
    if handler:
        handler(req_id, params)
    else:
        send_response(req_id, error=f"未知方法: {method}")


# ─── 主入口 ───────────────────────────────────────────────────

def main():
    global router, conversations, config, audit
    
    parser = argparse.ArgumentParser(description="AI Chat Plugin")
    parser.add_argument("--data-dir", required=True, help="数据目录")
    args = parser.parse_args()
    
    data_dir = Path(args.data_dir)
    data_dir.mkdir(parents=True, exist_ok=True)
    
    # 初始化组件
    config = ChatConfig(data_dir)
    config.load()
    
    conversations = ConversationManager(data_dir)
    audit = AuditLogger(data_dir)
    router = ChatRouter()
    router.load_config(config)
    
    # Ready
    print(json.dumps({
        "jsonrpc": "2.0",
        "method": "plugin.ready",
        "params": {
            "plugin_id": PLUGIN_ID,
            "version": PLUGIN_VERSION,
            "capabilities": list(HANDLERS.keys()),
            "data_dir": str(data_dir),
        }
    }))
    sys.stdout.flush()
    
    # RPC 主循环
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
            handle_request(req)
        except json.JSONDecodeError:
            send_response(None, error="JSON 解析错误")
        except Exception as e:
            send_response(None, error=str(e))


if __name__ == "__main__":
    main()
```

---

## 五、router.py（API 路由器）

```python
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
API 路由器 - 多上游降级 + Key 轮换

参考 K70 的 router.rs 设计：
- 多上游自动降级（当前上游失败时尝试下一个）
- API Key 轮换（当前 Key 失败时尝试备用 Key）
- OpenAI/Claude 兼容格式
"""

import json
from typing import List, Dict, Any, Optional, AsyncGenerator
from dataclasses import dataclass, field
import httpx


@dataclass
class UpstreamConfig:
    """单个 API 上游配置"""
    provider: str = ""
    base_url: str = ""
    api_key: str = ""
    fallback_keys: List[str] = field(default_factory=list)
    model: str = ""
    max_tokens: int = 2048
    temperature: float = 0.8
    proxy: str = ""
    timeout_secs: int = 120
    enabled: bool = True
    
    def all_keys(self) -> List[str]:
        """获取所有可用的 API Key（主 Key + 备用 Key）"""
        keys = []
        if self.api_key:
            keys.append(self.api_key)
        keys.extend([k for k in self.fallback_keys if k])
        return keys


@dataclass
class ChannelConfig:
    """通道配置"""
    upstreams: List[UpstreamConfig] = field(default_factory=list)
    fallback_to_chat: bool = True
    
    def enabled_upstreams(self) -> List[UpstreamConfig]:
        """获取所有启用的上游"""
        return [u for u in self.upstreams if u.enabled and u.api_key]


@dataclass
class ApiResponse:
    """API 响应"""
    content: str = ""
    model: str = ""
    finish_reason: Optional[str] = None
    usage: Optional[Dict] = None
    reasoning: str = ""


class ChatRouter:
    """API 路由器"""
    
    def __init__(self):
        self.channels: Dict[str, ChannelConfig] = {
            "chat": ChannelConfig(),
            "vision": ChannelConfig(),
            "summary": ChannelConfig(),
        }
        self.client = httpx.AsyncClient(timeout=httpx.Timeout(120))
    
    def load_config(self, config: "ChatConfig"):
        """从配置加载上游"""
        channels_data = config.get("channels", {})
        for channel_name, channel_data in channels_data.items():
            if channel_name in self.channels:
                upstreams = []
                for u in channel_data.get("upstreams", []):
                    upstreams.append(UpstreamConfig(**u))
                self.channels[channel_name] = ChannelConfig(
                    upstreams=upstreams,
                    fallback_to_chat=channel_data.get("fallback_to_chat", True),
                )
    
    async def chat(self, messages: List[Dict[str, str]], channel: str = "chat") -> ApiResponse:
        """同步聊天请求（多上游降级）"""
        last_error = None
        
        channel_config = self.channels.get(channel)
        if not channel_config:
            raise ValueError(f"未知通道: {channel}")
        
        upstreams = channel_config.enabled_upstreams()
        if not upstreams:
            # 尝试回退到聊天通道
            if channel != "chat" and channel_config.fallback_to_chat:
                return await self.chat(messages, "chat")
            raise ValueError("该通道无可用上游")
        
        for upstream in upstreams:
            try:
                return await self._send_request(upstream, messages)
            except Exception as e:
                last_error = e
                print(f"[router] 上游 {upstream.provider} 失败: {e}")
        
        # 全部失败，尝试回退
        if channel != "chat" and channel_config.fallback_to_chat:
            return await self.chat(messages, "chat")
        
        raise last_error or Exception("无可用上游")
    
    async def chat_stream(self, messages: List[Dict[str, str]], channel: str = "chat") -> AsyncGenerator[str, None]:
        """流式聊天请求"""
        channel_config = self.channels.get(channel)
        if not channel_config:
            raise ValueError(f"未知通道: {channel}")
        
        upstreams = channel_config.enabled_upstreams()
        for upstream in upstreams:
            try:
                async for chunk in self._send_stream_request(upstream, messages):
                    yield chunk
                return
            except Exception as e:
                print(f"[router] 流式上游 {upstream.provider} 失败: {e}")
        
        raise Exception("无可用上游")
    
    async def _send_request(self, upstream: UpstreamConfig, messages: List[Dict[str, str]]) -> ApiResponse:
        """发送单次 API 请求"""
        url = f"{upstream.base_url.rstrip('/')}/chat/completions"
        
        # 判断是否为 Claude
        is_claude = upstream.provider.lower() in ("claude", "anthropic")
        
        if is_claude:
            return await self._send_claude_request(upstream, url, messages)
        else:
            return await self._send_openai_request(upstream, url, messages)
    
    async def _send_openai_request(self, upstream: UpstreamConfig, url: str, messages: List[Dict]) -> ApiResponse:
        """OpenAI 兼容格式"""
        headers = {
            "Authorization": f"Bearer {upstream.api_key}",
            "Content-Type": "application/json",
        }
        
        body = {
            "model": upstream.model,
            "messages": messages,
            "max_tokens": upstream.max_tokens,
            "temperature": upstream.temperature,
        }
        
        client = self._build_client(upstream)
        resp = await client.post(url, headers=headers, json=body)
        
        if resp.status_code != 200:
            raise Exception(f"API 错误 ({resp.status_code}): {resp.text}")
        
        data = resp.json()
        choice = data["choices"][0]
        message = choice["message"]
        
        return ApiResponse(
            content=message["content"],
            model=data.get("model", upstream.model),
            finish_reason=choice.get("finish_reason"),
            usage=data.get("usage"),
            reasoning=message.get("reasoning_content", ""),
        )
    
    async def _send_claude_request(self, upstream: UpstreamConfig, url: str, messages: List[Dict]) -> ApiResponse:
        """Claude 格式"""
        headers = {
            "x-api-key": upstream.api_key,
            "anthropic-version": "2023-06-01",
            "Content-Type": "application/json",
        }
        
        # Claude 格式：system 消息单独提取
        system_content = ""
        claude_messages = []
        for m in messages:
            if m["role"] == "system":
                system_content = m["content"]
            else:
                claude_messages.append(m)
        
        body = {
            "model": upstream.model,
            "max_tokens": upstream.max_tokens,
            "messages": claude_messages,
        }
        if system_content:
            body["system"] = system_content
        
        client = self._build_client(upstream)
        resp = await client.post(url, headers=headers, json=body)
        
        if resp.status_code != 200:
            raise Exception(f"API 错误 ({resp.status_code}): {resp.text}")
        
        data = resp.json()
        content = data["content"][0]["text"]
        
        return ApiResponse(
            content=content,
            model=data.get("model", upstream.model),
        )
    
    async def _send_stream_request(self, upstream: UpstreamConfig, messages: List[Dict]) -> AsyncGenerator[str, None]:
        """发送流式请求"""
        url = f"{upstream.base_url.rstrip('/')}/chat/completions"
        
        headers = {
            "Authorization": f"Bearer {upstream.api_key}",
            "Content-Type": "application/json",
        }
        
        body = {
            "model": upstream.model,
            "messages": messages,
            "max_tokens": upstream.max_tokens,
            "temperature": upstream.temperature,
            "stream": True,
        }
        
        client = self._build_client(upstream)
        async with client.stream("POST", url, headers=headers, json=body) as resp:
            if resp.status_code != 200:
                error_text = await resp.aread()
                raise Exception(f"API 错误 ({resp.status_code}): {error_text}")
            
            async for line in resp.aiter_lines():
                if line.startswith("data: "):
                    data = line[6:]
                    if data == "[DONE]":
                        break
                    try:
                        chunk = json.loads(data)
                        delta = chunk["choices"][0].get("delta", {})
                        content = delta.get("content", "")
                        if content:
                            yield content
                    except json.JSONDecodeError:
                        continue
    
    def _build_client(self, upstream: UpstreamConfig) -> httpx.AsyncClient:
        """构建 HTTP 客户端"""
        proxies = {}
        if upstream.proxy:
            proxies["all://"] = upstream.proxy
        
        return httpx.AsyncClient(
            timeout=httpx.Timeout(upstream.timeout_secs),
            proxies=proxies,
        )
```

---

## 六、conversation.py（对话历史）

```python
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""对话历史管理"""

import json
from pathlib import Path
from typing import List, Dict, Any
from datetime import datetime


class ConversationManager:
    """对话历史管理器"""
    
    def __init__(self, data_dir: Path):
        self.data_dir = data_dir
        self.conversations_file = data_dir / "conversations.json"
        self.conversations: Dict[str, List[Dict]] = {}
        self._load()
    
    def _load(self):
        """加载对话历史"""
        if self.conversations_file.exists():
            try:
                data = json.loads(self.conversations_file.read_text(encoding="utf-8"))
                self.conversations = data
            except Exception:
                self.conversations = {}
    
    def _save(self):
        """保存对话历史"""
        self.conversations_file.write_text(
            json.dumps(self.conversations, ensure_ascii=False, indent=2),
            encoding="utf-8"
        )
    
    def add(self, conversation_id: str, role: str, content: str):
        """添加消息"""
        if conversation_id not in self.conversations:
            self.conversations[conversation_id] = []
        
        self.conversations[conversation_id].append({
            "role": role,
            "content": content,
            "timestamp": datetime.now().isoformat(),
        })
        self._save()
    
    def get(self, conversation_id: str) -> List[Dict]:
        """获取对话历史"""
        return self.conversations.get(conversation_id, [])
    
    def list(self) -> List[Dict[str, Any]]:
        """列出所有对话"""
        result = []
        for cid, messages in self.conversations.items():
            if messages:
                result.append({
                    "id": cid,
                    "message_count": len(messages),
                    "last_message": messages[-1]["content"][:100],
                    "last_time": messages[-1]["timestamp"],
                })
        return result
    
    def delete(self, conversation_id: str):
        """删除对话"""
        if conversation_id in self.conversations:
            del self.conversations[conversation_id]
            self._save()
```

---

## 七、config.py（配置管理）

```python
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""API 配置管理"""

import json
from pathlib import Path
from typing import Dict, Any, Optional


DEFAULT_CONFIG = {
    "channels": {
        "chat": {
            "upstreams": [],
            "fallback_to_chat": True,
        },
        "vision": {
            "upstreams": [],
            "fallback_to_chat": True,
        },
    },
    "providers": {
        "deepseek": {
            "base_url": "https://api.deepseek.com",
            "chat_path": "/chat/completions",
            "auth_template": {"Authorization": "Bearer {api_key}"},
        },
        "openai": {
            "base_url": "https://api.openai.com",
            "chat_path": "/chat/completions",
            "auth_template": {"Authorization": "Bearer {api_key}"},
        },
        "claude": {
            "base_url": "https://api.anthropic.com",
            "chat_path": "/v1/messages",
            "auth_template": {"x-api-key": "{api_key}"},
        },
    },
    "default_model": "deepseek-chat",
    "max_history": 20,
}


class ChatConfig:
    """Chat 插件配置"""
    
    def __init__(self, data_dir: Path):
        self.data_dir = data_dir
        self.config_file = data_dir / "config.json"
        self.config: Dict[str, Any] = {}
    
    def load(self):
        """加载配置"""
        if self.config_file.exists():
            try:
                self.config = json.loads(self.config_file.read_text(encoding="utf-8"))
            except Exception:
                self.config = DEFAULT_CONFIG.copy()
        else:
            self.config = DEFAULT_CONFIG.copy()
            self.save()
    
    def save(self):
        """保存配置"""
        self.config_file.write_text(
            json.dumps(self.config, ensure_ascii=False, indent=2),
            encoding="utf-8"
        )
    
    def get(self, key: str, default: Any = None) -> Any:
        """获取配置项"""
        return self.config.get(key, default)
    
    def set(self, key: str, value: Any):
        """设置配置项"""
        self.config[key] = value
    
    def update(self, updates: Dict[str, Any]):
        """批量更新配置"""
        self.config.update(updates)
    
    def to_dict(self) -> Dict[str, Any]:
        """导出为字典"""
        return self.config.copy()
```

---

## 八、audit.py（审计日志）

```python
#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AI 调用审计日志"""

import json
from pathlib import Path
from typing import List, Dict, Any
from datetime import datetime


class AuditLogger:
    """审计日志记录器"""
    
    def __init__(self, data_dir: Path):
        self.data_dir = data_dir
        self.audit_file = data_dir / "audit.json"
        self.entries: List[Dict] = []
        self._load()
    
    def _load(self):
        """加载审计日志"""
        if self.audit_file.exists():
            try:
                self.entries = json.loads(self.audit_file.read_text(encoding="utf-8"))
            except Exception:
                self.entries = []
    
    def _save(self):
        """保存审计日志"""
        self.audit_file.write_text(
            json.dumps(self.entries, ensure_ascii=False, indent=2),
            encoding="utf-8"
        )
    
    def log(self, method: str, data: Dict[str, Any]):
        """记录一条审计日志"""
        entry = {
            "timestamp": datetime.now().isoformat(),
            "method": method,
            "data": data,
        }
        self.entries.append(entry)
        # 保留最近 1000 条
        if len(self.entries) > 1000:
            self.entries = self.entries[-1000:]
        self._save()
    
    def query(self, limit: int = 50, offset: int = 0) -> List[Dict]:
        """查询审计日志"""
        return self.entries[offset:offset + limit]
    
    def count(self) -> int:
        """日志总数"""
        return len(self.entries)
```

---

## 九、renderer.jsx（前端界面）

```jsx
// AI Chat Plugin - Frontend Renderer
// 从 window.Y30 取 React 和 rpc

const { useState, useEffect, useRef, useCallback } = (window.Y30 && window.Y30.React) ? window.Y30.React : React;

function rpc(method, params = {}) {
  const rpcFn = (window.Y30 && window.Y30.rpc) ? window.Y30.rpc : null;
  if (!rpcFn) return Promise.reject(new Error("宿主 Y30.rpc 不可用"));
  return rpcFn("core.plugin.rpc", {
    plugin_id: window.Y30?.pluginId || "ai-chat",
    method,
    params,
  }).then(res => res.response || res);
}

// ─── 工具函数 ─────────────────────────────────────────────────

function formatTime(isoString) {
  if (!isoString) return '';
  try {
    const d = new Date(isoString);
    return d.toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' });
  } catch { return ''; }
}

// ─── 消息气泡组件 ─────────────────────────────────────────────

function MessageBubble({ msg }) {
  const roleClass = msg.role === 'user' ? 'msg-user' : msg.role === 'assistant' ? 'msg-ai' : 'msg-system';
  
  return (
    <div className={`message ${roleClass}`}>
      <div className="message-header">
        <span className="message-role">
          {msg.role === 'user' ? '你' : msg.role === 'assistant' ? 'AI' : '系统'}
        </span>
        <span className="message-time">{formatTime(msg.timestamp)}</span>
      </div>
      <div className="message-content">{msg.content}</div>
    </div>
  );
}

// ─── 配置面板 ─────────────────────────────────────────────────

function ConfigPanel({ onClose }) {
  const [config, setConfig] = useState(null);
  const [loading, setLoading] = useState(true);
  const [saving, setSaving] = useState(false);
  const [toast, setToast] = useState('');

  useEffect(() => {
    rpc('chat.config.get').then(data => {
      setConfig(data);
      setLoading(false);
    }).catch(() => setLoading(false));
  }, []);

  const showToast = (msg) => {
    setToast(msg);
    setTimeout(() => setToast(''), 2000);
  };

  const handleSave = async () => {
    setSaving(true);
    try {
      await rpc('chat.config.set', { updates: config });
      showToast('保存成功');
    } catch (e) {
      showToast(`保存失败: ${e}`);
    } finally {
      setSaving(false);
    }
  };

  const updateChannel = (channelKey, field, value) => {
    setConfig(prev => ({
      ...prev,
      channels: {
        ...prev.channels,
        [channelKey]: {
          ...prev.channels[channelKey],
          [field]: value,
        }
      }
    }));
  };

  const addUpstream = (channelKey) => {
    setConfig(prev => ({
      ...prev,
      channels: {
        ...prev.channels,
        [channelKey]: {
          ...prev.channels[channelKey],
          upstreams: [...(prev.channels[channelKey]?.upstreams || []), {
            provider: 'deepseek',
            base_url: 'https://api.deepseek.com',
            api_key: '',
            model: 'deepseek-chat',
            max_tokens: 2048,
            temperature: 0.8,
            enabled: true,
          }]
        }
      }
    }));
  };

  if (loading) return <div className="config-panel"><div className="loading">加载中...</div></div>;

  return (
    <div className="config-panel">
      <div className="config-header">
        <h3>API 配置</h3>
        <button onClick={onClose}>✕</button>
      </div>
      
      {toast && <div className="toast">{toast}</div>}
      
      <div className="config-body">
        {Object.entries(config?.channels || {}).map(([key, channel]) => (
          <div key={key} className="channel-section">
            <h4>{key === 'chat' ? '聊天' : key === 'vision' ? '图片理解' : key}</h4>
            
            {(channel.upstreams || []).map((upstream, idx) => (
              <div key={idx} className="upstream-card">
                <div className="form-group">
                  <label>服务商</label>
                  <input
                    value={upstream.provider}
                    onChange={(e) => {
                      const newChannels = {...config.channels};
                      newChannels[key].upstreams[idx].provider = e.target.value;
                      setConfig({...config, channels: newChannels});
                    }}
                    placeholder="deepseek / openai / claude"
                  />
                </div>
                <div className="form-group">
                  <label>Base URL</label>
                  <input
                    value={upstream.base_url}
                    onChange={(e) => {
                      const newChannels = {...config.channels};
                      newChannels[key].upstreams[idx].base_url = e.target.value;
                      setConfig({...config, channels: newChannels});
                    }}
                    placeholder="https://api.deepseek.com"
                  />
                </div>
                <div className="form-group">
                  <label>API Key</label>
                  <input
                    type="password"
                    value={upstream.api_key}
                    onChange={(e) => {
                      const newChannels = {...config.channels};
                      newChannels[key].upstreams[idx].api_key = e.target.value;
                      setConfig({...config, channels: newChannels});
                    }}
                    placeholder="sk-..."
                  />
                </div>
                <div className="form-row">
                  <div className="form-group">
                    <label>模型</label>
                    <input
                      value={upstream.model}
                      onChange={(e) => {
                        const newChannels = {...config.channels};
                        newChannels[key].upstreams[idx].model = e.target.value;
                        setConfig({...config, channels: newChannels});
                      }}
                      placeholder="deepseek-chat"
                    />
                  </div>
                  <div className="form-group">
                    <label>启用</label>
                    <input
                      type="checkbox"
                      checked={upstream.enabled}
                      onChange={(e) => {
                        const newChannels = {...config.channels};
                        newChannels[key].upstreams[idx].enabled = e.target.checked;
                        setConfig({...config, channels: newChannels});
                      }}
                    />
                  </div>
                </div>
              </div>
            ))}
            
            <button className="btn btn-sm" onClick={() => addUpstream(key)}>+ 添加上游</button>
          </div>
        ))}
      </div>
      
      <div className="config-footer">
        <button className="btn btn-primary" onClick={handleSave} disabled={saving}>
          {saving ? '保存中...' : '保存配置'}
        </button>
      </div>
    </div>
  );
}

// ─── 主页面 ───────────────────────────────────────────────────

export default function ChatPage({ title, pluginId }) {
  const [messages, setMessages] = useState([]);
  const [input, setInput] = useState('');
  const [loading, setLoading] = useState(false);
  const [conversationId, setConversationId] = useState('default');
  const [showConfig, setShowConfig] = useState(false);
  const [showAudit, setShowAudit] = useState(false);
  const [auditLogs, setAuditLogs] = useState([]);
  const messagesEnd = useRef(null);
  const textareaRef = useRef(null);

  // 自动调整 textarea 高度
  const adjustTextarea = () => {
    const ta = textareaRef.current;
    if (ta) {
      ta.style.height = 'auto';
      ta.style.height = Math.min(ta.scrollHeight, 120) + 'px';
    }
  };

  // 加载历史
  useEffect(() => {
    rpc('chat.history', { conversation_id: conversationId })
      .then(res => setMessages(res.messages || []))
      .catch(console.error);
  }, [conversationId]);

  // 滚动到底部
  useEffect(() => {
    messagesEnd.current?.scrollIntoView({ behavior: 'smooth' });
  }, [messages]);

  const handleSend = async () => {
    const text = input.trim();
    if (!text || loading) return;

    const userMsg = { role: 'user', content: text, timestamp: new Date().isoformat() };
    setMessages(prev => [...prev, userMsg]);
    setInput('');
    setLoading(true);
    adjustTextarea();

    try {
      const allMessages = [...messages, userMsg].map(m => ({
        role: m.role,
        content: m.content,
      }));

      const response = await rpc('chat.send', {
        messages: allMessages,
        conversation_id: conversationId,
      });

      setMessages(prev => [...prev, {
        role: 'assistant',
        content: response.content,
        timestamp: new Date().isoformat(),
      }]);

    } catch (err) {
      setMessages(prev => [...prev, {
        role: 'system',
        content: `错误: ${err}`,
        timestamp: new Date().isoformat(),
      }]);
    } finally {
      setLoading(false);
    }
  };

  const handleKeyDown = (e) => {
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      handleSend();
    }
  };

  const loadAuditLogs = async () => {
    try {
      const res = await rpc('chat.audit.query', { limit: 50 });
      setAuditLogs(res.entries || []);
      setShowAudit(true);
    } catch (e) {
      alert(`查询失败: ${e}`);
    }
  };

  return (
    <div className="page chat-page">
      {showConfig && <ConfigPanel onClose={() => setShowConfig(false)} />}
      
      {showAudit && (
        <div className="audit-panel">
          <div className="audit-header">
            <h3>AI 调用审计</h3>
            <button onClick={() => setShowAudit(false)}>✕</button>
          </div>
          <div className="audit-list">
            {auditLogs.map((entry, i) => (
              <div key={i} className="audit-entry">
                <div className="audit-time">{entry.timestamp}</div>
                <div className="audit-method">{entry.method}</div>
                <div className="audit-data">{JSON.stringify(entry.data, null, 2)}</div>
              </div>
            ))}
          </div>
        </div>
      )}

      <div className="page-header">
        <h2>{title || 'AI 对话'}</h2>
        <div className="header-actions">
          <button onClick={() => setConversationId('default')} title="新建对话">📝</button>
          <button onClick={loadAuditLogs} title="审计日志">🔍</button>
          <button onClick={() => setShowConfig(true)} title="API 配置">⚙️</button>
        </div>
      </div>

      <div className="messages-container">
        {messages.length === 0 && (
          <div className="empty-state">
            <div className="empty-icon">🤖</div>
            <div>开始对话吧</div>
            <div className="empty-hint">Enter 发送 | Shift+Enter 换行</div>
          </div>
        )}
        
        {messages.map((msg, i) => (
          <MessageBubble key={i} msg={msg} />
        ))}
        
        {loading && (
          <div className="message msg-ai">
            <div className="message-header">
              <span className="message-role">AI</span>
            </div>
            <div className="message-content">
              <div className="loading">
                <div className="spinner" />
                思考中...
              </div>
            </div>
          </div>
        )}
        <div ref={messagesEnd} />
      </div>

      <div className="input-area">
        <textarea
          ref={textareaRef}
          value={input}
          onChange={(e) => setInput(e.target.value)}
          onKeyDown={handleKeyDown}
          onInput={adjustTextarea}
          placeholder="输入消息... (Enter 发送，Shift+Enter 换行)"
          disabled={loading}
          rows={1}
        />
        <button
          className="btn btn-primary"
          onClick={handleSend}
          disabled={loading || !input.trim()}
        >
          {loading ? '...' : '发送'}
        </button>
      </div>
    </div>
  );
}
```

---

## 十、.env.example（环境变量示例）

```bash
# AI Chat Plugin 配置示例
# 复制为 .env 并填入真实值

# DeepSeek
DEEPSEEK_API_KEY=sk-your-key-here
DEEPSEEK_BASE_URL=https://api.deepseek.com
DEEPSEEK_MODEL=deepseek-chat

# OpenAI（可选）
OPENAI_API_KEY=sk-your-key-here
OPENAI_BASE_URL=https://api.openai.com/v1
OPENAI_MODEL=gpt-4o

# Claude（可选）
ANTHROPIC_API_KEY=sk-ant-your-key-here
ANTHROPIC_BASE_URL=https://api.anthropic.com
ANTHROPIC_MODEL=claude-3-5-sonnet-20241022
```

---

## 十一、安装与使用

### 11.1 安装步骤

```bash
# 1. 在 Y30 插件目录创建插件文件夹
mkdir -p .y30-data/plugins/ai-chat

# 2. 将以下文件复制到插件目录
cp manifest.json .y30-data/plugins/ai-chat/
cp plugin.py .y30-data/plugins/ai-chat/
cp router.py .y30-data/plugins/ai-chat/
cp conversation.py .y30-data/plugins/ai-chat/
cp config.py .y30-data/plugins/ai-chat/
cp audit.py .y30-data/plugins/ai-chat/
cp renderer.jsx .y30-data/plugins/ai-chat/

# 3. 创建启用标志
touch .y30-data/plugins/ai-chat.enabled

# 4. 重启 Y30 宿主
```

### 11.2 配置 API Key

在 Y30 界面中：
1. 点击侧边栏「🤖 AI 对话」
2. 点击右上角 ⚙️ 按钮
3. 添加上游配置（服务商、Base URL、API Key、模型）
4. 点击「保存配置」

### 11.3 环境变量方式

```bash
# 编辑插件目录下的 .env 文件
cd .y30-data/plugins/ai-chat
cp .env.example .env
# 编辑 .env 填入真实 API Key
```

---

## 十二、后续扩展（副生态插件）

| 插件 | 功能 | 依赖 |
|------|------|------|
| `ai-chat-memory` | 向量记忆存储与检索 | ai-chat |
| `ai-chat-diary` | AI 自动编写日记 | ai-chat |
| `ai-chat-tts` | 文本转语音 | ai-chat |
| `ai-chat-portrait` | Live2D/立绘渲染 | ai-chat |
| `ai-chat-files` | 文件读写操作 | ai-chat |
| `ai-chat-audit` | 增强审计界面 | ai-chat |

---

## 十三、参考文档

- [Y30 插件开发指南](./插件开发指南.md)
- [K70 API Router 实现](../../ai-companion-k70/ai-companion-k70/src-tauri/src/core/router.rs)
- [K70 ChatPage 实现](../../ai-companion-k70/ai-companion-k70/src/pages/ChatPage.jsx)
- [OpenAI API 文档](https://platform.openai.com/docs/api-reference/chat)
- [Claude API 文档](https://docs.anthropic.com/claude/reference/messages_post)
- [DeepSeek API 文档](https://api-docs.deepseek.com/)
