// electron/main.cjs —— 薄壳：窗口 + IPC 转发 + 启动 Cordis 运行时（CJS 入口最稳）。
// 壳里不认识任何插件名，不写业务逻辑。
const { app, BrowserWindow, dialog, ipcMain, shell } = require('electron')
const fs = require('node:fs')
const path = require('node:path')

const root = path.join(__dirname, '..')

// 本机（远程/沙箱会话）GPU 进程不可用时也能跑；有独显的普通机器上软件渲染同样够用
app.disableHardwareAcceleration()
// 语音自动播放：渲染层在收到回复后直接 new Audio().play()，不依赖用户手势
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required')

let win = null
let host = null

function broadcast(channel, payload) {
  if (win && !win.isDestroyed()) win.webContents.send(channel, payload)
}

// 开窗底色跟持久化的模式 / 主题背景色对齐，避免深色模式开窗闪一下浅灰
function resolveWindowBg(dataDir) {
  let mode = 'light'
  try {
    mode = JSON.parse(fs.readFileSync(path.join(dataDir, 'ui-mode.json'), 'utf8')) === 'dark' ? 'dark' : 'light'
  } catch {}
  let bg = mode === 'dark' ? '#202020' : '#f3f3f3'
  try {
    const theme = JSON.parse(fs.readFileSync(path.join(dataDir, 'theme', 'theme.json'), 'utf8'))
    const saved = theme?.[mode]?.bg
    if (typeof saved === 'string' && /^#[0-9a-fA-F]{6}$/.test(saved)) bg = saved
  } catch {}
  return bg
}

async function boot() {
  const dataDir = process.env.Y30_DATA_DIR ? path.resolve(process.env.Y30_DATA_DIR) : path.join(root, '.data')
  const { createHost } = await import('../runtime/host.mjs')

  host = await createHost({
    pluginsDir: path.join(root, 'plugins'),
    dataDir,
    onUiState: (state) => broadcast('ui:state', state),
    onEvent: (evt) => broadcast('host:event', evt),
  })

  ipcMain.handle('host:list', () => host.status())
  ipcMain.handle('host:toggle', (_e, id, enabled) => host.toggle(id, enabled))
  ipcMain.handle('chat:send', (_e, text) => host.chatSend(text))
  ipcMain.handle('chat:history', () => host.history())
  ipcMain.handle('ui:action', (_e, payload) => host.uiAction(payload))
  ipcMain.handle('ui:mode', (_e, mode) => host.setMode(mode))
  ipcMain.handle('appearance', (_e, method, args) => host.appearanceInvoke(method, args))
  ipcMain.handle('theme:pick-background', async () => {
    const res = await dialog.showOpenDialog(win, {
      title: '选择背景图片',
      properties: ['openFile'],
      filters: [{ name: '图片', extensions: ['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp'] }],
    })
    return { canceled: res.canceled, path: res.canceled ? null : res.filePaths[0] ?? null }
  })
  ipcMain.handle('llm:update', (_e, patch) => host.llmConfigure(patch))
  ipcMain.handle('llm:test', () => host.llmTest())
  ipcMain.handle('memory:invoke', (_e, method, args) => host.memoryInvoke(method, args))
  ipcMain.handle('prompts:invoke', (_e, method, args) => host.promptsInvoke(method, args))
  ipcMain.handle('tts:invoke', (_e, method, args) => host.ttsInvoke(method, args))
  ipcMain.handle('shell:open-external', (_e, url) => {
    const u = String(url || '')
    if (!/^https?:\/\//i.test(u)) throw new Error('只允许打开 http(s) 链接')
    shell.openExternal(u)
    return { ok: true }
  })

  // 自检模式下用离屏渲染：窗口不弹出，capturePage 也能稳定拿到最新帧
  const offscreen = !!(process.env.Y30_SMOKE_DIR || process.env.Y30_SMOKE_PNG)

  win = new BrowserWindow({
    width: 1120,
    height: 740,
    minWidth: 860,
    minHeight: 560,
    title: 'Y30 Desktop Next',
    show: !offscreen,
    autoHideMenuBar: true,
    backgroundColor: resolveWindowBg(dataDir),
    webPreferences: {
      preload: path.join(__dirname, 'preload.cjs'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
      offscreen,
    },
  })

  // 截图自检模式：Y30_SMOKE_PNG=<路径> 时等界面稳定后截一张图再退出
  const shot = process.env.Y30_SMOKE_PNG
  const devUrl = process.env.VITE_DEV_SERVER_URL
  console.log('[shell] 窗口已创建 1120x740，加载 ' + (devUrl || 'dist/index.html'))
  if (devUrl) {
    await win.loadURL(devUrl)
  } else {
    await win.loadFile(path.join(root, 'dist', 'index.html'))
  }
  console.log('[shell] 界面已加载')

  if (shot) {
    await new Promise((r) => setTimeout(r, 2500))
    const image = await win.webContents.capturePage()
    fs.writeFileSync(shot, image.toPNG())
    console.log('[smoke] screenshot saved:', shot)
    app.quit()
  }

  // 场景自检：Y30_SMOKE_DIR=<目录> 时自动走完整交互流程并逐步截图
  const smokeDir = process.env.Y30_SMOKE_DIR
  if (smokeDir) {
    const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
    const js = (code) => win.webContents.executeJavaScript(code)
    const snap = async (name) => {
      for (let i = 0; i < 5; i++) {
        try {
          const image = await win.webContents.capturePage()
          fs.writeFileSync(path.join(smokeDir, name), image.toPNG())
          console.log('[smoke] ' + name)
          return
        } catch (err) {
          console.log('[smoke] capture retry ' + i + ': ' + err.message)
          await sleep(500)
        }
      }
    }
    try {
      await sleep(1400)
      await snap('shot-1-chat-empty.png')

      // 打开侧边栏（抽屉）
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(450)
      await snap('shot-2-sidebar.png')

      // 关掉侧边栏，发一条会调工具的消息
      await js(`document.querySelector('.sidebar-backdrop').click()`)
      await sleep(400)
      await js(`(() => {
        const input = document.querySelector('.composer input')
        const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
        setter.call(input, '帮我执行 node --version')
        input.dispatchEvent(new Event('input', { bubbles: true }))
      })()`)
      await sleep(200)
      await js(`document.querySelector('.composer button[type="submit"]').click()`)
      await sleep(2400)
      await snap('shot-3-chat-tool.png')

      // 再发一条触发 markdown 演示回复
      await js(`(() => {
        const input = document.querySelector('.composer input')
        const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
        setter.call(input, '来段 markdown 排版演示')
        input.dispatchEvent(new Event('input', { bubbles: true }))
      })()`)
      await sleep(200)
      await js(`document.querySelector('.composer button[type="submit"]').click()`)
      await sleep(1500)
      await snap('shot-4-markdown.png')

      // 进主题页
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(350)
      await js(`document.querySelector('[data-nav="theme"]').click()`)
      await sleep(550)
      await snap('shot-5-theme-page.png')

      // 通过 IPC 改主题色 / 浅色页面背景 / 设置背景图（走真实 appearance 通路，dialog 不弹）
      const bgPath = process.env.Y30_SMOKE_BG || ''
      const ops = await js(`(async () => {
        await window.y30.appearance('setAccent', ['#e11d48'])
        await window.y30.appearance('setColor', ['light', 'bg', '#fff7ed'])
        await window.y30.appearance('setBackground', [${JSON.stringify(bgPath)}])
        return JSON.stringify((await window.y30.list()).appearance)
      })()`)
      console.log('[smoke] theme ops:', ops.slice(0, 200))
      await sleep(700)
      await snap('shot-6-theme-custom.png')

      // 回对话页看背景图 + 新主色
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(300)
      await js(`document.querySelector('[data-nav="chat"]').click()`)
      await sleep(600)
      await snap('shot-7-chat-with-bg.png')

      // 记忆页：空态 → 写入三条 + 检索（真实本地 bge-small-zh 嵌入）
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(300)
      await js(`document.querySelector('[data-nav="memory"]').click()`)
      await sleep(500)
      await snap('shot-8-memory-empty.png')
      const memInfo = await js(`(async () => {
        await window.y30.memory('write', [{ content: '用户有低血压，常居上海', type: 0, importance: 0.85 }])
        await window.y30.memory('write', [{ content: '用户喜欢喝美式咖啡', type: 1, importance: 0.7 }])
        await window.y30.memory('write', [{ content: '用户最近在练音游 Phigros', type: 2, importance: 0.45 }])
        const r = await window.y30.memory('search', ['我是不是低血压', 5])
        const listed = await window.y30.list()
        return JSON.stringify({ hits: (r.result || []).map((h) => ({ c: h.content, sim: Number(h.sim.toFixed(3)) })), stats: listed.memory?.stats, ready: listed.memory?.ready })
      })()`)
      console.log('[smoke] memory:', memInfo)
      await sleep(700)
      await js(`(() => {
        const input = document.querySelector('.memory-search input')
        if (!input) return
        const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
        setter.call(input, '我是不是低血压')
        input.dispatchEvent(new Event('input', { bubbles: true }))
      })()`)
      await sleep(200)
      await js(`document.querySelector('.memory-search button')?.click()`)
      await sleep(800)
      await snap('shot-9-memory.png')

      // 语音：应用启动已用假 Python worker 完成预热（ready）；这里点「启动TTS」加载模型，再让 mock 回复带 <tts> 触发语音气泡
      const ttsStart = await js(`(async () => {
        const r = await window.y30.tts('startModel', [])
        return JSON.stringify({
          model: r.result?.model,
          python: r.result?.python ? { state: r.result.python.state, version: r.result.python.version, genieTts: r.result.python.genieTts } : null,
        })
      })()`)
      console.log('[smoke] tts start:', ttsStart)
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(300)
      await js(`document.querySelector('[data-nav="chat"]').click()`)
      await sleep(500)
      await js(`(() => {
        const input = document.querySelector('.composer input')
        const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
        setter.call(input, '说句语音')
        input.dispatchEvent(new Event('input', { bubbles: true }))
      })()`)
      await sleep(200)
      await js(`document.querySelector('.composer button[type="submit"]').click()`)
      await sleep(2300)
      const voiceInfo = await js(`(() => {
        const bubbles = [...document.querySelectorAll('[data-voice-bubble]')]
        const b = bubbles[bubbles.length - 1]
        return JSON.stringify({
          bubbles: bubbles.length,
          audio: b?.getAttribute('data-audio') || null,
          dur: b?.querySelector('.voice-dur')?.textContent || null,
          meta: b?.querySelector('.voice-meta')?.innerText?.replace(/\\n/g, ' ') || null,
          spoken: b?.querySelector('.voice-text')?.textContent || null,
          readBtns: document.querySelectorAll('[data-read-btn]').length,
        })
      })()`)
      console.log('[smoke] voice bubble:', voiceInfo)
      await sleep(400)
      await snap('shot-10-chat-voice.png')

      // 语音页：引擎配置 + 开关与概率/语速 + 试听
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(300)
      await js(`document.querySelector('[data-nav="voice"]').click()`)
      await sleep(600)
      await snap('shot-11-voice-page.png')

      // 试听：改输入框 + 点真实按钮 → 合成并播放
      await js(`(() => {
        const input = document.querySelector('[data-tts="preview-input"]')
        const setter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set
        setter.call(input, '你好，这是语音试听。')
        input.dispatchEvent(new Event('input', { bubbles: true }))
      })()`)
      await sleep(200)
      await js(`document.querySelector('[data-tts="preview-btn"]').click()`)
      await sleep(1500)
      const previewInfo = await js(`JSON.stringify({
        notes: [...document.querySelectorAll('.page .color-note')].map((n) => n.textContent).filter((t) => t.includes('已合成')).slice(0, 1),
        stats: [...document.querySelectorAll('.page .badge')].map((b) => b.textContent).filter((t) => /音频/.test(t)).slice(0, 1),
      })`)
      console.log('[smoke] voice preview:', previewInfo)
      await js(`document.querySelector('[data-tts="preview-input"]')?.closest('.card')?.scrollIntoView({ block: 'center' })`)
      await sleep(400)
      await snap('shot-12-voice-preview.png')

      // 提示词页：默认汇总 → 自定义 agent.system 覆盖 → 截图 → 恢复默认
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(300)
      await js(`document.querySelector('[data-nav="prompts"]').click()`)
      await sleep(500)
      await snap('shot-13-prompts-default.png')
      const prInfo = await js(`(async () => {
        await window.y30.prompts('set', ['agent.system', '你是 Y30 的测试助手（用户自定义）。回答保持简洁、用 Markdown；不确定就直说不知道，不编造。'])
        await new Promise((r) => setTimeout(r, 350))
        const listed = await window.y30.list()
        const list = (await window.y30.prompts('list', [])).result
        const sys = list.find((p) => p.key === 'agent.system')
        return JSON.stringify({ view: listed.prompts, customized: sys?.customized, text: sys?.text?.slice(0, 28) })
      })()`)
      console.log('[smoke] prompts:', prInfo)
      await sleep(650)
      await snap('shot-14-prompts-custom.png')
      await js(`window.y30.prompts('reset', ['agent.system'])`)
      await sleep(350)

      // API 设置页：默认离线演示态 → 填演示 key 后切到在线态（不点测试，避免真的发网络请求）
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(300)
      await js(`document.querySelector('[data-nav="api"]').click()`)
      await sleep(500)
      await snap('shot-15-api-default.png')
      const saved = await js(`(async () => {
        const r = await window.y30.llmUpdate({ apiKey: 'sk-demo-1234567890abcdef', model: 'deepseek-chat', baseUrl: 'https://api.deepseek.com' })
        return JSON.stringify(r.view)
      })()`)
      console.log('[smoke] llm saved:', saved)
      await sleep(600)
      await snap('shot-16-api-saved.png')

      // 插件管理页：关掉 tools-shell 看依赖传播
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(300)
      await js(`document.querySelector('[data-nav="plugins"]').click()`)
      await sleep(550)
      await snap('shot-17-plugins.png')
      await js(`document.querySelector('input[data-plugin="tools-shell"]').click()`)
      await sleep(1200)
      await snap('shot-18-dep-waiting.png')

      // 深色模式（主题插件按 dark 调色板整体换色）
      await js(`document.querySelector('.sidebar-float-toggle').click()`)
      await sleep(350)
      await js(`document.querySelector('[data-action="theme"]').click()`)
      await sleep(350)
      await js(`document.querySelector('.sidebar-backdrop').click()`)
      await sleep(500)
      await snap('shot-19-dark.png')

      const info = await js(`(async () => {
        const listed = await window.y30.list()
        return JSON.stringify({
          mode: listed.mode,
          running: listed.plugins.filter((p) => p.state === 2).length,
          total: listed.plugins.length,
          waiting: listed.plugins.filter((p) => p.state === 0).map((p) => p.id),
          accent: listed.theme['--accent'] || null,
          bg: listed.theme['--bg'] || null,
          appearanceAccent: listed.appearance?.accent || null,
          hasBg: !!listed.appearance?.backgroundUrl,
          llmMode: listed.llm?.mode || null,
          llmModel: listed.llm?.model || null,
          llmKeyHint: listed.llm?.keyHint || null,
          slots: Object.keys(listed.slots),
          memory: listed.memory?.stats || null,
          prompts: listed.prompts || null,
          tts: listed.tts
            ? {
                enabled: listed.tts.enabled,
                voiceProb: listed.tts.voiceProb,
                autoPlay: listed.tts.autoPlay,
                playbackRate: listed.tts.playbackRate,
                activeEngine: listed.tts.activeEngine,
                engines: listed.tts.engines.map((e) => e.id),
                python: { state: listed.tts.python?.state, version: listed.tts.python?.version, genieTts: listed.tts.python?.genieTts },
                model: { state: listed.tts.model?.state, engineId: listed.tts.model?.engineId, loadMs: listed.tts.model?.loadMs },
                stats: listed.tts.stats,
              }
            : null,
        })
      })()`)
      console.log('[smoke] final:', info)
    } catch (err) {
      console.log('[smoke] scenario failure:', err?.stack || err)
    }
    app.exit(0)
  }
}

app.whenReady().then(boot)

app.on('window-all-closed', () => {
  app.quit()
})

app.on('before-quit', () => {
  console.log('[shell] 应用退出')
  host?.dispose?.()
})
