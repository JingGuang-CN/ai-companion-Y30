# Contributing

**English** | [简体中文](CONTRIBUTING.zh-CN.md)

Read the [architecture](docs/architecture.md) and [development guide](docs/guides/development.md) before changing module boundaries. Keep changes reproducible with the checked-in dependency lockfiles. Do not update dependency versions as part of unrelated refactors.

## Code organization

- Keep Electron IPC and window management in `desktop-next/electron`, composition in `runtime`, domain behavior in `plugins`, and rendering in `src`.
- Keep Electron Vue pages in `desktop-next/src/pages`, shared components in `src/components`, state and IPC composition in `src/composables`, and localized strings in `src/i18n`. Maintain both languages and matching interpolation variables. The legacy React frontend remains in `frontend`. Avoid importing an application entry point from a child component.
- Keep Android UI, domain rules, data access, network clients, and device tools in their existing packages. Both Android applications compile `android/shared/vmem/src/main/kotlin`; update shared memory behavior there.
- Treat legacy Rust/Tauri and Electron plugin protocols as separate contracts. Moving executable packages requires updating launchers, path dependencies, and tests together.
- Keep side effects at module boundaries. Every plugin registration, listener, timer, and worker needs a matching disposer.

## Comments and naming

Write code comments and API documentation in English. Keep Chinese UI text, prompts, test fixtures, and localized documents in their original language. Explain an invariant, a non-obvious tradeoff, units, or a public contract; avoid narrating the next statement, dated development diaries, decorative dividers, and commented-out implementations. Put design history in `docs/archive` and durable decisions in `docs/design`. Preserve license notices and tool directives.

Use descriptive names and existing language conventions: PascalCase for Vue/React components and Kotlin/Rust types, camelCase for JS/Kotlin values, and snake_case for Rust/Python values. Follow `.editorconfig`. Use the surrounding style for existing files; avoid formatting unrelated code. New JavaScript uses ESM except Electron's explicit `.cjs` entries. Avoid new runtime dependencies unless they solve a demonstrated need.

Preserve `desktop-next/vendor/winui-on-web` source integrity and third-party notices. Keep application adapters outside the vendored library. Run renderer contract and formatting checks for Vue changes.

## Performance

Use repeatable workloads and representative data to assess performance. Preserve error behavior, lifecycle cleanup, and persisted formats. Keep benchmarks separate from correctness assertions; timing thresholds are machine-dependent.

## Checks

```powershell
npm run check
npm test
npm run build
npm run test:rust
```

Run Android compilation for changes to Android or shared sources; the required SDK, Gradle and local AAR are described in the development guide. Run Electron UI smoke for renderer/IPC changes when Electron is available. Record unavailable checks explicitly. Tests must cover behavior, edge cases, and regressions; avoid assertions that merely mirror implementation details.

Keep the English and Simplified Chinese versions of the root README, documentation index, development guide, architecture, and contributing guidelines aligned when changing their content. Add usage instructions under `docs/guides`, API tables under `docs/reference`, and designs under `docs/design`. Archived evidence remains historical even if a filename used to say “current”.
