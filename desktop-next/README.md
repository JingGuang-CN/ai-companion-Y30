# YoruPrism Desktop

**English** | [简体中文](README.zh-CN.md)

Electron manages windows and IPC, a single Cordis host composes plugins, and Vue 3 renders application state with WinUIonWeb controls. See the [architecture](../docs/architecture.md) for boundaries and the [development guide](../docs/guides/development.md) for environment setup and model resources.

## Run

Use Node.js 22.12+ and npm. Run these commands from this directory:

```powershell
npm ci
npm run build
npm start
```

`npm run dev` starts Vite on port 5317. Start Electron in a second terminal with `VITE_DEV_SERVER_URL` configured as described in the development guide. Configure a real model in API settings; without an API key the LLM service returns local demonstration responses.

## Directory structure

| Directory              | Responsibility                                                   |
| ---------------------- | ---------------------------------------------------------------- |
| `electron/`            | Main process, preload allowlist, and IPC                         |
| `runtime/`             | Plugin discovery, composition, state, and request routing        |
| `plugins/`             | Domain services and disposable registrations                     |
| `src/pages/`           | Eight feature pages; optional pages load on demand               |
| `src/components/`      | Markdown, plugin slots, dialogs, and service status              |
| `src/composables/`     | IPC subscriptions, conversation state, and audio lifecycle       |
| `src/i18n/`            | Simplified Chinese and English text and formatting               |
| `src/ui.js`            | WinUIonWeb imports and control registration                      |
| `vendor/winui-on-web/` | Third-party sources, licenses, and integrity manifest            |
| `tests/`               | Unit tests and deterministic contract fixtures                   |
| `scripts/`             | Runtime contracts, UI scenarios, benchmarks, and worker fixtures |

## Interface and configuration

All eight pages support Simplified Chinese and English. The settings page changes language and appearance, with the locale saved in `localStorage['yoruprism-locale']`. User messages, model responses, prompt bodies, custom engine names, and raw plugin diagnostics retain their original language. Interface language changes do not rewrite stored content or model instructions.

The Markdown renderer uses unified and remark-gfm to construct Vue elements. Raw HTML is not executed; links and images accept HTTP(S) URLs, and external links use the preload IPC allowlist. Theme state is persisted by the host and mapped to WinUI control resources.

Model keys and local settings belong to `.data/` or `YORUPRISM_DATA_DIR`. Vector retrieval requires local ONNX weights; voice synthesis requires configured Python, character models, and reference audio. Use `YORUPRISM_DISABLE_GPU=1` when software rendering is required.

Model connections support Chat Completions and Responses with a saved API format. See [model API setup](../docs/guides/model-api.md) for endpoint rules and [protocol reference](../docs/reference/model-api.md) for tool-loop behavior.

## Checks

`npm test` runs unit, renderer, and runtime contracts; `npm run test:unit` runs retrieval and model API unit tests. `npm run check:renderer` checks locale keys, Markdown handling, and vendored source integrity. `npm run format:check` checks formatting of maintained desktop-next code (renderer, Electron, runtime, plugins, scripts, and tests). `npm run smoke:ui` exercises Electron after a build, using separate temporary data and a fake voice worker. `npm run bench` measures candidate selection.

Memory engine contracts use explicit test vectors. Runtime contracts report real-model scenarios as skipped when weights are absent and verify unavailable-model behavior. Real semantic quality and model latency require the corresponding resources.

Component provenance and integration are described in the [integration notes](vendor/winui-on-web/README.yoruprism.md), [third-party notices](../THIRD_PARTY_NOTICES.md), and [license](../LICENSE). Keep vendored source and license notices intact.
