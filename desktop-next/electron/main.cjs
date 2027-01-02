const { app, BrowserWindow, dialog, ipcMain, shell } = require('electron')
const fs = require('node:fs')
const path = require('node:path')

const root = path.join(__dirname, '..')
if (process.env.YORUPRISM_SMOKE_DIR && process.env.YORUPRISM_SMOKE_PROFILE) {
  const profile = path.resolve(process.env.YORUPRISM_SMOKE_PROFILE)
  fs.mkdirSync(profile, { recursive: true })
  app.setPath('userData', profile)
}

if (
  process.env.YORUPRISM_DISABLE_GPU === '1' ||
  process.env.YORUPRISM_SMOKE_DIR ||
  process.env.YORUPRISM_SMOKE_PNG
)
  app.disableHardwareAcceleration()
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required')

let mainWindow = null
let runtimeHost = null

function broadcast(channel, payload) {
  if (mainWindow && !mainWindow.isDestroyed()) mainWindow.webContents.send(channel, payload)
}

function resolveWindowBackground(dataDir) {
  let mode = 'light'
  try {
    mode =
      JSON.parse(fs.readFileSync(path.join(dataDir, 'ui-mode.json'), 'utf8')) === 'dark'
        ? 'dark'
        : 'light'
  } catch {}
  let background = mode === 'dark' ? '#202020' : '#f3f3f3'
  try {
    const theme = JSON.parse(fs.readFileSync(path.join(dataDir, 'theme', 'theme.json'), 'utf8'))
    const savedBackground = theme?.[mode]?.bg
    if (typeof savedBackground === 'string' && /^#[0-9a-fA-F]{6}$/.test(savedBackground))
      background = savedBackground
  } catch {}
  return background
}

async function boot() {
  const dataDir = process.env.YORUPRISM_DATA_DIR
    ? path.resolve(process.env.YORUPRISM_DATA_DIR)
    : path.join(root, '.data')
  const { createHost } = await import('../runtime/host.mjs')

  runtimeHost = await createHost({
    pluginsDir: path.join(root, 'plugins'),
    dataDir,
    onUiState: (state) => broadcast('ui:state', state),
    onEvent: (event) => broadcast('host:event', event),
  })

  ipcMain.handle('host:list', () => runtimeHost.status())
  ipcMain.handle('host:toggle', (_event, pluginId, enabled) =>
    runtimeHost.toggle(pluginId, enabled),
  )
  ipcMain.handle('chat:send', (_event, text) => runtimeHost.chatSend(text))
  ipcMain.handle('chat:history', () => runtimeHost.history())
  ipcMain.handle('ui:action', (_event, payload) => runtimeHost.uiAction(payload))
  ipcMain.handle('ui:mode', (_event, mode) => runtimeHost.setMode(mode))
  ipcMain.handle('appearance', (_event, method, args) => runtimeHost.appearanceInvoke(method, args))
  ipcMain.handle('theme:pick-background', async (_event, locale) => {
    const dialogResult = await dialog.showOpenDialog(mainWindow, {
      title: locale === 'en-US' ? 'Choose background image' : '选择背景图片',
      properties: ['openFile'],
      filters: [
        {
          name: locale === 'en-US' ? 'Images' : '图片',
          extensions: ['png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp'],
        },
      ],
    })
    return {
      canceled: dialogResult.canceled,
      path: dialogResult.canceled ? null : (dialogResult.filePaths[0] ?? null),
    }
  })
  ipcMain.handle('llm:update', (_event, patch) => runtimeHost.llmConfigure(patch))
  ipcMain.handle('llm:test', () => runtimeHost.llmTest())
  ipcMain.handle('memory:invoke', (_event, method, args) => runtimeHost.memoryInvoke(method, args))
  ipcMain.handle('prompts:invoke', (_event, method, args) =>
    runtimeHost.promptsInvoke(method, args),
  )
  ipcMain.handle('tts:invoke', (_event, method, args) => runtimeHost.ttsInvoke(method, args))
  ipcMain.handle('shell:open-external', (_event, url) => {
    const externalUrl = String(url || '')
    if (!/^https?:\/\//i.test(externalUrl)) throw new Error('只允许打开 http(s) 链接')
    shell.openExternal(externalUrl)
    return { ok: true }
  })

  const offscreen = !!(process.env.YORUPRISM_SMOKE_DIR || process.env.YORUPRISM_SMOKE_PNG)

  mainWindow = new BrowserWindow({
    width: 1120,
    height: 740,
    minWidth: 860,
    minHeight: 560,
    title: 'YoruPrism Desktop Next',
    show: !offscreen,
    autoHideMenuBar: true,
    backgroundColor: resolveWindowBackground(dataDir),
    webPreferences: {
      preload: path.join(__dirname, 'preload.cjs'),
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: false,
      offscreen,
    },
  })

  const rendererIssues = []
  if (offscreen)
    mainWindow.webContents.on('console-message', (event) => {
      const severity = event.level
      const text = event.message
      if (severity === 'error' || severity === 3) {
        rendererIssues.push(String(text))
        console.error('[renderer]', text)
      }
    })

  const screenshotPath = process.env.YORUPRISM_SMOKE_PNG
  const devServerUrl = process.env.VITE_DEV_SERVER_URL
  console.log('[shell] 窗口已创建 1120x740，加载 ' + (devServerUrl || 'dist/index.html'))
  if (devServerUrl) {
    await mainWindow.loadURL(devServerUrl)
  } else {
    await mainWindow.loadFile(path.join(root, 'dist', 'index.html'))
  }
  console.log('[shell] 界面已加载')

  if (screenshotPath) {
    await new Promise((resolve) => setTimeout(resolve, 2500))
    const image = await mainWindow.webContents.capturePage()
    fs.writeFileSync(screenshotPath, image.toPNG())
    console.log('[smoke] screenshot saved:', screenshotPath)
    app.quit()
  }

  if (process.env.YORUPRISM_SMOKE_DIR) {
    try {
      await require('../scripts/ui-scenario.cjs').run(mainWindow, rendererIssues)
      await runtimeHost.dispose()
      app.exit(0)
    } catch (error) {
      console.error('[ui-smoke]', error?.stack || error)
      try {
        const image = await mainWindow.webContents.capturePage()
        fs.writeFileSync(path.join(process.env.YORUPRISM_SMOKE_DIR, 'failure.png'), image.toPNG())
      } catch {}
      await runtimeHost.dispose()
      app.exit(1)
    }
  }
}

app
  .whenReady()
  .then(boot)
  .catch((error) => {
    console.error('[shell]', error)
    app.exit(1)
  })

app.on('window-all-closed', () => {
  app.quit()
})

app.on('before-quit', () => {
  console.log('[shell] 应用退出')
  runtimeHost?.dispose?.()
})
