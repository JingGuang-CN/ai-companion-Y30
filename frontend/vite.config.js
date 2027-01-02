import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { fileURLToPath } from 'node:url'
import path from 'node:path'
import { spawn, spawnSync } from 'node:child_process'

const isTauriDev =
  process.env.TAURI_ENV_DEBUG === 'true' || process.argv.some((arg) => arg.includes('tauri'))

function yoruprismBridge() {
  const resolveHostBinary = () => {
    const configuredBinary = process.env.YORUPRISM_HOST_BIN
    if (configuredBinary) return configuredBinary
    const root = path.resolve(fileURLToPath(new URL('.', import.meta.url)))
    return path.join(root, '..', 'host', 'target', 'debug', 'yoruprism-host.exe')
  }

  const area = path.join(fileURLToPath(new URL('.', import.meta.url)), '..', '.yoruprism-data')

  let host = null // { child, pendingRequests: Map<requestId, { resolve, reject }>, binaryPath }
  let nextRequestId = 1

  const startHost = () => {
    const binaryPath = resolveHostBinary()
    const probeResult = spawnSync(binaryPath, ['--echo'], { input: 'quit\n' })
    if (probeResult.error || probeResult.status !== 0) {
      return {
        ok: false,
        reason: `无法启动 backend：${resolveHostBinary()}`,
        error: probeResult.error?.message,
      }
    }
    const child = spawn(binaryPath, [area], { stdio: ['pipe', 'pipe', 'pipe'] })
    let buffer = ''
    const pendingRequests = new Map()
    child.stdout.on('data', (chunk) => {
      buffer += chunk.toString()
      let newlineIndex
      while ((newlineIndex = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, newlineIndex).trim()
        buffer = buffer.slice(newlineIndex + 1)
        if (!line) continue
        let message
        try {
          message = JSON.parse(line)
        } catch {
          continue
        }
        const requestId = message?.request_id
        if (requestId != null && pendingRequests.has(requestId)) {
          const { resolve } = pendingRequests.get(requestId)
          pendingRequests.delete(requestId)
          resolve(message)
        }
        if (message?.shutdown === true) child.stdin.end()
      }
    })
    child.stderr.on('data', () => {})
    child.on('exit', () => {
      for (const [, pending] of pendingRequests) pending.reject(new Error('backend 退出'))
      pendingRequests.clear()
    })
    host = { child, pendingRequests, binaryPath }
    return { ok: true }
  }

  const callHostRpc = (method, params = {}) =>
    new Promise((resolve, reject) => {
      if (!host?.child || host.child.exitCode !== null) {
        const startResult = startHost()
        if (!startResult.ok) return reject(new Error(startResult.reason))
      }
      const requestId = nextRequestId++
      host.pendingRequests.set(requestId, { resolve, reject })
      const line = JSON.stringify({ request_id: requestId, method, params }) + '\n'
      host.child.stdin.write(line)
    })

  const killHost = () => {
    if (!host?.child) return
    try {
      if (host.child.exitCode === null) host.child.stdin.end()
      host.child.kill()
    } catch {}
    host = null
  }

  return {
    name: 'yoruprism-bridge',
    configureServer(server) {
      if (!isTauriDev) {
        const initialStart = startHost()
        if (!initialStart.ok) {
          server.config.logger.error(`[yoruprism-bridge] ${initialStart.reason}`)
        } else {
          server.config.logger.info(`[yoruprism-bridge] backend 就绪：${host.binaryPath}`)
        }
      } else {
        server.config.logger.info(`[yoruprism-bridge] Tauri dev 模式，backend 由 shell 管理`)
      }
      server.middlewares.use('/rpc', (request, response) => {
        if (request.method !== 'POST') {
          response.statusCode = 405
          response.end(JSON.stringify({ error: 'method not allowed' }))
          return
        }
        let body = ''
        request.on('data', (chunk) => (body += chunk))
        request.on('end', async () => {
          try {
            const { method, params } = JSON.parse(body || '{}')
            const result = await callHostRpc(method, params || {})
            response.setHeader('Content-Type', 'application/json')
            response.end(JSON.stringify(result))
          } catch (error) {
            response.statusCode = 500
            response.end(JSON.stringify({ error: String(error?.message || error) }))
          }
        })
      })
      server.middlewares.use('/bridge/status', (request, response) => {
        const ready = !!(host?.child && host.child.exitCode === null)
        response.setHeader('Content-Type', 'application/json')
        response.end(JSON.stringify({ ready, bin: host?.binaryPath || null }))
      })
      server.httpServer?.on('close', killHost)
    },
    buildEnd() {
      killHost()
    },
  }
}

export default defineConfig({
  plugins: [react(), yoruprismBridge()],
  base: './',
  server: { port: 5173, strictPort: true },
  define: {
    __BUILD_TIMESTAMP__: JSON.stringify(new Date().toISOString().replace('T', ' ').slice(0, 19)),
  },
  optimizeDeps: {
    exclude: ['@babel/standalone'],
    entries: ['index.html'],
  },
})
