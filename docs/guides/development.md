# Development

**English** | [简体中文](development.zh-CN.md)

Commands below run from the repository root unless a directory change is shown. Use the checked-in npm/Cargo lockfiles. This repository does not yet have a root Cargo workspace or Android Gradle wrapper; each Rust package keeps its existing target directory so the Tauri host lookup remains valid.

## Electron desktop

Use Node.js 22.12+ or Node.js 24 LTS and npm. Windows is the primary desktop development platform; local voice engines and legacy device tools have additional platform constraints.

```powershell
npm ci --prefix desktop-next
npm run build --prefix desktop-next
npm start --prefix desktop-next
```

For hot reload, run `npm run dev --prefix desktop-next` in one terminal. In another PowerShell terminal:

```powershell
$env:VITE_DEV_SERVER_URL = 'http://localhost:5317'
npm start --prefix desktop-next
```

The API settings page accepts a base URL, model name, API key, and Chat Completions or Responses format. See [model API setup](model-api.md) for desktop and Android endpoint rules. With no key the LLM plugin runs a local demonstration. This does not provide real model inference.

| Variable                                                  | Purpose                                                                |
| --------------------------------------------------------- | ---------------------------------------------------------------------- |
| `YORUPRISM_DATA_DIR`                                            | Override the desktop data directory; defaults to `desktop-next/.data`  |
| `VITE_DEV_SERVER_URL`                                     | Load the Vite renderer instead of built files                          |
| `DEEPSEEK_API_KEY`, `DEEPSEEK_MODEL`, `DEEPSEEK_BASE_URL` | Model defaults when no saved setting overrides them                    |
| `YORUPRISM_DISABLE_GPU=1`                                       | Opt into software rendering for machines with incompatible GPU drivers |
| `YORUPRISM_TTS_PYTHON`, `YORUPRISM_TTS_WORKER`                        | Override the voice worker executable and script                        |
| `YORUPRISM_GENIE_DATA_DIR`                                      | Override local Genie-TTS data                                          |

Vector memory requires local bge-small-zh model weights and a tokenizer. Place `model.onnx` and `tokenizer.json` under `desktop-next/models/vmem`. The embedder also checks Android assets and supports an `onnx/model.onnx` subpath. Missing weights appear as an unavailable memory engine. Voice requires a local Python environment with `genie_tts`, ONNX Runtime, and user-configured character/reference audio files. Default paths are relative to `desktop-next/models/genie-tts/`: `genie-data/`, `yuki/`, and `reference/yuki_high.wav`. Saved configuration takes precedence over defaults. See the [runtime reference](../reference/desktop-runtime.zh-CN.md).

## Android

The build files target Java/Kotlin JVM 17, Android SDK 35, and Android API 26+. Install JDK 17 or a Gradle-compatible newer JDK, SDK 35/build tools, and a compatible Gradle distribution (the original development setup used Gradle 8.14.x).

```powershell
Set-Location android
gradle :app:compileDebugKotlin :vmem:compileDebugKotlin :app:testDebugUnitTest
gradle :app:assembleDebug :vmem:assembleDebug
```

Both modules are Android applications. Their common memory code is compiled from `android/shared/vmem/src/main/kotlin`. There is no Gradle wrapper in the repository.

Files excluded from version control:

| Path                                                | Required resource                                                              |
| --------------------------------------------------- | ------------------------------------------------------------------------------ |
| `android/app/libs/sherpa-onnx-nort.aar`             | Sherpa Android library, with its duplicate ONNX Runtime native library removed |
| `android/app/src/main/assets/sherpa-asr-zh_en/`     | ASR encoder, decoder, joiner, and tokens                                       |
| `android/app/src/main/assets/sherpa-tts-zh_en/`     | TTS model, tokens, lexicon, dictionary, and FST files                          |
| `android/app/src/main/assets/vmem/onnx/model.onnx`  | Main application's embedding weights                                           |
| `android/vmem/src/main/assets/vmem/onnx/model.onnx` | Independent memory application's embedding weights                             |

The local AAR is needed to compile classes that import Sherpa APIs. Model assets are needed to exercise speech and memory at runtime. Tokenizer vocabularies are checked in. Configure SDK location using `ANDROID_HOME` or ignored `android/local.properties`. Device permissions and model latency require device validation.

The pure Kotlin API protocol tests can also run without an Android SDK, model assets, or the local AAR. From the repository root:

```powershell
gradle -p android/protocol-tests test
```

This standalone JVM test build compiles the production protocol and usage adapters directly. It covers request conversion, image parts, tool results, stream completion/failures, legacy compatibility, and usage counters. It also compiles the production F3, GATE, lightweight caller, and parameter code against JVM-only boundary fixtures, exercising configurable auxiliary budgets and incomplete-result handling through a loopback HTTP server. These fixtures replace Android storage and unrelated services; they do not verify Android persistence or UI behavior. CI runs this task separately.

## Legacy Rust/Tauri desktop

Install Rust with a native compiler/linker, npm, and the Tauri platform prerequisites (on Windows, Visual Studio C++ build tools and WebView2). Keep these packages at their current paths.

```powershell
cargo test --manifest-path core/Cargo.toml --locked
cargo test --manifest-path host/Cargo.toml --locked
cargo build --manifest-path host/Cargo.toml --locked
npm ci --prefix frontend
npm run build --prefix frontend
cargo run --manifest-path shell/Cargo.toml --locked
```

`启动YoruPrism.bat` builds the legacy host and embedded frontend, then runs the Tauri shell. Close an existing instance before rebuilding its executable. Use the separate Electron quick start for the rewrite.

## Validation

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

The root check validates maintained documentation links, module boundaries, and Node syntax. Unit tests cover retrieval ranking, ties, thresholds, and cache cleanup. Memory engine contracts use explicit embedding vectors, while runtime smoke uses a fake voice worker and verifies unavailable-model behavior when weights are absent. Tests need no API key or Python packages. Real embedding integration scenarios run when local weights are present and are reported as skipped otherwise. Renderer contracts cover locale keys, Markdown safety, and vendored source integrity; formatting checks cover maintained renderer, Electron, runtime, plugin, script, and test sources. Semantic model quality requires real model resources. UI smoke needs Electron and a working desktop session and writes ignored screenshots. Rust host tests include operating-system probes and run on Windows in CI.
