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
  const options = { dataDir: null, port: null, selfTest: false }
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i]
    if (arg === '--data-dir' && i + 1 < argv.length) { options.dataDir = argv[++i] }
    else if (arg === '--port' && i + 1 < argv.length) { options.port = argv[++i] }
    else if (arg === '--self-test') { options.selfTest = true }
  }
  return options
}

const DIARY_RE = /「日记(?:[:：]\s*([^」\n]+))?」([\s\S]*?)「\/日记」/g

function extractDiary(content) {
  if (typeof content !== 'string' || !content.includes('「日记')) return []
  const blocks = []
  DIARY_RE.lastIndex = 0
  let match
  while ((match = DIARY_RE.exec(content)) !== null) {
    const title = (match[1] || '').trim()
    const body = (match[2] || '').trim()
    if (!body) continue
    blocks.push({ title, body })
  }
  return blocks
}

function safeResolve(dataDir, relative) {
  if (typeof relative !== 'string' || !relative) {
    throw new Error('path 不能为空')
  }
  const base = path.resolve(dataDir)
  const target = path.resolve(base, relative)
  if (target !== base && !target.startsWith(base + path.sep)) {
    throw new Error(`路径越界被拒绝: ${relative}（仅允许访问数据目录内）`)
  }
  return target
}

function storeRead(dataDir, relative) {
  const target = safeResolve(dataDir, relative)
  try {
    return fs.readFileSync(target, 'utf8')
  } catch (error) {
    if (error.code === 'ENOENT') return ''
    throw error
  }
}

function storeWrite(dataDir, relative, content) {
  const target = safeResolve(dataDir, relative)
  fs.mkdirSync(path.dirname(target), { recursive: true })
  fs.writeFileSync(target, String(content), 'utf8')
  return { ok: true, bytes: Buffer.byteLength(String(content), 'utf8') }
}

function storeList(dataDir, relative) {
  const target = safeResolve(dataDir, relative)
  try {
    return fs.readdirSync(target).sort()
  } catch (error) {
    if (error.code === 'ENOENT') return []
    throw error
  }
}

function notesFile(dataDir) { return path.join(dataDir, 'notes.json') }

function loadNotes(dataDir) {
  const rawText = storeRead(dataDir, 'notes.json')
  if (!rawText.trim()) return []
  try {
    const parsed = JSON.parse(rawText)
    return Array.isArray(parsed) ? parsed : []
  } catch (_) { return [] }
}

function nowStamp() {
  const now = new Date()
  const pad = (value) => String(value).padStart(2, '0')
  return `${now.getFullYear()}-${pad(now.getMonth() + 1)}-${pad(now.getDate())} ` +
         `${pad(now.getHours())}:${pad(now.getMinutes())}:${pad(now.getSeconds())}`
}

function appendNote(dataDir, blocks) {
  const entries = loadNotes(dataDir)
  let added = 0
  for (const block of blocks) {
    const body = (block.body || '').trim()
    const title = (block.title || '').trim()
    if (!body) continue
    const text = title ? `${title}\n${body}` : body
    if (entries.some((entry) => entry.text === text)) continue
    entries.push({ time: nowStamp(), text })
    added += 1
  }
  fs.writeFileSync(notesFile(dataDir), JSON.stringify(entries, null, 2), 'utf8')
  return { added, total: entries.length }
}

function dispatch(dataDir, id, method, params) {
  const payload = params && typeof params === 'object' ? params : {}
  switch (method) {
    case 'system.ping':
      return { pong: true, service: 'js-note-sample', time: nowStamp() }

    case 'note.extract':
      return { blocks: extractDiary(payload.content || '') }

    case 'note.append':
      return appendNote(dataDir, extractDiary(payload.content || ''))

    case 'note.list':
      return { entries: loadNotes(dataDir) }

    case 'store.read':
      return { content: storeRead(dataDir, payload.path) }

    case 'store.write':
      return storeWrite(dataDir, payload.path, payload.content)

    case 'store.list':
      return { files: storeList(dataDir, payload.path || '.') }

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
  const lineReader = readline.createInterface({ input: process.stdin, crlfDelay: Infinity })
  lineReader.on('line', (line) => {
    const trimmed = line.trim()
    if (!trimmed) return
    let message
    try {
      message = JSON.parse(trimmed)
    } catch (error) {
      replyErr(null, -32700, `请求不是合法 JSON: ${error.message}`)
      return
    }
    const id = Object.prototype.hasOwnProperty.call(message, 'id') ? message.id : null
    const method = typeof message.method === 'string' ? message.method : ''
    if (!method) {
      replyErr(id, -32600, '请求缺少 method')
      return
    }
    try {
      replyOk(id, dispatch(dataDir, id, method, message.params))
    } catch (error) {
      replyErr(id, error.code || -32603, error.message)
    }
  })
  lineReader.on('close', () => process.exit(0))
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

  const tempDir = fs.mkdtempSync(path.join(require('os').tmpdir(), 'yoruprism-js-'))
  storeWrite(tempDir, 'a/b.txt', 'hello')
  check('store.write/read', storeRead(tempDir, 'a/b.txt') === 'hello')
  check('store.list', storeList(tempDir, '.').includes('a'))
  let escapeBlocked = false
  try { storeRead(tempDir, '../evil.txt') } catch (_) { escapeBlocked = true }
  check('路径越界被拒', escapeBlocked)

  const first = appendNote(tempDir, [{ title: 'T', body: 'B' }])
  const second = appendNote(tempDir, [{ title: 'T', body: 'B' }])
  check('append 首次写入', first.added === 1 && first.total === 1)
  check('append 去重生效', second.added === 0 && second.total === 1)

  fs.rmSync(tempDir, { recursive: true, force: true })

  let failed = 0
  for (const result of results) {
    if (!result.pass) { failed += 1; console.error(`[FAIL] ${result.name}${result.extra ? ' → ' + result.extra : ''}`) }
    else console.log(`[PASS] ${result.name}`)
  }
  console.log(failed === 0 ? `自检通过（${results.length}/${results.length}）` : `自检失败（${failed} 项）`)
  process.exit(failed === 0 ? 0 : 1)
}

const options = parseArgs(process.argv.slice(2))
if (options.selfTest) {
  selfTest()
} else {
  const dataDir = options.dataDir
  if (!dataDir) {
    process.stderr.write('缺少 --data-dir <绝对路径>，拒绝启动（防止写入任意目录）\n')
    process.exit(2)
  }
  serve(dataDir)
}
