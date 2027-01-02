const { contextBridge, ipcRenderer } = require('electron')

contextBridge.exposeInMainWorld('yoruprism', {
  list: () => ipcRenderer.invoke('host:list'),
  toggle: (id, enabled) => ipcRenderer.invoke('host:toggle', id, enabled),
  send: (text) => ipcRenderer.invoke('chat:send', text),
  history: () => ipcRenderer.invoke('chat:history'),
  uiAction: (payload) => ipcRenderer.invoke('ui:action', payload),
  setMode: (mode) => ipcRenderer.invoke('ui:mode', mode),
  appearance: (method, args) => ipcRenderer.invoke('appearance', method, args),
  pickBackground: (locale) => ipcRenderer.invoke('theme:pick-background', locale),
  llmUpdate: (patch) => ipcRenderer.invoke('llm:update', patch),
  llmTest: () => ipcRenderer.invoke('llm:test'),
  openExternal: (url) => ipcRenderer.invoke('shell:open-external', url),
  memory: (method, args) => ipcRenderer.invoke('memory:invoke', method, args),
  prompts: (method, args) => ipcRenderer.invoke('prompts:invoke', method, args),
  tts: (method, args) => ipcRenderer.invoke('tts:invoke', method, args),
  onUiState: (callback) => {
    const listener = (_event, state) => callback(state)
    ipcRenderer.on('ui:state', listener)
    return () => ipcRenderer.removeListener('ui:state', listener)
  },
  onEvent: (callback) => {
    const listener = (_event, event) => callback(event)
    ipcRenderer.on('host:event', listener)
    return () => ipcRenderer.removeListener('host:event', listener)
  },
})
