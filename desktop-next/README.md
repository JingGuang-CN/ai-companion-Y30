# Y30 Desktop Next

> 薄壳 + 单运行时 + 一切皆插件。旧桌面端（`core/host/shell/frontend`）归档不续。

## 结构

```
desktop-next/
├── electron/
│   ├── main.cjs        Electron 主进程：窗口 + IPC 转发 + 启动 host（不写业务；开窗底色读主题存档）
│   └── preload.cjs     contextBridge 白名单
├── runtime/
│   └── host.mjs        唯一的运行时真相：扫插件目录、ctx.use / fiber.dispose、状态广播、外观转发
├── plugins/            每个子目录 = 一个插件（package.json 只放展示信息，行为在 index.mjs）
│   ├── session-store   提供 session 服务，JSON 落盘
│   ├── llm-deepseek    提供 llm 服务：API 设置页配置并持久化的 OpenAI 兼容接口（默认 DeepSeek），无 Key 走离线演示
│   ├── tools-shell     提供 tools 服务 + shell_exec 工具
│   ├── agent-loop      提供 chat 服务，inject [llm, session, tools]；动态拼系统提示词
│   ├── prompts         提示词中心：内置提示词可自定义持久化，插件自带提示词只读汇总
│   ├── tts             语音合成：本机常驻 Python worker 直接调用 genie_tts（不走 HTTP）；启动预热 / 启动TTS / 关闭TTS；<tts> 独立语音气泡 + 朗读按钮 + 概率闸门
│   ├── ui-bridge       提供 theme（CSS 变量）与 ui（页面目标节点）服务
│   ├── theme           主题插件：修改并持久化主题颜色与背景图片（先只支持图片）
│   └── vector-memory   向量记忆：bge-small-zh 本地嵌入 + 三态衰减 + 命中加权 + 对话注入（对齐安卓 vmem）
├── models/vmem/        bge-small-zh-v1.5 model.onnx（约 95MB，从 android assets 复制）+ tokenizer.json
├── src/                React 渲染层（Vite）：对话 / 记忆 / 提示词 / 语音 / API 设置 / 主题 / 插件管理 / 关于
├── scripts/smoke.mjs   契约冒烟测试（纯 node，不需要 Electron，177 项；语音用 scripts/fake-genie-worker.cjs 假 worker）
└── scripts/ui-smoke.mjs  Electron 离屏界面自检（生成 19 张截图到 screenshots/；假 Python worker 验证预热/启动TTS/语音气泡/试听）
```

## 五条铁律

1. 一个仓库只允许一个运行时真相。没有并行的第二套装配器。
2. 主路径不允许特例：聊天主循环也是普通插件，不存在「原生拦截」。
3. 插件是 TS/JS 模块，不是 JSON 合同；`package.json` 只做展示与打包元数据。
4. 每个注册都有 disposer，卸载要像没装过。插件的依赖用 `inject` 声明，提供者消失时消费者自动退回「等待依赖」。
5. 不做两套装配逻辑当双保险。

## 运行

```bash
npm install
npm run smoke      # 纯 node 契约测试（177 项）
npm run build && npm start   # 构建渲染层后用 Electron 启动
npm run smoke:ui   # Electron 离屏跑完整交互并往 screenshots/ 出 19 张图（独立临时数据目录 + 假 Python worker）
npm run dev        # 只起 Vite；配合 VITE_DEV_SERVER_URL=http://localhost:5317 npm start
```

接真实模型：在应用内「API 设置」页填 Base URL / 模型 / API Key 即可（也认环境变量 `DEEPSEEK_API_KEY` / `DEEPSEEK_MODEL` / `DEEPSEEK_BASE_URL`）；不配置则走离线演示模式，仍可完整体验「工具调用 → 结果回流 → 落库」。

## 界面与设计

