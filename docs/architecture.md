# Architecture

**English** | [简体中文](architecture.zh-CN.md)

YoruPrism provides an Android companion application, an Electron desktop application, and a legacy Rust/Tauri desktop implementation. Character, emotion, relationship, and proactive interaction are product concepts. Runtime components represent these concepts as explicit state, configuration, and model inputs.

## Application boundaries

The applications have separate runtimes and persistence formats. The shared Android source set is compiled into two APKs; it is not a shared database or a cross-platform plugin ABI.

```mermaid
flowchart TB
  subgraph Android["Android applications"]
    App["Companion APK"] --> Domain["Chat and character domain"]
    Domain --> AppDB[("Application Room database")]
    Shared["Shared memory source set"] -. "compiled into" .-> App
    Shared -. "compiled into" .-> Vmem["Memory APK and AIDL service"]
    Vmem --> MemoryDB[("Memory Room database")]
  end
  subgraph Desktop["Electron desktop"]
    Vue["Vue renderer"] --> IPC["Preload and Electron IPC"]
    IPC --> Cordis["Cordis plugin runtime"]
    Cordis --> DesktopData[("Local JSON and audio files")]
  end
  subgraph Legacy["Legacy desktop"]
    Frontend["React frontend"] --> Tauri["Tauri shell"]
    Tauri --> Host["Rust host over stdio"]
    Host --> Core["Ownership and lifecycle core"]
    Host --> LegacyData[("Host-managed persistence")]
  end
```

| Stack          | Application entry                          | Composition                                    | Persistence                                      |
| -------------- | ------------------------------------------ | ---------------------------------------------- | ------------------------------------------------ |
| Android        | `MainActivity` and `YoruPrismApp`                | Compose, ViewModel, domain and device services | Room and SharedPreferences                       |
| Electron       | `desktop-next/electron/main.cjs`           | Electron IPC and a Cordis context              | JSON configuration, sessions, vectors, and audio |
| Legacy desktop | `shell/src/main.rs` and `host/src/main.rs` | Tauri commands and NDJSON-RPC over stdio       | Host-managed files and snapshots                 |

## Electron composition

`runtime/host.mjs` discovers plugin entry modules, creates Cordis components, routes requests, and publishes state. `package.json` supplies display metadata; `index.mjs` supplies the component implementation. Required services use Cordis injection. Optional services are resolved when needed.

```mermaid
flowchart LR
  Renderer["Vue pages"] --> Preload["Preload allowlist"]
  Preload --> Main["Electron IPC handlers"]
  Main --> Runtime["Cordis host"]
  Runtime --> Agent["agent-loop / chat service"]
  Agent -->|requires| LLM["llm-deepseek / llm"]
  Agent -->|requires| Session["session-store / session"]
  Agent -->|requires| Tools["tools-shell / tools"]
  Agent -. "optional" .-> Prompts["prompts"]
  Agent -. "optional" .-> Memory["vector-memory"]
  Agent -. "optional" .-> TTS["tts"]
  Theme["theme / appearance"] --> Bridge["ui-bridge / theme and ui"]
  Runtime --> Theme
  Runtime --> Bridge
```

Every registration, listener, timer, and worker belongs to a plugin lifecycle. Disposing a component releases its resources. When a required service becomes unavailable, Cordis places dependent components in the waiting state.

### Conversation request

```mermaid
sequenceDiagram
  participant UI as Vue renderer
  participant IPC as Electron IPC
  participant Chat as agent-loop
  participant Store as session-store
  participant Memory as vector-memory
  participant LLM as llm service
  participant Tools as tools service
  UI->>IPC: Send user text
  IPC->>Chat: chat.send(text)
  Chat->>Store: Append user message
  opt Memory service available
    Chat->>Memory: Recall relevant entries
    Memory-->>Chat: Context text and hit metadata
  end
  loop Up to four model rounds
    Chat->>LLM: Messages and tool schemas
    LLM-->>Chat: Text or tool calls
    opt Tool calls returned
      Chat->>Tools: Execute requested tools
      Tools-->>Chat: Tool results
    end
  end
  Chat->>Store: Append assistant response
  Chat-->>IPC: Response with optional voice metadata
  IPC-->>UI: Render response
```

Prompt assembly also incorporates the available prompt and voice services. Voice synthesis precedes response persistence when a spoken segment is present. Memory extraction and summarization run after response handling.

The Vue renderer uses WinUIonWeb controls through `src/ui.js`. Page components live in `src/pages`, IPC subscriptions and audio lifecycle in `src/composables`, and translations in `src/i18n`. Optional pages load on demand. Vendored component sources and their license notices remain under `vendor/winui-on-web`.

The LLM plugin adapts the internal message/tool contract to either Chat Completions or Responses. Responses output items are kept only within a tool loop; conversation storage retains normal messages. See the [protocol reference](reference/model-api.md).

## Android domain and storage

```mermaid
flowchart TB
  Compose["Compose screens"] --> VM["ChatViewModel and settings state"]
  VM --> Profiles["ConversationProfile and ProfileV2"]
  VM --> Chat["LLM request assembly and tool loop"]
  VM --> Character["CharacterStateEngine"]
  Character --> State["Emotion and relationship variables"]
  State --> Chat
  Profiles --> Chat
  Service["YoruPrismForegroundService"] --> Runner["HeartbeatRunner"]
  Profiles --> Runner
  State --> Runner
  Runner --> Gate["Probability sampling and model decision"]
  Gate --> Messages[("Messages by conversation ID")]
  Chat --> Messages
  Gate --> Notify["Notification delivery"]
```

Background scheduling uses explicit conversation IDs. Profile configuration controls character-state injection, memory integration, proactive messages, notifications, and diagnostic settings. These controls select product behavior without changing the meanings of the character variables.

Both `:app` and `:vmem` compile `android/shared/vmem/src/main/kotlin`. This source set contains the memory data model, DAO, database, tokenizer, ONNX embedder, parcelable, and retrieval engine. Each APK owns its assets and application data. The independent memory APK exposes an AIDL service.

## Vector memory

```mermaid
flowchart LR
  Query["Query text"] --> Embed["Local ONNX embedding"]
  Embed --> Score["Cosine similarity and time decay"]
  Rows[("Stored memory entries")] --> Score
  Score --> Pool["Candidate selection"]
  Pool --> Rerank["Lexical reranking"]
  Rerank --> Context["Prompt context"]
  Context --> Feedback["Confirm selected hits"]
  Feedback --> Rows
  Timer["Periodic maintenance"] --> Rows
```

For elapsed time $\Delta t$ and type-dependent half-life $H$, temporal retention is

$$
\lambda = \frac{\ln 2}{H}, \qquad
T(\Delta t) = e^{-\lambda\max(0,\Delta t)}.
$$

The semantic score and lexical adjustment are

$$
S = \operatorname{cos}(q,v)\, I\, T\, w_{\mathrm{state}},
\qquad
S_{\mathrm{final}} = S\left(1+0.35\ell\right),
$$

where $I$ is importance, $w_{\mathrm{state}}$ is $1$ for active entries and $0.3$ for dormant entries, and $\ell$ is query-token overlap. The conversation injection threshold is a cosine similarity of $0.55$. Search results receive feedback only after their content is included in a prompt.

## Documentation scope

See [Development](guides/development.md) for commands and resource configuration, [desktop runtime reference](reference/desktop-runtime.zh-CN.md) for service methods, and [conversation profiles](design/conversation-profile-v2.zh-CN.md) for Android configuration. Legacy plugin documents apply to the Rust host. Files under `docs/archive` describe the recorded historical versions.
