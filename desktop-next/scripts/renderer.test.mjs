import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import fs from 'node:fs'
import path from 'node:path'
import { fileURLToPath } from 'node:url'
import test from 'node:test'
import { messages, translate } from '../src/i18n/messages.mjs'
import { markdownTree, safeUrl } from '../src/markdown-tree.mjs'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
const walk = (node) => [node, ...(node.children || []).flatMap(walk)]

test('both locales contain every message and the same interpolation values', () => {
  const placeholders = (text) => [...text.matchAll(/\{(\w+)\}/g)].map((match) => match[1]).sort()
  for (const [key, entry] of Object.entries(messages)) {
    assert.equal(entry.length, 2, key)
    assert.ok(
      entry.every((value) => typeof value === 'string' && value.length),
      key,
    )
    assert.deepEqual(placeholders(entry[0]), placeholders(entry[1]), key)
  }
  assert.equal(translate('en-US', 'common.total', { count: 12 }), '12 total')
  assert.equal(translate('zh-CN', 'common.total', { count: 12 }), '共 12 条')
})

test('literal UI translation references resolve in both languages', () => {
  function checkDirectory(directory) {
    for (const entry of fs.readdirSync(directory, { withFileTypes: true })) {
      const filePath = path.join(directory, entry.name)
      if (entry.isDirectory()) {
        checkDirectory(filePath)
        continue
      }
      if (!/\.(vue|js)$/.test(filePath)) continue
      const source = fs.readFileSync(filePath, 'utf8')
      for (const match of source.matchAll(/\bt\(['"]([\w.-]+)['"]\s*[,)]/g)) {
        assert.ok(messages[match[1]], path.relative(root, filePath) + ': ' + match[1])
      }
    }
  }
  checkDirectory(path.join(root, 'src'))
  for (const section of ['nav', 'sub']) {
    for (const page of ['chat', 'memory', 'prompts', 'voice', 'api', 'theme', 'plugins', 'about'])
      assert.ok(messages[section + '.' + page])
  }
})

test('Markdown supports GFM without accepting executable HTML or unsafe URLs', () => {
  const tree = markdownTree(
    '# Hello\n\n**Bold** and ~~gone~~\n\n- [x] Done\n\n| A | B |\n|---|---|\n| 1 | 2 |\n\n<script>window.pwned = true</script>\n\n[x](javascript:alert%281%29)\n\n![bad](file:///secret.txt)',
  )
  const nodes = walk(tree)
  for (const tag of ['h1', 'strong', 'del', 'table'])
    assert.ok(nodes.some((node) => node.tag === tag))
  assert.ok(nodes.some((node) => node.tag === 'input' && node.props.disabled && node.props.checked))
  assert.ok(nodes.every((node) => node.tag !== 'script' && !node.props?.onerror))
  assert.ok(nodes.filter((node) => node.tag === 'a').every((node) => !node.props.href))
  assert.ok(nodes.filter((node) => node.tag === 'img').every((node) => !node.props.src))
  for (const value of [
    'javascript:alert(1)',
    'data:text/html,<script>',
    'file:///etc/passwd',
    '  vbscript:x',
    '//example.com',
  ])
    assert.equal(safeUrl(value), undefined)
  assert.equal(safeUrl('https://example.com/test?q=hello'), 'https://example.com/test?q=hello')
})

test('vendored upstream source matches the supplied archive', () => {
  const vendor = path.join(root, 'vendor', 'winui-on-web')
  const manifest = JSON.parse(fs.readFileSync(path.join(vendor, 'upstream-files.json'), 'utf8'))
  assert.ok(Object.keys(manifest.files).length > 100)
  for (const [fileName, expected] of Object.entries(manifest.files)) {
    const content = fs.readFileSync(path.join(vendor, fileName))
    const bytes = expected.text
      ? Buffer.from(content.toString('utf8').replace(/\r\n/g, '\n'))
      : content
    assert.equal(createHash('sha256').update(bytes).digest('hex'), expected.sha256, fileName)
  }
})