- 视觉沿用旧桌面端 `frontend/src/App.css`：Fluent 风格、默认主色 `#009faa`、浅/深色切换（`data-theme`）、抽屉式侧边栏（默认收起，左上浮动按钮展开）、`page-header / card / plugin-card / badge / toggle-switch` 等类名与变量保持一致。
- 页面：`对话`（chat）、`记忆`（memory）、`提示词`（prompts）、`语音`（voice）、`API 设置`（api）、`主题`（theme）、`插件管理`（plugins）、`关于`（about）。
- 对话气泡走 Markdown 渲染（`src/Markdown.jsx`：react-markdown + remark-gfm）：标题 / 粗体斜体删除线 / 有序无序与任务列表 / 行内代码与代码块 / 引用 / 表格 / 链接 / 图片；原始 HTML 一律转义不执行。链接点击交给系统浏览器（IPC `shell:open-external`，只放行 http(s)），不把应用窗口带走。离线 mock 下发「来段 markdown 排版演示」可看到完整示例。
- 颜色来源分两层：`src/app.css` 保留整套默认 token 作兜底（theme 插件未运行时就是这套）；theme 插件运行后通过 `theme.apply()` 写内联 CSS 变量整体覆盖当前模式的调色板（`--accent` `--bg` `--bg-card` `--bg-input` `--nav-bg` `--text` `--text-secondary`）。
- 深浅色模式由渲染层上报 `ui:mode`，host 落盘 `.data/ui-mode.json` 并通知 theme 插件换调色板；壳开窗时读同一份存档 + `theme.json` 的背景色避免闪白。渲染层 `localStorage['y30-theme']` 只做快速首帧，最终以数据目录里的存档为准。

## 模型 API 对接（llm-deepseek）

- 协议：OpenAI 兼容 `POST {baseUrl}/chat/completions`，默认 `https://api.deepseek.com` + `deepseek-chat`；支持标准 `tools` / `tool_calls` 回流，30s 超时；错误信息会带 HTTP 状态和接口返回的 `error.message`。
- 配置入口：「API 设置」页（侧边栏顶部）：Base URL、模型、API Key（password 输入框，界面上只显示掩码 `sk-…尾4`）。按钮：保存配置（立即生效）、测试连接（发一条 `ping` 最小请求，12s 超时，返回 成功/失败 · 模型 · 耗时 · 回复或错误）、清除已保存的 Key（回到离线演示）。
- 优先级：`.data/llm.json` 保存值 > 环境变量 `DEEPSEEK_API_KEY` / `DEEPSEEK_MODEL` / `DEEPSEEK_BASE_URL` > 默认值。没 Key = `mock` 离线演示模式，不发任何网络请求。
- 持久化：`.data/llm.json`（`{ baseUrl?, model?, apiKey? }`，明文保存在本机数据目录；写入日志/回传渲染层的永远只有掩码，日志形如 `模型配置更新 → 模式 deepseek；模型 …；Base …；Key sk-…7890（saved）`）。
- 校验：Base URL 必须是 http(s)；模型名仅允许字母数字和 `._:/-`（≤80 字符）；API Key 至少 8 位且不含空白。传空串 = 清除该项回默认（Key 传空串 = 清 Key）。
- llm 服务（`plugins/llm-deepseek`）：`mode` getter、`view()`、`configure(patch)`、`test()`、`chat(messages,{tools})`。host 暴露 `llmConfigure` / `llmTest` 与 IPC `llm:update` / `llm:test`。
- 边界：**真实 DeepSeek 请求未实测**（本机没有 Key）。已验证的是：离线 mock 通路、配置校验与掩码、落盘/重启恢复、测试连接在「未配置 Key」与「不可达地址」两条失败路径上的表现。

## 向量记忆（vector-memory，对齐安卓 vmem）

