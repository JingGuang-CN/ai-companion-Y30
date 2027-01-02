# 开发指南

[English](development.md) | **简体中文**

除非命令中明确切换目录，以下命令均在仓库根目录执行。使用仓库中的 npm 与 Cargo 锁文件。仓库目前没有根级 Cargo workspace，也没有 Android Gradle wrapper；各 Rust 包沿用各自的构建目录，以保持 Tauri 对宿主可执行文件的路径查找有效。

## Electron 桌面端

使用 Node.js 22.12+ 或 Node.js 24 LTS 与 npm。Windows 是主要桌面开发平台；本地语音引擎和旧版设备工具还受各自的平台条件限制。

```powershell
npm ci --prefix desktop-next
npm run build --prefix desktop-next
npm start --prefix desktop-next
```

使用热更新时，在一个终端运行 `npm run dev --prefix desktop-next`，再在另一个 PowerShell 终端执行：

```powershell
$env:VITE_DEV_SERVER_URL = 'http://localhost:5317'
npm start --prefix desktop-next
```

在 API 设置页配置 Base URL、模型名称、API Key 与 Chat Completions 或 Responses 格式。两端地址规则见[模型 API 配置](model-api.zh-CN.md)。未配置密钥时，LLM 插件使用本地演示响应，不执行真实模型推理。

| 环境变量                                                  | 用途                                          |
| --------------------------------------------------------- | --------------------------------------------- |
| `YORUPRISM_DATA_DIR`                                            | 覆盖桌面数据目录，默认为 `desktop-next/.data` |
| `VITE_DEV_SERVER_URL`                                     | 从 Vite 开发服务器加载界面，替代构建产物      |
| `DEEPSEEK_API_KEY`、`DEEPSEEK_MODEL`、`DEEPSEEK_BASE_URL` | 未被已保存设置覆盖时使用的模型默认值          |
| `YORUPRISM_DISABLE_GPU=1`                                       | 在 GPU 驱动不兼容的设备上启用软件渲染         |
| `YORUPRISM_TTS_PYTHON`、`YORUPRISM_TTS_WORKER`                        | 覆盖语音工作进程的解释器与脚本路径            |
| `YORUPRISM_GENIE_DATA_DIR`                                      | 覆盖本地 Genie-TTS 数据目录                   |

向量记忆需要本地 bge-small-zh 模型权重与分词器。将 `model.onnx` 和 `tokenizer.json` 放入 `desktop-next/models/vmem`。嵌入模型加载器也会检查 Android 资源目录，并支持 `onnx/model.onnx` 子路径。缺少权重时，记忆引擎显示为不可用。

语音功能需要安装 `genie_tts`、ONNX Runtime 的本地 Python 环境，以及用户配置的角色模型和参考音频。默认路径相对于 `desktop-next/models/genie-tts/`，分别为 `genie-data/`、`yuki/` 和 `reference/yuki_high.wav`。已保存的配置优先于默认值。详见[运行时参考](../reference/desktop-runtime.zh-CN.md)。

## Android

构建配置使用 Java/Kotlin JVM 17、Android SDK 35，最低支持 Android API 26。安装 JDK 17 或与 Gradle 兼容的更新版 JDK、SDK 35 与构建工具，以及兼容的 Gradle 发行版；原开发环境使用 Gradle 8.14.x。

```powershell
Set-Location android
gradle :app:compileDebugKotlin :vmem:compileDebugKotlin :app:testDebugUnitTest
gradle :app:assembleDebug :vmem:assembleDebug
```

两个模块都是独立的 Android 应用，共同编译 `android/shared/vmem/src/main/kotlin` 中的记忆源码。仓库没有 Gradle wrapper。

以下文件与目录不纳入版本控制：

| 路径                                                | 所需资源                                                |
| --------------------------------------------------- | ------------------------------------------------------- |
| `android/app/libs/sherpa-onnx-nort.aar`             | Sherpa Android 库，需移除其中重复的 ONNX Runtime 原生库 |
| `android/app/src/main/assets/sherpa-asr-zh_en/`     | ASR 编码器、解码器、joiner 与词元文件                   |
| `android/app/src/main/assets/sherpa-tts-zh_en/`     | TTS 模型、词元、词典、字典与 FST 文件                   |
| `android/app/src/main/assets/vmem/onnx/model.onnx`  | 主应用的嵌入模型权重                                    |
| `android/vmem/src/main/assets/vmem/onnx/model.onnx` | 独立记忆应用的嵌入模型权重                              |

编译引用 Sherpa API 的类时需要本地 AAR；运行语音与记忆功能时需要相应模型资源。分词器词表已纳入版本控制。通过 `ANDROID_HOME` 或被忽略的 `android/local.properties` 配置 SDK 路径。设备权限与模型延迟需要在设备上验证。

纯 Kotlin API 协议测试还可独立运行，不依赖 Android SDK、模型资源或本地 AAR。在仓库根目录执行：

```powershell
gradle -p android/protocol-tests test
```

这个独立 JVM 测试工程直接编译生产代码中的协议与用量适配器，覆盖请求转换、图片、工具回填、流式完成及失败、旧协议兼容和用量统计。它还将生产 F3、模型门、轻量调用与参数代码和仅供 JVM 使用的边界替身一起编译，通过本地 HTTP 服务验证辅助预算配置与未完成响应处理。替身代替 Android 存储及无关服务，不验证 Android 持久化或界面行为。CI 单独运行此任务。

## 旧版 Rust/Tauri 桌面端

安装 Rust、本机编译器与链接器、npm，以及 Tauri 所需的平台依赖。Windows 需要 Visual Studio C++ 构建工具与 WebView2。保留这些包的现有路径。

```powershell
cargo test --manifest-path core/Cargo.toml --locked
cargo test --manifest-path host/Cargo.toml --locked
cargo build --manifest-path host/Cargo.toml --locked
npm ci --prefix frontend
npm run build --prefix frontend
cargo run --manifest-path shell/Cargo.toml --locked
```

`启动YoruPrism.bat` 先构建旧版宿主与内嵌前端，再运行 Tauri 外壳。重新构建可执行文件前应关闭已运行的实例。Electron 重写版使用本指南中的独立启动命令。

## 验证

```powershell
npm run check
npm test
npm run build
npm run test:rust
npm run bench --prefix desktop-next
npm run check:renderer --prefix desktop-next
npm run format:check --prefix desktop-next
npm run smoke:ui --prefix desktop-next
```

根目录检查命令验证维护中文档的链接、模块边界与 Node 语法。单元测试覆盖检索排序、同分处理、阈值与缓存清理。记忆引擎契约使用显式嵌入向量，运行时冒烟测试使用模拟语音工作进程，并在缺少权重时验证模型不可用的行为。测试不需要 API Key 或 Python 包；真实嵌入集成场景在本地模型可用时运行，否则明确标记为跳过。界面契约检查覆盖双语键、Markdown 安全与第三方源码完整性；格式检查覆盖维护中的渲染层、Electron、运行时、插件、脚本与测试源码。真实模型的语义质量需要使用实际模型资源验证。

界面冒烟测试需要 Electron 与可用的桌面会话，生成的截图不纳入版本控制。Rust 宿主测试包含操作系统探测，并在 CI 的 Windows 环境中执行。
