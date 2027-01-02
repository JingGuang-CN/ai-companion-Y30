# YoruPrism

**English** | [简体中文](README.zh-CN.md)

A local-first AI companion with an Android application, an Electron/Cordis desktop rewrite, and a retained Rust/Tauri desktop implementation. Features include conversations, character state, prompts, tool calls, speech, and vector memory. Application stacks currently own their runtimes and storage; their data and plugin formats are not interchangeable.

The project is in development. Interfaces and storage formats may change. Start here or at the [documentation index](docs/README.md); archived reports describe their original development snapshots.

## Quick start

Use Node.js 22.12+ or 24 LTS and npm. The desktop can demonstrate conversations without an API key; configure a real model through its API settings page. Both the Electron desktop and Android support Chat Completions and Responses; see [model API setup](docs/guides/model-api.md).

```powershell
npm ci --prefix desktop-next
npm run build --prefix desktop-next
npm start --prefix desktop-next
```

`npm run dev --prefix desktop-next` starts Vite only. See the [development guide](docs/guides/development.md) for Electron hot reload, Android, legacy desktop builds, and model resources.

## Architecture

```mermaid
flowchart LR
  subgraph Android["Android"]
    Compose["Compose UI"] --> Domain["Chat, character, and heartbeat"]
    Domain --> Room[("Room and preferences")]
  end
  subgraph Electron["Electron desktop"]
    Vue["Vue UI"] --> IPC["Electron IPC"]
    IPC --> Plugins["Cordis plugins"]
  end
  subgraph Legacy["Legacy desktop"]
    Frontend["React UI"] --> Tauri["Tauri shell"]
    Tauri --> Rust["Rust host and core"]
  end
```

The three stacks use separate runtimes and data formats. See [Architecture](docs/architecture.md) for component dependencies and request flow.

## Repository

| Path                   | Responsibility                                                   |
| ---------------------- | ---------------------------------------------------------------- |
| `android/app/`         | Android companion: Kotlin, Compose, Room                         |
| `android/vmem/`        | Independent memory application and AIDL service                  |
| `android/shared/vmem/` | Shared Android memory, tokenization, inference, and data sources |
| `desktop-next/`        | Electron shell, Cordis runtime, plugins, Vue pages               |
| `core/`, `host/`       | Legacy Rust kernel and NDJSON-RPC host                           |
| `shell/`, `frontend/`  | Legacy Tauri shell and React renderer                            |
| `ext/`, `samples/`     | Legacy runtime extensions and examples                           |
| `scripts/`             | Repository checks, development utilities, memory import tools    |
| `docs/`                | Guides, reference, designs, historical archives                  |

## Validation

Run from the repository root after installing each frontend's dependencies:

```powershell
npm run check
npm test
npm run build
npm run test:rust
npm run bench --prefix desktop-next
```

Unit and contract tests require no model weights. Electron UI smoke is available as `npm run smoke:ui --prefix desktop-next` and requires a working Electron installation. Real ONNX inference, Android permissions, and device behavior need their respective runtime environments.

## Documentation and contributions

- [Documentation index](docs/README.md): maintained entry points and historical material.
- [Development](docs/guides/development.md): setup, resources, configuration, validation.
- [Architecture](docs/architecture.md): application boundaries and data flow.
- [Contributing](CONTRIBUTING.md): code organization, English comments, review checks.

Keep API keys, runtime databases, model weights, local configuration, and build outputs out of version control. Desktop credentials are configured by the user and stored in the local data directory. See [LICENSE](LICENSE) and [third-party notices](THIRD_PARTY_NOTICES.md) for licensing information.