- 模型：本地 `bge-small-zh-v1.5`（`models/vmem/model.onnx` 95MB + `tokenizer.json`，从 `android/app/src/main/assets/vmem` 复制；找不到时回落去读安卓 assets）。Node 侧用 `onnxruntime-node`（N-API，Electron 主进程可用）；手写 WordPiece 分词与安卓 `BertTokenizer.kt` 同口径（CJK 逐字空格、小写、贪心 ## 子词、[CLS]…[SEP]、上限 256）；输入 `input_ids/attention_mask/token_type_ids` int64，输出 last_hidden_state 做 mean-pool + L2 归一化得 512 维向量。加载失败返回 null、不抛异常，错误显示在记忆页。
- 打分（与 `MemoryEngine.kt` 逐条一致）：`S = Sim × w_m × T`，`T = e^(-λ·Δt)`，`λ = ln2 / 半衰期`；半衰期 事实 180 天 / 偏好 30 天 / 事件 1 小时。
- 三态：`ACTIVE → DORMANT`（T<0.5）`→ OVER`（kp<0.01）；DORMANT 参与检索但 ×0.3；强相关（Sim>0.9）可唤醒回 ACTIVE。
- 检索：Sim ≥ 0.55 才进候选；粗排取 topK×4 池，再叠加词面重合（英文/数字整词 + 中文二元组，最高 +35%）重排取 topK；返回带 `sim / score` 供诊断。
- 反馈：`confirmHit` 仅在记忆真的被注入提示词后调用——imp +0.02/条（上限 1，地板 0.05）、hitCount+1、刷新 touchedAt、DORMANT 顺手唤醒。
- 维护：每 30 分钟自动跑（也可在记忆页点「立即维护」）：推进三态 → 冷却衰减（闲置 >7 天后每天 ×0.995）→ 回收 OVER 超过 30 天的记忆。
- 对话接入（`agent-loop` 通过 `ctx.get('memory')` 软依赖，不硬绑）：`recallForTurn(userText)` 命中则把「已知相关记忆：- …」包进最近一条用户消息并确认命中；回复里 `%W^…^W%` 意图刻录由 `ingestReply` 摘除并异步写入（偏好 w=0.7）；`afterReply` 在**真实模型模式**下做即时事实提取（每条用户消息一次）+ 每 50 轮对话总结（最近 50 条）——离线 mock 模式不发任何请求。
- 持久化：`.data/memory/memories.json`（元数据 + base64 float32 向量）、`.data/memory/settings.json`（enabled / autoExtract / turnCount 等）。**总开关关闭后**：不检索、不注入、不刻录、不自动提取，已存数据保留。
- 记忆页：活跃/休眠/过期统计、启用记忆与自动提取事实开关、**管理检索**（不设 0.55 阈值，返回 Top 候选并标注「可注入对话 / 低于注入线 / 字面命中」，显示 Sim 与综合分）、手动写入（类型 + 初始重要度滑杆）、全部记忆列表（状态/类型/权重/命中次数/来源/删除）、立即维护、清空全部。
- 两套检索口径：**对话注入**走 `search()`（严格 Sim ≥ 0.55，未达线不注入）；**记忆页检索测试**走 `probe()`（不设阈值，任何人看 Top 候选，字面命中置顶，并标 `injectable` 是否达到注入线）。实测：查询「职业」对「用户是一名学生」Sim 仅 0.37（低于 0.55，所以旧版记忆页空白）；`probe` 会把它作为候选列出但标「低于注入线」，这是模型能力边界而非数据丢失——换更具体的「学生」Sim 0.74 直接可注入。
- 边界：未做安卓的「按通知来源写入/按来源清空」与每对话独立记忆开关；没有从旧会话回灌；向量 base64 存在 JSON 里（个人量级够用，不是向量库）。

## 提示词中心（prompts）

