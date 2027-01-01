#!/usr/bin/env node
// Y30 插件示例 · JS sidecar（与 ext/image-renderer 的 Rust sidecar 对照）
//
// 职责：演示「JS 插件」在 Y30 里的标准形态——一个用 host 自动探测到的
// node 运行时启动的独立子进程，通过 stdio NDJSON-RPC 与宿主通信：
//   宿主 → 插件：stdin 每行一个 JSON-RPC 请求 { id, method, params }
//   插件 → 宿主：stdout 每行一个 JSON-RPC 响应 { id, result | error }
//
// 提供的服务（均移植自 Y10 插件的领域逻辑，无第三方依赖）：
//   system.ping         健康检查
//   note.extract        content 里解析「日记[:标题]」...「/日记」标记 → blocks
//   note.append         extract + 追加到 <data-dir>/notes.json（深度相等去重）
//   note.list           读取 notes.json
//   store.read/write/list   通用文件服务，路径被限制在 <data-dir> 内（防 ../ 逃逸）
//
// 用法：
//   node plugin.js --data-dir <绝对路径> [--port N]    常驻服务（stdio 循环）
//   node plugin.js --self-test                          自检（不发消息，测完退出）
//
// 说明：Y10 的 render 插件整层做 DOM/CSS，sidecar 没有 DOM，故 UI 不再移植，
// 走宿主 manifest 的 ui.entries 声明。这里只保留可复用的「数据 + 逻辑」。

'use strict'

const fs = require('fs')
const path = require('path')
const readline = require('readline')

// ── 参数解析 ────────────────────────────────────────────────────────────────
// 与 image-renderer（Rust）对齐：--data-dir <dir>、--port <n>、--self-test
function parseArgs(argv) {
  const opt = { dataDir: null, port: null, selfTest: false }
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i]
    if (a === '--data-dir' && i + 1 < argv.length) { opt.dataDir = argv[++i] }
    else if (a === '--port' && i + 1 < argv.length) { opt.port = argv[++i] }
    else if (a === '--self-test') { opt.selfTest = true }
  }
  return opt
}

// ── 日记标记解析（移植自 Y10 diary-core 的 DIARY_RE） ─────────────────────
const DIARY_RE = /「日记(?:[:：]\s*([^」\n]+))?」([\s\S]*?)「\/日记」/g

function extractDiary(content) {
  if (typeof content !== 'string' || !content.includes('「日记')) return []
  const blocks = []
  DIARY_RE.lastIndex = 0
  let m
  while ((m = DIARY_RE.exec(content)) !== null) {
    const title = (m[1] || '').trim()
    const body = (m[2] || '').trim()
    if (!body) continue
    blocks.push({ title, body })
  }
  return blocks
}

// ── store：通用文件服务（路径限制在 data-dir 内） ─────────────────────────
function safeResolve(dataDir, rel) {
  if (typeof rel !== 'string' || !rel) {
    throw new Error('path 不能为空')
  }
  const base = path.resolve(dataDir)
  const target = path.resolve(base, rel)
  if (target !== base && !target.startsWith(base + path.sep)) {
    throw new Error(`路径越界被拒绝: ${rel}（仅允许访问数据目录内）`)
  }
  return target
}

function storeRead(dataDir, rel) {
  const target = safeResolve(dataDir, rel)
  try {
    return fs.readFileSync(target, 'utf8')
  } catch (e) {
    if (e.code === 'ENOENT') return ''
    throw e
  }
}

function storeWrite(dataDir, rel, content) {
  const target = safeResolve(dataDir, rel)
  fs.mkdirSync(path.dirname(target), { recursive: true })
  fs.writeFileSync(target, String(content), 'utf8')
  return { ok: true, bytes: Buffer.byteLength(String(content), 'utf8') }
}

function storeList(dataDir, rel) {
  const target = safeResolve(dataDir, rel)
  try {
    return fs.readdirSync(target).sort()
  } catch (e) {
    if (e.code === 'ENOENT') return []
    throw e
  }
}

// ── note 领域逻辑（移植自 Y10 diary-core） ────────────────────────────────
function notesFile(dataDir) { return path.join(dataDir, 'notes.json') }

function loadNotes(dataDir) {
  const raw = storeRead(dataDir, 'notes.json')
  if (!raw.trim()) return []
  try {
    const arr = JSON.parse(raw)
    return Array.isArray(arr) ? arr : []
  } catch (_) { return [] }
}

