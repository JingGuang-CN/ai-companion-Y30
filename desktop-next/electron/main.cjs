// electron/main.cjs —— 薄壳：窗口 + IPC 转发 + 启动 Cordis 运行时（CJS 入口最稳）。
// 壳里不认识任何插件名，不写业务逻辑。
const { app, BrowserWindow, dialog, ipcMain, shell } = require('electron')
const fs = require('node:fs')
const path = require('node:path')

const root = path.join(__dirname, '..')
if (process.env.Y30_SMOKE_DIR && process.env.Y30_SMOKE_PROFILE) {
  const profile = path.resolve(process.env.Y30_SMOKE_PROFILE)
  fs.mkdirSync(profile, { recursive: true })
  app.setPath('userData', profile)
}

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
  ipcMain.handle('theme:pick-background', async (_event, locale) => {
    const res = await dialog.showOpenDialog(win, {
      title: locale === 'en-US' ? 'Choose background image' : '选择背景图片',
      properties: ['openFile'],
      filters: [{ name: locale === 'en-US' ? 'Images' : '图片', extensions: ['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp'] }],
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

  const rendererIssues = []
  if (offscreen) win.webContents.on('console-message', (event) => {
    const severity = event.level
    const text = event.message
    if (severity === 'error' || severity === 3) {
      rendererIssues.push(String(text))
      console.error('[renderer]', text)
    }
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

  // 自检脚本独立于生产装配逻辑，失败必须向 CI 返回非零退出码。
  if (process.env.Y30_SMOKE_DIR) {
    try {
      await require('../scripts/ui-scenario.cjs').run(win, rendererIssues)
      await host.dispose()
      app.exit(0)
    } catch (err) {
      console.error('[ui-smoke]', err?.stack || err)
      try {
        const image = await win.webContents.capturePage()
        fs.writeFileSync(path.join(process.env.Y30_SMOKE_DIR, 'failure.png'), image.toPNG())
      } catch {}
      await host.dispose()
      app.exit(1)
    }
  }

}

app.whenReady().then(boot).catch((error) => { console.error('[shell]', error); app.exit(1) })

app.on('window-all-closed', () => {
  app.quit()
})

app.on('before-quit', () => {
  console.log('[shell] 应用退出')
  host?.dispose?.()
})
