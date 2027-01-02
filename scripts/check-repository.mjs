import assert from 'node:assert/strict'
import fs from 'node:fs'
import path from 'node:path'
import { execFileSync, spawnSync } from 'node:child_process'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..')
process.chdir(root)
const require = createRequire(path.join(root, 'frontend/package.json'))
const { parse } = require('@babel/parser')
const files = [...new Set(execFileSync('git', ['ls-files', '-z', '--cached', '--others', '--exclude-standard'], { encoding: 'utf8' }).split('\0'))]
  .filter((file) => file && fs.existsSync(file))
const errors = []
let documents = 0
let sources = 0

for (const file of files) {
  if (file.endsWith('.md') && !file.startsWith('docs/archive/')) {
    documents++
    const source = fs.readFileSync(file, 'utf8').replace(/~~~[\s\S]*?~~~|\x60{3}[\s\S]*?\x60{3}/g, '')
    for (const match of source.matchAll(/\[[^\]\n]*\]\(([^)\s]+)\)/g)) {
      const href = match[1].replace(/^<|>$/g, '')
      if (/^(?:[a-z][a-z\d+.-]*:|#|\/)/i.test(href)) continue
      const target = decodeURIComponent(href.split('#')[0])
      if (target && !fs.existsSync(path.resolve(path.dirname(file), target))) errors.push(file + ': broken link ' + href)
    }
  }
  if (!/\.(?:js|jsx|mjs|cjs)$/.test(file) || file.startsWith('docs/') || file.endsWith('babel.min.js')) continue
  sources++
  try {
    const ast = parse(fs.readFileSync(file, 'utf8'), { sourceType: 'unambiguous', plugins: ['jsx'], allowReturnOutsideFunction: true })
    for (const comment of ast.comments) {
      if (/\p{Script=Han}/u.test(comment.value) && !/copyright|licen[cs]e|@preserve|@license|eslint|@ts-|istanbul|prettier-ignore|vite-ignore|webpack/i.test(comment.value)) {
        errors.push(file + ': write source comments in English (line ' + comment.loc.start.line + ')')
      }
    }
    if (file.startsWith('desktop-next/src/')) {
      for (const declaration of ast.program.body) {
        if (declaration.type !== 'ImportDeclaration' || !declaration.source.value.startsWith('.')) continue
        const target = path.resolve(path.dirname(file), declaration.source.value)
        if (!fs.existsSync(target)) errors.push(file + ': missing import ' + declaration.source.value)
      }
    }
  } catch (error) {
    errors.push(file + ': ' + error.message)
  }
  if (/\.(?:mjs|cjs)$/.test(file)) {
    const result = spawnSync(process.execPath, ['--check', file], { encoding: 'utf8' })
    if (result.status !== 0) errors.push(file + ': ' + result.stderr.trim())
  }
}

for (const module of ['app', 'vmem']) {
  const gradle = fs.readFileSync('android/' + module + '/build.gradle.kts', 'utf8')
  assert.ok(gradle.includes('java.srcDir("../shared/vmem/src/main/kotlin")'), module + ' must include shared memory sources')
  assert.ok(!fs.existsSync('android/' + module + '/src/main/java/com/y30/vmem/service/MemoryEngine.kt'), 'Do not reintroduce a copied memory engine')
}

if (errors.length) {
  console.error(errors.join('\n'))
  process.exitCode = 1
} else {
  console.log('Repository checks passed: ' + documents + ' maintained documents, ' + sources + ' JavaScript sources, Android source boundaries.')
}
