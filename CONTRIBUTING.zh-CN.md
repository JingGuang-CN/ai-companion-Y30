# 贡献规范

[English](CONTRIBUTING.md) | **简体中文**

调整模块边界前，先阅读[架构说明](docs/architecture.zh-CN.md)与[开发指南](docs/guides/development.zh-CN.md)。使用仓库中已提交的依赖锁文件，保证变更可以复现。与依赖无关的重构不应同时更新依赖版本。

## 代码组织

- Electron IPC 与窗口管理放在 `desktop-next/electron`，组件组装放在 `runtime`，领域行为放在 `plugins`，界面渲染放在 `src`。
- Electron 的 Vue 页面放在 `desktop-next/src/pages`，复用组件放在 `src/components`，状态与 IPC 组合逻辑放在 `src/composables`，本地化文案放在 `src/i18n`。中英文文案需同时维护并保持插值变量一致。旧版 React 前端保留在 `frontend`。子组件避免导入应用入口。
- Android 界面、领域规则、数据访问、网络客户端与设备工具沿用各自的包边界。两个 Android 应用都编译 `android/shared/vmem/src/main/kotlin`；共用的记忆行为应在该目录修改。
- 旧版 Rust/Tauri 与 Electron 插件协议是独立的接口契约。移动可执行程序所属的包时，应一并更新启动器、路径依赖与测试。
- 副作用集中在模块边界。每个插件注册项、监听器、定时器与工作进程都应有对应的资源清理逻辑。

## 注释与命名

代码注释与 API 文档使用英文。中文界面文字、提示词、测试数据与本地化文档保留原语言。注释用于解释不变量、不明显的取舍、计量单位或公开接口契约，避免复述下一条语句、记录开发日记、使用装饰性分隔线或保留已注释的旧实现。设计历史放在 `docs/archive`，长期有效的设计决策放在 `docs/design`。保留许可声明与工具指令。

使用含义明确的名称，遵循各语言的现有约定：Vue/React 组件与 Kotlin/Rust 类型使用 PascalCase，JS/Kotlin 值使用 camelCase，Rust/Python 值使用 snake_case。遵循 `.editorconfig`。修改既有文件时沿用周围代码的风格，避免格式化无关代码。新增 JavaScript 使用 ESM；Electron 中明确使用 `.cjs` 的入口除外。仅在有明确需求时增加运行时依赖。

保留 `desktop-next/vendor/winui-on-web` 源码完整性与第三方声明，应用适配逻辑放在第三方库目录之外。修改 Vue 渲染层时运行界面契约与格式检查。

## 性能

使用可重复的负载与有代表性的数据评估性能。保持错误处理、生命周期清理与持久化格式的行为一致。基准测试与正确性断言分开；耗时阈值受运行设备影响。

## 检查

```powershell
npm run check
npm test
npm run build
npm run test:rust
```

修改 Android 或共享源码时，应执行 Android 编译；所需 SDK、Gradle 与本地 AAR 见开发指南。修改渲染进程或 IPC 时，在 Electron 可用的环境执行界面冒烟测试。无法执行的检查应明确说明。测试应覆盖行为、边界条件与回归场景，避免仅复述实现细节的断言。

修改根 README、文档索引、开发指南、架构说明或贡献规范时，应同步对应的中英文版本。使用说明放在 `docs/guides`，API 表格放在 `docs/reference`，设计放在 `docs/design`。归档内容属于历史资料，即使原文件名曾包含“当前状态”也不例外。
