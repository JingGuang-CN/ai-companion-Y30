# Y30 Desktop

[Repository overview](../README.md) | [中文说明](../README.zh-CN.md) | [中文功能参考](../docs/reference/desktop-runtime.zh-CN.md)

Electron manages windows and IPC; a single Cordis host composes plugins; React renders application state. See [architecture](../docs/architecture.md) for boundaries and [development](../docs/guides/development.md) for setup and model assets.

```powershell
npm ci
npm test
npm run build
npm start
```

| Directory         | Responsibility                                                 |
| ----------------- | -------------------------------------------------------------- |
| `electron/`       | Main process, preload allowlist, IPC                           |
| `runtime/`        | Plugin discovery, composition, state and request routing       |
| `plugins/`        | Domain services and disposable registrations                   |
| `src/pages/`      | Individual feature screens; optional pages load on demand      |
| `src/components/` | Shared rendering primitives                                    |
| `src/lib/`        | Pure renderer helpers                                          |
| `tests/`          | Unit tests and deterministic contract fixtures                 |
| `scripts/`        | Contract smoke, Electron UI smoke, benchmarks, worker fixtures |

Commands: `npm test` runs unit and contract tests; `npm run test:unit` runs unit tests; `npm run smoke:ui` exercises Electron UI; `npm run bench` measures candidate selection. Contract smoke injects a deterministic embedder and a fake voice worker. Real model accuracy and latency are separate integration checks. `npm run dev` starts Vite on port 5317; it does not start Electron.

Model keys and local settings belong to `.data/` or `Y30_DATA_DIR`. Use `Y30_DISABLE_GPU=1` only when software rendering is needed. Production embedding always uses the local ONNX model; test embeddings are passed explicitly through host/plugin configuration.