- 两条来源，一个页面汇总（「提示词」页按分组列出全部条目）：
  - **内置 · 可自定义**（5 条，覆盖持久化到 `.data/prompts/prompts.json`，可单条「恢复默认」或「全部恢复默认」）：
    - `agent.system` 主助手系统提示词（身份与总则）
    - `agent.tools` 工具调用规则（何时调工具、function calling 参数、Windows 命令转义、交互式命令、8 秒超时、副作用操作先征得同意、报错重试一次、纯闲聊不调工具）
    - `memory.inject` 相关记忆注入模板（变量 `{{memories}}` `{{user_text}}`；留空 = 本轮不注入也不确认命中）
    - `memory.extract_fact` 即时事实提取（变量 `{{user_text}}`，JSON 数组）
    - `memory.summarize` 对话总结（变量 `{{transcript}}`，JSON 数组）
  - **插件自带 · 只读**（由插件通过 `ctx.prompts.register()` 注册，仅汇总渲染，不提供修改；`set` 会被拒绝）：
    - `tool.shell_exec`（tools-shell 注册，同时就是发给模型的 tool description，展示的 = 生效的）
    - `memory.anchor`（vector-memory 注册；`%W^…^W%` 刻录协议的语法与插件正则绑定，由插件拥有；agent-loop 在有记忆服务时把它拼进 system）
    - `tts.voice_hint` / `tts.forced_voice` / `tts.spoken_phrase`（tts 注册；`<tts>…</tts>` 语法与插件正则绑定，只读；分别是语音能力与输出约束 / 概率闸门命中时强制本轮带语音 / 命中却没标签时补选一句口语）
- 服务与 IPC：`prompts` 服务提供 `list / get / render(key, vars) / set / reset / resetAll / register / view`；host 暴露 `promptsInvoke` 与 IPC `prompts:invoke`（只读 `list/get/render` 不推状态，写操作推一次 `ui:state`）；preload `prompts(method,args)`。
- 接线：agent-loop 每轮按 `agent.system + agent.tools +（记忆开启时）memory.anchor +（语音开启时）tts.voice_hint（闸门命中再加 tts.forced_voice）` 动态拼 system 消息（全空则不发 system）；vector-memory 的注入 / 提取 / 总结与 tts 的补选口语全部走 `prompts.render`（prompts 插件关闭时退回各自内置兜底常量，功能不中断）；tools-shell 注册只读 `tool.shell_exec` 并把它当工具说明。
- 依赖传播：卸载 tools-shell → `tool.shell_exec` 自动注销；卸载 vector-memory → `memory.anchor` 自动注销；卸载 tts → `tts.*` 三条自动注销；卸载 prompts → 5 条插件只读提示词全部撤回、视图置空，对话仍可走兜底；重挂 prompts 时各插件经 `ctx.inject(['prompts'])` 自动重新注册。
- 提示词页：按分组卡片，显示标题 / key / 来源徽标（内置·可自定义 / 插件自带·只读 / 已自定义）、说明、可用变量、等宽 textarea、保存 / 恢复默认 / 字数；顶部「共 N 条 / 已自定义 M / 插件只读 K / 全部恢复默认」。

## 语音合成（tts，本机常驻 Python 进程）

- 定位：本机 Python 常驻 worker 直接进程内调用 `genie_tts`（**不再用 HTTP 服务端转接**），也不内置别的本地模型；Node 插件通过 stdin/stdout 行式 JSON 协议驱动 worker。
- 结构与文件：
  - `plugins/tts/genie_worker.py`：Python 常驻 worker。启动先 `import onnxruntime` → `import genie_tts`（**不调用 load_character**），完成后发 `{"event":"ready"}`；之后从 stdin 读 `{id, cmd, ...}`（`ping / load / unload / tts / shutdown`），每行一个 JSON 响应；库内部 print 全部重定向到 stderr，stdout 只留协议 JSON。
  - `plugins/tts/genie.mjs`：引擎配置校验（`normalizeEngine` / `engineFingerprint`）、`GenieWorker`（spawn / ready / 按 id 配对请求 / 超时 / 崩溃处理 / 关闭）、`discoverPython`（先用设置里存的解释器，再 `py -0p` 列出的各版本，再 PATH 的 python/python3，逐个探测 `import onnxruntime, genie_tts`）。
  - `plugins/tts/index.mjs`：`tts` 服务（预热 / 启动TTS / 关闭TTS 状态机 / 合成 / 缓存 / 文件 / 提示词 / 对话接入）。
  - `scripts/fake-genie-worker.cjs`：Node 写的同协议假 worker，供 smoke / ui-smoke 验证（控制文件可配 load/unload/tts 延迟与失败注入，记录调用日志）。
