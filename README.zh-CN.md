# YoruPrism

[English](README.md) | **简体中文**

本地优先的 AI 伴侣项目，包含 Android 应用、基于 Electron/Cordis 的桌面重写版，以及保留维护的 Rust/Tauri 桌面实现。支持对话、角色状态、提示词、工具调用、语音和向量记忆。各端目前分别实现业务与存储，不能直接互换数据或插件。

项目处于开发阶段，尚未提供稳定的跨版本兼容承诺。本文与[文档索引](docs/README.zh-CN.md)是开发入口；历史报告中的设备数据、版本号和测试记录仅代表当时状态。

## 快速开始

桌面重写版使用 Node.js 22.12+ 或 24 LTS、npm，以及依赖安装所需的网络。无需 API Key 即可使用离线演示；真实模型在应用的 API 设置页配置。Electron 桌面端与 Android 均支持 Chat Completions、Responses，详见[模型 API 配置](docs/guides/model-api.zh-CN.md)。

```powershell
npm ci --prefix desktop-next
npm run build --prefix desktop-next
npm start --prefix desktop-next
```

`npm run dev --prefix desktop-next` 只启动 Vite。Electron 开发模式、Android、旧桌面端及模型资源配置见[开发指南](docs/guides/development.zh-CN.md)。

## 系统架构

```mermaid
flowchart LR
  subgraph Android["Android 应用"]
    Compose["Compose 界面"] --> Domain["对话、角色与心跳"]
    Domain --> Room[("Room 与偏好设置")]
  end
  subgraph Electron["Electron 桌面端"]
    Vue["Vue 界面"] --> IPC["Electron IPC"]
    IPC --> Plugins["Cordis 插件"]
  end
  subgraph Legacy["旧桌面端"]
    Frontend["React 界面"] --> Tauri["Tauri 外壳"]
    Tauri --> Rust["Rust 宿主与内核"]
  end
```

三套应用分别维护运行时与存储格式。角色、情绪、关系状态和主动互动属于产品功能；组件依赖与请求处理流程见[架构说明](docs/architecture.zh-CN.md)。

## 仓库结构

| 路径                   | 职责                                                  |
| ---------------------- | ----------------------------------------------------- |
| `android/app/`         | Android 主应用：Kotlin、Compose、Room                 |
| `android/vmem/`        | 独立向量记忆应用与 AIDL 服务                          |
| `android/shared/vmem/` | 两个 Android 应用共用的记忆引擎、分词、推理和数据源码 |
| `desktop-next/`        | Electron 外壳、Cordis 运行时、插件和 Vue 页面         |
| `core/`、`host/`       | 旧桌面端 Rust 内核与 NDJSON-RPC 宿主                  |
| `shell/`、`frontend/`  | 旧桌面端 Tauri 外壳与 React 前端                      |
| `ext/`、`samples/`     | 旧运行时扩展与示例                                    |
| `scripts/`             | 仓库检查、开发工具与记忆导入脚本                      |
| `docs/`                | 使用指南、参考、设计与历史归档                        |

## 验证

在仓库根目录执行；两个前端应先分别运行 `npm ci`。

```powershell
npm run check
npm test
npm run build
npm run test:rust
npm run bench --prefix desktop-next
```

`npm test` 包含无模型权重的单元测试和桌面契约测试。`npm run smoke:ui --prefix desktop-next` 另行验证 Electron 界面，需要可运行的 Electron。真实 ONNX 模型质量、设备权限和 Android 真机行为需在对应环境验证。

## 文档与贡献

- [文档索引](docs/README.zh-CN.md)：按用途查找现行文档与历史材料。
- [开发指南](docs/guides/development.zh-CN.md)：构建、运行、模型资源、环境变量与验证。
- [架构说明](docs/architecture.zh-CN.md)：模块边界与数据流。
- [贡献规范](CONTRIBUTING.zh-CN.md)：英文注释、代码边界与提交检查。

运行数据、API Key、模型权重、APK 和本地环境配置不入库。API Key 由用户在本机设置；桌面保存的凭据位于本地数据目录。许可信息见 [LICENSE](LICENSE) 与[第三方声明](THIRD_PARTY_NOTICES.md)。
