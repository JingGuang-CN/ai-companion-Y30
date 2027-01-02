#!/usr/bin/env node
//
//
//
//

'use strict'

const fs = require('fs')
const path = require('path')
const readline = require('readline')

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
    if (entries.some((e) => e.text === text)) continue
    entries.push({ time: nowStamp(), text })
    added += 1
  }
  fs.writeFileSync(notesFile(dataDir), JSON.stringify(entries, null, 2), 'utf8')
  return { added, total: entries.length }
}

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
  process.stderr.write(`yoruprism-js-note-sample: stdio NDJSON-RPC ready (data-dir=${dataDir}, pid=${process.pid})\n`)
}

function selfTest() {
  const results = []
  const check = (name, cond, extra) => results.push({ name, pass: !!cond, extra })

  const blocks = extractDiary(
    '早上好。「日记：第一条」今天写完 JS 示例。「/日记」结束后再说。「日记」没有标题也可以。「/日记」'
  )
  check('note.extract 数量', blocks.length === 2)
  check('note.extract 标题', blocks[0].title === '第一条')
  check('note.extract 无标题', blocks[1].title === '')

  const tmp = fs.mkdtempSync(path.join(require('os').tmpdir(), 'yoruprism-js-'))
  storeWrite(tmp, 'a/b.txt', 'hello')
  check('store.write/read', storeRead(tmp, 'a/b.txt') === 'hello')
  check('store.list', storeList(tmp, '.').includes('a'))
  let escapeBlocked = false
  try { storeRead(tmp, '../evil.txt') } catch (e) { escapeBlocked = true }
  check('路径越界被拒', escapeBlocked)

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