- 分段加载 / 生命周期：
  1. **应用启动预热**：tts 插件加载后立刻 spawn Python → import onnxruntime → import genie_tts（不 load_character）。状态 `tts.python = { state: idle|starting|ready|error, interpreter, version, genieTts, onnxruntime, prewarmMs, error, genieDataDir }`；本机实测预热约 7.3s（Python 3.13.14 + genie_tts 2.0.2 + onnxruntime 1.22.1）。
  2. **「启动TTS」**（`startModel`）：只在点按钮时加载当前引擎模型 —— `load_character(character_name, onnx_model_dir, language)` + `set_reference_audio(character_name, audio_path, audio_text, language)`（worker 同一时间只保留一个角色，换模型先卸载旧角色）。状态 `tts.model = { state: unloaded|starting|loaded|stopping|error, engineId, engineName, loadMs, error, busy }`；本机实测 Yuki 加载（含 fp16→fp32 转换）约 31s。已加载同指纹配置再点是无操作；保存配置/切换引擎后需「关闭TTS」再「启动TTS」。
  3. **「关闭TTS」**（`stopModel`）：与启动相反 —— worker `unload` → `genie.stop()` + `genie.unload_character(character_name)` + `genie.clear_reference_audio_cache()` + `gc.collect()`（本机实测 Yuki 约 1.0s，日志 Character Yuki removed successfully）；model 回到 unloaded。
  4. **过渡期间忽略输入**：`starting` / `stopping` 时，再收到「启动TTS」或「关闭TTS」都**直接忽略**（立即返回当前视图，不排队、不打断正在进行的这一步）；渲染层按钮同时禁用，形成双保险。
  5. **未启动模型时**：`speak`（朗读按钮 / 试听 / 对话语音）明确报错「TTS 模型尚未启动：请先点启动TTS」；对话里的自动语音失败只记日志并降级纯文本；总闸关闭时 <tts> 标签仍被剥离不上屏。关闭失败或 Python 崩溃会把 model 置为 `error`，可再点「关闭TTS」复位后重新启动。
- 配置：`.data/tts/settings.json` = `{ enabled, voiceProb(0.3), autoPlay(false), playbackRate(1), activeEngine, engines[≤12], pythonExe, genieDataDir }`。
  - 每个引擎：`{ id, name, character, language, modelDir, refAudioPath, refAudioText }`（去掉了 HTTP 版的 url / 响应格式字段；旧存档里的 url/format 等会被自动丢弃并规整写回）。
  - `language` 只接受 **Chinese / English / Japanese**（本机 genie_tts 2.0.2 的 `normalize_language` 不再接受旧的 `Hybrid-Chinese-English`）；默认 Yuki 引擎用 `Chinese`。
  - 默认 `genieDataDir` = `D:\ai-companion-Y10\app\src-tauri\assets\plugins\genie-tts\assets\genie-data`（可用设置或 `Y30_GENIE_DATA_DIR` 覆盖）；模型 / 参考音频 / GenieData 都在本机，**不再需要先起任何服务或开 8000 端口**。
  - 测试 / 高级覆盖：`Y30_TTS_PYTHON` + `Y30_TTS_WORKER` 环境变量可让插件用任意可执行文件 + 同协议脚本代替真 Python（smoke/ui-smoke 用 Node 假 worker）。
