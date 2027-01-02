# AI Chat 插件 - 快速开始

> 5 分钟上手指南

---

## 一、文件清单

将以下 7 个文件放入 `.yoruprism-data/plugins/ai-chat/` 目录：

| 文件              | 说明           |
| ----------------- | -------------- |
| `manifest.json`   | 插件清单       |
| `plugin.py`       | Sidecar 主程序 |
| `router.py`       | API 路由器     |
| `conversation.py` | 对话历史       |
| `config.py`       | 配置管理       |
| `audit.py`        | 审计日志       |
| `renderer.jsx`    | 前端界面       |

---

## 二、启用插件

```bash
# 创建启用标志
touch .yoruprism-data/plugins/ai-chat.enabled

# 重启 YoruPrism
```

---

## 三、配置 API Key

### 方式一：界面配置（推荐）

1. 打开 YoruPrism → 点击「🤖 AI 对话」
2. 点击右上角 ⚙️ 按钮
3. 添加上游：
   - 服务商：`deepseek`
   - Base URL：`https://api.deepseek.com`
   - API Key：`sk-your-key`
   - 模型：`deepseek-chat`
4. 保存

### 方式二：编辑配置文件

编辑 `.yoruprism-data/ai-chat/config.json`：

```json
{
  "channels": {
    "chat": {
      "upstreams": [{
        "provider": "deepseek",
        "base_url": "https://api.deepseek.com",
        "api_key": "sk-your-key",
        "model": "deepseek-chat",
        "max_tokens": 2048,
        "temperature": 0.8,
        "enabled": true
      }]
    }
  }
}
```

---

## 四、开始对话

1. 在输入框输入消息
2. 按 `Enter` 发送（`Shift+Enter` 换行）
3. 等待 AI 回复

---

## 五、常用操作

| 操作     | 方法                        |
| -------- | --------------------------- |
| 新建对话 | 点击 📝 按钮                |
| 查看审计 | 点击 🔍 按钮                |
| API 配置 | 点击 ⚙️ 按钮                |
| 切换对话 | 修改 `conversation_id` 参数 |

---

## 六、获取 API Key

| 服务商   | 地址                           |
| -------- | ------------------------------ |
| DeepSeek | https://platform.deepseek.com/ |
| OpenAI   | https://platform.openai.com/   |
| Claude   | https://console.anthropic.com/ |
| 智谱 GLM | https://open.bigmodel.cn/      |
| 通义千问 | https://dashscope.aliyun.com/  |

---

## 七、故障排查

### 问题：插件未加载

```bash
# 检查是否创建了启用标志
ls .yoruprism-data/plugins/ai-chat.enabled

# 检查 manifest.json 格式
python -m json.tool .yoruprism-data/plugins/ai-chat/manifest.json
```

### 问题：API 请求失败

1. 检查 API Key 是否正确
2. 检查 Base URL 是否正确
3. 检查网络连接
4. 查看审计日志（点击 🔍）

### 问题：Python 未找到

```bash
# 检查 Python 是否可用
python --version

# 如果不可用，安装 Python 3.8+
```

---

## 八、下一步

- [完整实现方案](../reference/legacy-ai-chat-plugin.md)
- [插件开发指南](../reference/legacy-plugin-development.zh-CN.md)
