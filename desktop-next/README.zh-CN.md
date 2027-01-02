# YoruPrism 桌面端

[English](README.md) | **简体中文**

Electron 管理窗口与 IPC，单一 Cordis 宿主负责插件装配，Vue 3 使用 WinUIonWeb 控件渲染应用状态。模块边界见[架构说明](../docs/architecture.zh-CN.md)，环境与模型资源配置见[开发指南](../docs/guides/development.zh-CN.md)。

## 运行

使用 Node.js 22.12+ 与 npm，在本目录执行：

```powershell
npm ci
npm run build
npm start
```

`npm run dev` 在 5317 端口启动 Vite。按开发指南配置 `VITE_DEV_SERVER_URL` 后，在第二个终端启动 Electron。真实模型通过 API 设置页配置；未配置 API Key 时，LLM 服务返回本地演示响应。

## 目录结构

| 目录                   | 职责                                         |
| ---------------------- | -------------------------------------------- |
| `electron/`            | 主进程、preload 白名单与 IPC                 |
| `runtime/`             | 插件发现、装配、状态与请求路由               |
| `plugins/`             | 领域服务与可注销的注册项                     |
| `src/pages/`           | 八个功能页面，非默认页面按需加载             |
| `src/components/`      | Markdown、插件槽位、对话框与服务状态         |
| `src/composables/`     | IPC 订阅、对话状态与音频生命周期             |
| `src/i18n/`            | 中英文文案与格式化                           |
| `src/ui.js`            | WinUIonWeb 导入与控件注册                    |
| `vendor/winui-on-web/` | 第三方源码、许可与完整性清单                 |
| `tests/`               | 单元测试与确定性契约测试数据                 |
| `scripts/`             | 运行时契约、界面场景、基准与工作进程测试数据 |

## 界面与配置

八个页面均支持简体中文与英文。在设置页切换语言与外观，语言选择保存于 `localStorage['yoruprism-locale']`。用户消息、模型响应、提示词正文、自定义引擎名称与插件原始诊断保留原语言。界面语言切换不改写存储内容或模型指令。

Markdown 渲染通过 unified 与 remark-gfm 构造 Vue 元素。原始 HTML 不执行；链接与图片仅接受 HTTP(S) 地址，外链经 preload 的 IPC 白名单打开。主题状态由宿主持久化，并映射到 WinUI 控件资源。

模型密钥与本地配置位于 `.data/` 或 `YORUPRISM_DATA_DIR`。向量检索需要本地 ONNX 权重，语音合成需要配置 Python、角色模型与参考音频。需要软件渲染时设置 `YORUPRISM_DISABLE_GPU=1`。

模型接入支持 Chat Completions 与 Responses，并保存所选 API 格式。地址规则见[模型 API 配置](../docs/guides/model-api.zh-CN.md)，工具循环约定见[协议参考](../docs/reference/model-api.zh-CN.md)。

## 检查

`npm test` 执行单元测试、界面与运行时契约；`npm run test:unit` 执行检索与模型 API 单元测试。`npm run check:renderer` 检查双语键、Markdown 处理与第三方源码完整性。`npm run format:check` 检查维护中的桌面端代码格式（渲染层、Electron、运行时、插件、脚本与测试）。构建后使用 `npm run smoke:ui` 验证 Electron 界面，测试使用独立临时数据与模拟语音工作进程。`npm run bench` 测量候选选择。

记忆引擎契约使用显式测试向量。运行时契约在缺少权重时明确跳过真实模型场景，并验证模型不可用的行为。实际语义质量与模型延迟需要使用对应资源验证。

组件来源与集成见[集成说明](vendor/winui-on-web/README.yoruprism.md)、[第三方声明](../THIRD_PARTY_NOTICES.md)与[许可文件](../LICENSE)。保留第三方源码及其许可声明的完整性。