- 合成与音频：worker `tts` 命令调 `genie.tts(..., play=False, split_sentence=False, save_path=<out>)` 写 WAV 到 `.data/tts/tmp/worker-out.wav`（本机实测首句约 8.1s → 32kHz/mono/16bit、3.12s、199KB），Node 侧用 `audio.mjs` 解析 WAV（采样率 / 声道 / 位深 / 时长）后落盘 `.data/tts/audio/tts_c_<sha1>.wav`（同文本 + 同引擎指纹命中缓存；`tts_<ts>_<rand>` 为非缓存形态）；超过 200 个自动裁最旧；`audioUrl` 提供 `data:audio/wav;base64` 给渲染层 `new Audio()` 播放。`audio.mjs` 仍保留多采样率 WAV / 裸 PCM / MP3 / OGG / FLAC 适配能力（本机 worker 产出 WAV，单测覆盖各格式分支）。
- 对话接线（agent-loop 软依赖）：与之前一致 —— 拼 `tts.voice_hint`（总闸开时）、`wantsVoice()` 概率闸门仅真实模型模式抽签命中加 `tts.forced_voice`、`stripMarkup()` 剥离 `<tts>…</tts>`、真实模型下 `pickSpokenPhrase()` 补选口语、`speak()` 合成后把 `reply.voice` 随回复落库；<tts> 语音气泡 / 朗读按钮 / 自动播放 / 播放语速等渲染层行为不变。
- 服务与 IPC：`tts` 服务方法 `view / updateSettings / upsertEngine / removeEngine / setActiveEngine / startModel / stopModel / speak / audioUrl / clearAudio`（去掉了 HTTP 版的 `testEngine`）+ 对内 `wantsVoice / voiceHint / forcedHint / stripMarkup / pickSpokenPhrase`；host 暴露 `ttsInvoke` 与 IPC `tts:invoke`，`uiState.tts` 推视图；tts 把 `onState` 回调接到 host 的 `onUiState`，预热/启动/关闭的状态变化实时推给渲染层。
- 语音页（精简版）：头部只留标题 + 三个状态徽标（Python / 模型 / 音频数）；「TTS 模型」卡 = 启动TTS / 关闭TTS + 当前引擎与加载状态 + 一行 Python 运行时信息；「开关与播放」= 启用语音 / 自动播放 / 语音概率 / 播放语速；「引擎配置」= 引擎下拉 + 新增 / 删除 + 表单（名称 / 角色名 / 语言 / 模型目录 / 参考音频 / 参考音频文本，去掉了只读 ID 框与占位提示）；「试听」= 输入框 + 合成并播放（未就绪时按钮禁用并用 title 提示原因）+ 一行已合成结果；「语音文件」= 数量 / 体积 + 清空。说明性长段落与底部 section-desc 已删除，模型/Python 报错只在出错时显示。
- 提示词：`tts.voice_hint` / `tts.forced_voice` / `tts.spoken_phrase` 仍由 tts 插件只读注册（语法与插件正则绑定）。

## 主题插件（theme）

职责就两条：**修改并持久化主题颜色**、**修改并持久化背景（先只支持图片）**。

- 提供 `appearance` 服务（宿主把它经 IPC 转发给「主题」页）：
  - `view()` → `{ mode, accent, light:{bg,card,text,textSecondary}, dark:{...}, background, backgroundUrl }`
  - `setMode(mode)` / `setAccent(hex)` / `setColor(mode, token, hex)` / `resetColors()`
  - `setBackground(absPath)`（校验图片后缀 → 复制进 `.data/theme/bg-<时间>.<ext>`）/ `clearBackground()`
- 可改的颜色：
  - `accent` 主题色（浅/深共用，作用于按钮 / 高亮 / 徽标 / 选中条）
  - 每种模式独立四项：`bg` 页面背景、`card` 卡片背景、`text` 正文文字、`textSecondary` 次要文字
  - 卡片/输入框/侧栏的透明度由插件按默认比例（0.78 / 0.72 / 0.96）生成 `rgba()`，所以设了背景图能透出来
  - 所有色值要求 `#rrggbb`，非法值直接抛错拒绝
- 持久化落点：`.data/theme/theme.json`（颜色 + 当前背景文件名）、`.data/theme/bg-*.png|jpg|webp|gif|bmp`；改色做 160ms 防抖写盘，卸载/关闭时强制 flush。重启后 `theme` 插件按存档恢复颜色与背景图。
- 背景图先只支持图片：`png / jpg / jpeg / webp / gif / bmp`，其它后缀直接拒绝。
- 依赖：`inject: ['theme']`。卸载 `theme` → `appearance` 置空、内联变量撤销、页面回到 CSS 默认；卸载 `ui-bridge` → `theme` 自动退回「等待依赖」，重挂后自动恢复。
- 主题页只编辑**当前模式**的配色（`浅色配色` / `深色配色` 标题跟随顶部徽标）：要改另一套就在侧边栏切深浅色后再改；已删除页内的浅色/深色编辑切换按钮。
- 不再注册任何全局徽标（原 `workspace.header` 的「主题 #rrggbb」已删除，`workspace.header` 槽位仍可用，当前无插件挂载）。