function nowStamp() {
  const d = new Date()
  const pad = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ` +
         `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

function appendNote(dataDir, blocks) {
  const entries = loadNotes(dataDir)
  let added = 0
  for (const b of blocks) {
    const body = (b.body || '').trim()
    const title = (b.title || '').trim()
    if (!body) continue
    const text = title ? `${title}\n${body}` : body
    if (entries.some((e) => e.text === text)) continue // 深度相等去重
    entries.push({ time: nowStamp(), text })
    added += 1
  }
  fs.writeFileSync(notesFile(dataDir), JSON.stringify(entries, null, 2), 'utf8')
  return { added, total: entries.length }
}

// ── RPC 分发 ────────────────────────────────────────────────────────────────
function dispatch(dataDir, id, method, params) {
  const p = params && typeof params === 'object' ? params : {}
  switch (method) {
    case 'system.ping':
      return { pong: true, service: 'js-note-sample', time: nowStamp() }

    case 'note.extract':
      return { blocks: extractDiary(p.content || '') }

    case 'note.append':
      return appendNote(dataDir, extractDiary(p.content || ''))

    case 'note.list':
      return { entries: loadNotes(dataDir) }

    case 'store.read':
      return { content: storeRead(dataDir, p.path) }

    case 'store.write':
      return storeWrite(dataDir, p.path, p.content)

    case 'store.list':
      return { files: storeList(dataDir, p.path || '.') }

    default:
      throw Object.assign(new Error(`未知方法: ${method}（本示例仅提供 system.ping / note.* / store.*）`), { code: -32601 })
  }
}

function replyOk(id, result) {
  process.stdout.write(JSON.stringify({ id, result }) + '\n')
}

function replyErr(id, code, message) {
  process.stdout.write(JSON.stringify({ id, error: { code, message } }) + '\n')
}

// ── 常驻服务：stdio NDJSON-RPC 循环 ───────────────────────────────────────
function serve(dataDir) {
  fs.mkdirSync(dataDir, { recursive: true })
  const rl = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
  rl.on('line', (line) => {
    const raw = line.trim()
    if (!raw) return
    let msg
    try {
      msg = JSON.parse(raw)
    } catch (e) {
      replyErr(null, -32700, `请求不是合法 JSON: ${e.message}`)
      return
    }
    const id = Object.prototype.hasOwnProperty.call(msg, 'id') ? msg.id : null
    const method = typeof msg.method === 'string' ? msg.method : ''
    if (!method) {
      replyErr(id, -32600, '请求缺少 method')
      return
    }
    try {
      replyOk(id, dispatch(dataDir, id, method, msg.params))
    } catch (e) {
      replyErr(id, e.code || -32603, e.message)
    }
  })
  rl.on('close', () => process.exit(0))
  process.stderr.write(`y30-js-note-sample: stdio NDJSON-RPC ready (data-dir=${dataDir}, pid=${process.pid})\n`)
}

// ── 自检：不发消息，直接验证核心逻辑 ─────────────────────────────────────
function selfTest() {
  const results = []
  const check = (name, cond, extra) => results.push({ name, pass: !!cond, extra })

  // 1. 日记标记解析（移植正确性）
  const blocks = extractDiary(
    '早上好。「日记：第一条」今天写完 JS 示例。「/日记」结束后再说。「日记」没有标题也可以。「/日记」'
  )
  check('note.extract 数量', blocks.length === 2)
  check('note.extract 标题', blocks[0].title === '第一条')
  check('note.extract 无标题', blocks[1].title === '')

  // 2. store 读写 + 路径防护
  const tmp = fs.mkdtempSync(path.join(require('os').tmpdir(), 'y30-js-'))
  storeWrite(tmp, 'a/b.txt', 'hello')
  check('store.write/read', storeRead(tmp, 'a/b.txt') === 'hello')
  check('store.list', storeList(tmp, '.').includes('a'))
  let escapeBlocked = false
  try { storeRead(tmp, '../evil.txt') } catch (e) { escapeBlocked = true }
  check('路径越界被拒', escapeBlocked)

  // 3. note.append 去重 + 落盘
  const first = appendNote(tmp, [{ title: 'T', body: 'B' }])
  const second = appendNote(tmp, [{ title: 'T', body: 'B' }])
  check('append 首次写入', first.added === 1 && first.total === 1)
  check('append 去重生效', second.added === 0 && second.total === 1)

  fs.rmSync(tmp, { recursive: true, force: true })

  let failed = 0
  for (const r of results) {
    if (!r.pass) { failed += 1; console.error(`[FAIL] ${r.name}${r.extra ? ' → ' + r.extra : ''}`) }
    else console.log(`[PASS] ${r.name}`)
  }
  console.log(failed === 0 ? `自检通过（${results.length}/${results.length}）` : `自检失败（${failed} 项）`)
  process.exit(failed === 0 ? 0 : 1)
}

// ── 入口 ────────────────────────────────────────────────────────────────────
const opt = parseArgs(process.argv.slice(2))
if (opt.selfTest) {
  selfTest()
} else {
  const dataDir = opt.dataDir
  if (!dataDir) {
    process.stderr.write('缺少 --data-dir <绝对路径>，拒绝启动（防止写入任意目录）\n')
    process.exit(2)
  }
  serve(dataDir)
}