## 插件写 UI（ui 服务）

由 `ui-bridge` 提供，暴露给渲染层的统一状态是 `{ theme, slots, appearance }`。

```js
inject: ['ui'],
apply(ctx) {
  ctx.effect(() => ctx.ui.register('workspace.header', {
    id: 'my-plugin:badge', type: 'badge', text: '示例', tone: 'accent', order: 10,
  }))
  ctx.on('ui.action', (payload) => { /* 按钮 action 回传到这里 */ })
}
```

宿主暴露的页面目标：

| 目标 | 位置 | 现状 |
|---|---|---|
| `workspace.header` | 内容区顶部右对齐（跨页） | 可用，当前无插件挂载 |
| `sidebar.top` | 侧边栏品牌下方 | 可用，当前无插件挂载 |
| `chat.composer.actions` | 输入框与发送按钮之间 | 可用，当前无插件挂载（之前的演示按钮已删） |

节点类型：`badge`（`tone: accent / warn / on / off`）、`button`（`action` 经 `ui.action` 回传）、`text`。同一 `id` 重复注册 = 原地更新；disposer 调用即摘除。

## 写一个插件

```
plugins/<id>/package.json   { "name": "@y30/<id>", "version": "0.1.0", "description": "…" }
plugins/<id>/index.mjs      export default { name, inject: [...], apply(ctx, config) { ... } }
```

- 提供服务：`ctx.provide('svc', impl)`（卸载自动撤回）
- 副作用：`ctx.effect(() => () => cleanup())`
- 消费服务：`inject: ['svc']`，`apply` 里直接用 `ctx.svc`
- 事件：`ctx.on('topic', fn)` / `ctx.emit('topic', payload)`（发射即自动绑定 fiber 生命周期）
- host 侧给 `theme` 插件的 config：`{ dataDir, mode }`；给 `ui-bridge`：`{ onState }`

## 已知边界

- 真实 DeepSeek 链路未实测（本机无 Key）；无 Key 时是离线演示 mock。填上 Key 后请先在「API 设置」点一次「测试连接」再聊天。
- API Key 明文存在本机 `.data/llm.json`，没有系统凭据库加密。
- 背景只支持图片，不支持纯色/渐变/视频；未做图片裁剪。
- 边框、次要灰色（`--text-muted`）、状态色、阴影仍来自 `app.css` 静态 token，theme 插件暂不管。
- 插件还不能新增整页页面（只有宿主内建页 + 槽位节点）。
- 向量记忆：即时提取 / 周期总结只在真实模型模式生效（本机无 Key 未实测真实模型输出）；模型 95MB 在 `models/vmem/`（已 gitignore，需从安卓 assets 复制）。
- 语音：已用本机 Python 3.13.14 + genie_tts 2.0.2 实测整条进程内链路（预热 7.3s / Yuki 加载 31.2s / 首句合成 8.1s→32kHz·mono·16bit·3.12s / 关闭 1.03s），**不再需要 HTTP 服务端**；真实模型下的概率闸门「抽签→强制语音 / 补选口语」仍需 API Key 才能在真实 LLM 下验证（本机无 Key，只验证 mock 关闭路径与提示词注册）。
- 语音：当前 worker 只内置 genie_tts 驱动，多模型靠切换引擎配置并由 worker 一次只加载一个角色模型；`scripts/genie-local-server.py` 与旧的 HTTP 客户端方式已废弃（脚本仅留作手动调试）。
- 语音：合成失败 / 关闭失败 / 启动失败 / Python 崩溃等异常路径由假 worker 覆盖；真 Python 的异常路径未逐一造故障实测。
- 语音：清空音频依赖本机文件删除权限；若被安全软件/沙箱拦截，`clearAudio` 会返回 `failed` + 错误码，不会假装清空。
