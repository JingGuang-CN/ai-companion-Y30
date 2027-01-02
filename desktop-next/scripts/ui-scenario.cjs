const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')

exports.run = async function run(win, issues) {
  const js = (code) => win.webContents.executeJavaScript(code)
  const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
  let passed = 0
  async function check(label, expression) {
    assert.ok(await js(expression), label)
    passed++
    console.log('PASS  ' + label)
  }
  async function waitFor(expression, label, timeout = 10000) {
    const start = Date.now()
    while (Date.now() - start < timeout) {
      if (await js(expression)) return
      await sleep(60)
    }
    throw new Error('Timed out: ' + label)
  }
  async function click(selector) {
    await waitFor(
      '(() => { const element = document.querySelector(' +
        JSON.stringify(selector) +
        '); return element && !element.disabled && element.getAttribute("aria-disabled") !== "true" })()',
      'control enabled: ' + selector,
    )
    await js(
      '(() => { const element = document.querySelector(' +
        JSON.stringify(selector) +
        '); if (!element) throw new Error("Missing control: " + ' +
        JSON.stringify(selector) +
        '); if (element.getAttribute("role") === "switch") { element.focus(); element.dispatchEvent(new KeyboardEvent("keydown", { key: " ", bubbles: true })); element.dispatchEvent(new KeyboardEvent("keyup", { key: " ", bubbles: true })); } else element.click() })()',
    )
    await sleep(70)
  }
  async function fill(selector, value) {
    await js(
      '(() => { const element = document.querySelector(' +
        JSON.stringify(selector) +
        '); if (!element) throw new Error("Missing field: " + ' +
        JSON.stringify(selector) +
        '); const prototype = element.tagName === "TEXTAREA" ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype; Object.getOwnPropertyDescriptor(prototype, "value").set.call(element, ' +
        JSON.stringify(value) +
        '); element.dispatchEvent(new Event("input", { bubbles: true })); })()',
    )
    await sleep(50)
  }
  async function snap(name) {
    await sleep(160)
    const image = await win.webContents.capturePage()
    assert.ok(!image.isEmpty(), 'Screenshot must contain pixels')
    fs.writeFileSync(path.join(process.env.YORUPRISM_SMOKE_DIR, name + '.png'), image.toPNG())
  }
  const labels = {
    'zh-CN': {
      chat: '对话',
      memory: '记忆',
      prompts: '提示词',
      voice: '语音',
      api: 'API 设置',
      theme: '设置',
      plugins: '插件管理',
      about: '关于',
    },
    'en-US': {
      chat: 'Conversation',
      memory: 'Memory',
      prompts: 'Prompts',
      voice: 'Voice',
      api: 'API settings',
      theme: 'Settings',
      plugins: 'Plugins',
      about: 'About',
    },
  }
  async function go(page) {
    const locale = await js('document.documentElement.lang')
    await click('nav [aria-label="' + labels[locale][page] + '"]')
    await waitFor(
      'document.querySelector(".workspace")?.dataset.page === ' + JSON.stringify(page),
      'navigate to ' + page,
    )
    await check(
      'Page heading: ' + page + ' / ' + locale,
      'document.querySelector("h1")?.textContent === ' + JSON.stringify(labels[locale][page]),
    )
  }

  await waitFor(
    '!!document.querySelector(".composer textarea") && !document.querySelector(".loading-state")',
    'initial render',
  )
  if (await js('document.documentElement.lang !== "zh-CN"')) {
    await go('theme')
    await click('[data-action="locale-zh"]')
    await go('chat')
  }
  await sleep(400)
  await check('WinUI NavigationView is mounted', '!!document.querySelector(".win-nav-shell")')
  await check(
    'WinUI multiline TextBox is mounted',
    '!!document.querySelector(".composer .win-textbox textarea")',
  )
  await check('Application top bar is removed', '!document.querySelector(".app-titlebar")')
  async function checkPaneLayout(label) {
    await sleep(400)
    await check(
      label,
      '(() => { const title = document.querySelector(".win-nav-pane-command-row").getBoundingClientRect(); const intro = document.querySelector(".nav-intro").getBoundingClientRect(); const menu = document.querySelector(".win-nav-left-scrollable").getBoundingClientRect(); return intro.height > 0 && intro.top >= title.bottom && menu.top >= intro.bottom - 1 })()',
    )
  }
  async function checkCollapsedPane(label) {
    await waitFor(
      '!!document.querySelector(".win-nav-left-panel.is-closed-compact")',
      'collapsed navigation',
    )
    await sleep(400)
    await check(
      label + ' hides introductory and status text',
      '(() => { const intro = document.querySelector(".nav-intro"); const text = document.querySelector(".runtime-status > span:last-child"); const range = document.createRange(); range.selectNodeContents(text); return intro.getClientRects().length === 0 && range.getClientRects().length === 0 })()',
    )
    await check(
      label + ' keeps an accessible centered status indicator',
      '(() => { const status = document.querySelector(".runtime-status"); const dot = status.querySelector(".status-dot").getBoundingClientRect(); const pane = document.querySelector(".win-nav-left-panel").getBoundingClientRect(); const width = parseFloat(getComputedStyle(document.querySelector(".desktop-navigation")).getPropertyValue("--win-nav-compact-pane-length")); return !!status.getAttribute("aria-label") && dot.width > 0 && Math.abs((dot.left + dot.right) / 2 - pane.left - width / 2) <= 2 })()',
    )
  }
  await checkPaneLayout('Expanded navigation title and introduction do not overlap')
  await snap('01-chat-zh')
  await click('.win-nav-hamburger')
  await checkCollapsedPane('Chinese collapsed sidebar')
  await snap('01a-sidebar-collapsed-zh')
  await click('.win-nav-hamburger')
  await sleep(400)

  await fill('.composer textarea', '帮我执行 node --version')
  await click('[data-action="send"]')
  await waitFor('document.querySelectorAll(".message.assistant").length === 1', 'tool reply')
  await check(
    'Tool result is rendered',
    'document.querySelector(".messages").textContent.includes("shell_exec") && /v[0-9]+[.]/.test(document.querySelector(".messages").textContent)',
  )
  await fill('.composer textarea', '来段 markdown 排版演示')
  await click('[data-action="send"]')
  await waitFor('!!document.querySelector(".md table")', 'GFM table')
  await check(
    'Markdown headings, code, table and read button',
    '!!document.querySelector(".md h1, .md h2, .md h3") && !!document.querySelector(".md pre code") && !!document.querySelector("[data-read-btn]")',
  )
  await snap('02-chat-markdown')

  await go('theme')
  await js(
    'window.yoruprism.appearance("setBackground", [' +
      JSON.stringify(process.env.YORUPRISM_SMOKE_BG) +
      '])',
  )
  await fill('[data-color="accent"]', '#7160d0')
  await js(
    'document.querySelector("[data-color=accent]").dispatchEvent(new Event("change", { bubbles: true }))',
  )
  await waitFor(
    'getComputedStyle(document.documentElement).getPropertyValue("--accent").trim() === "#7160d0"',
    'accent mapping',
  )
  await check('Theme background applied', 'document.body.style.backgroundImage.includes("bg-")')
  await snap('03-appearance-zh')

  await go('memory')
  await check(
    'Memory controls render without model assets',
    '!!document.querySelector(".stat-grid") && !!document.querySelector("[data-field=memory-content] textarea")',
  )
  await fill('[data-field="memory-query"] input', '学生')
  await click('.memory-search button')
  await waitFor('!!document.querySelector(".memory-results")', 'memory search fallback')
  await snap('04-memory-zh')

  await go('prompts')
  await waitFor('document.querySelectorAll(".prompt-card").length === 10', 'prompt catalog')
  await fill('[data-prompt="agent.system"] textarea', 'You are a UI smoke test companion.')
  await click('[data-prompt="agent.system"] [data-action="prompt-save"]')
  await waitFor(
    '(async () => (await window.yoruprism.list()).prompts.customized === 1)()',
    'save prompt from UI',
  )
  await check(
    'Plugin prompts remain read only',
    'document.querySelector(\'[data-prompt="tool.shell_exec"] textarea\').readOnly',
  )
  await snap('05-prompts-zh')
  await click('[data-action="prompts-reset-all"]')
  await waitFor('!!document.querySelector("[role=dialog]")', 'WinUI confirmation dialog')
  await check(
    'Confirmation is localized',
    'document.querySelector("[role=dialog]").textContent.includes("取消")',
  )
  await click('.content-dialog-primary')
  await waitFor(
    '(async () => (await window.yoruprism.list()).prompts.customized === 0)()',
    'reset prompts',
  )

  await go('voice')
  await waitFor(
    '(async () => (await window.yoruprism.list()).tts.python.state === "ready")()',
    'fake worker warmup',
  )
  await click('[data-tts="start-tts"]')
  await waitFor(
    '(async () => (await window.yoruprism.list()).tts.model.state === "loaded")()',
    'start TTS from UI',
  )
  await fill('[data-tts="preview-input"] input', '你好，WinUI。')
  await click('[data-tts="preview-btn"]')
  await waitFor('!!document.querySelector("[data-tts=preview-result]")', 'synthesize voice')
  await check(
    'Voice preview metadata is shown',
    'document.querySelector("[data-tts=preview-result]").textContent.includes("WAV")',
  )
  await snap('06-voice-zh')
  await click('[data-tts="add-engine"]')
  await waitFor(
    '(async () => (await window.yoruprism.list()).tts.engines.length > 1)()',
    'add engine',
  )
  await check(
    'Engine editor is populated',
    '!!document.querySelector("[data-tts=name] input").value',
  )

  await go('api')
  await click('[data-field="api-format"] [role="combobox"]')
  await click('[role="option"]:nth-child(2)')
  await fill('[data-field="api-base"] input', 'https://api.example.com/v1')
  await fill('[data-field="api-model"] input', 'smoke-model')
  await fill('[data-field="api-key"] input', 'sk-ui-test-1234567890')
  await click('[data-action="api-save"]')
  await waitFor(
    '(async () => (await window.yoruprism.list()).llm.model === "smoke-model")()',
    'save model settings',
  )
  await check(
    'API key is cleared from editor',
    'document.querySelector("[data-field=api-key] input").value === ""',
  )
  await check(
    'Responses API selection is saved',
    '(async () => (await window.yoruprism.list()).llm.apiFormat === "responses")()',
  )
  await go('chat')
  await go('api')
  await check(
    'Responses API selection survives page navigation',
    'document.querySelector("[data-field=api-format] [role=combobox]").textContent.includes("Responses")',
  )
  await snap('07-api-zh')
  await click('[data-action="api-clear"]')
  await click('[data-action="api-test"]')
  await waitFor('!!document.querySelector(".test-result")', 'offline test failure result')

  await go('plugins')
  await click('[data-plugin="tools-shell"] [role="switch"]')
  await waitFor(
    '(async () => (await window.yoruprism.list()).plugins.find(p => p.id === "tools-shell").wanted === false)()',
    'disable tools plugin',
  )
  await check(
    'Dependent chat plugin waits for dependency',
    '(async () => (await window.yoruprism.list()).plugins.find(p => p.id === "agent-loop").state === 0)()',
  )
  await snap('08-plugins-zh')

  await click('[data-plugin="tools-shell"] [role="switch"]')

  await waitFor(
    '(async () => (await window.yoruprism.list()).plugins.find(p => p.id === "agent-loop").state === 2)()',
    'restore chat dependency',
  )

  await go('about')
  await check(
    'About reflects Vue migration',
    'document.querySelector(".details").textContent.includes("Vue 3")',
  )
  await snap('09-about-zh')
  await go('theme')
  await click('[data-action="locale-en"]')
  await check(
    'English language applied to document and navigation',
    'document.documentElement.lang === "en-US" && document.querySelector("h1").textContent === "Settings"',
  )
  for (const page of Object.keys(labels['en-US'])) {
    await go(page)
    await snap('en-' + page)
  }

  await checkPaneLayout('English navigation title and introduction do not overlap')
  await click('.win-nav-hamburger')
  await checkCollapsedPane('English collapsed sidebar')
  await snap('en-sidebar-collapsed')
  await click('.win-nav-hamburger')
  await sleep(400)
  await go('theme')
  await click('[data-field="mode"] [role="switch"]')
  await waitFor('document.documentElement.dataset.theme === "dark"', 'dark theme')
  await snap('10-appearance-dark-en')
  const loaded = new Promise((resolve) => win.webContents.once('did-finish-load', resolve))
  win.webContents.reload()
  await loaded
  await waitFor(
    '!!document.querySelector(".composer textarea") && !document.querySelector(".loading-state")',
    'reload',
  )
  await check(
    'Language and theme survive reload',
    'document.documentElement.lang === "en-US" && document.documentElement.dataset.theme === "dark"',
  )
  await check('Persisted chat history reloads', 'document.querySelectorAll(".message").length >= 4')
  await go('api')
  await check(
    'API format label is translated and selection survives reload',
    'document.querySelector("[data-field=api-format]").getAttribute("aria-label") === "API format" && document.querySelector("[data-field=api-format] [role=combobox]").textContent.includes("Responses")',
  )
  await go('chat')
  await snap('11-chat-dark-en')

  win.setContentSize(880, 640)
  await checkCollapsedPane('Automatically collapsed narrow sidebar')
  await check(
    'Compact layout keeps composer within viewport',
    '(() => { const rect = document.querySelector(".composer").getBoundingClientRect(); return rect.width > 200 && rect.right <= innerWidth + 1 && rect.bottom <= innerHeight + 1 })()',
  )
  await click('.win-nav-hamburger')
  await checkPaneLayout('Compact expanded navigation does not overlap')
  await snap('12-chat-compact-expanded')
  await click('.win-nav-hamburger')
  await checkCollapsedPane('Narrow sidebar after closing')
  await snap('12-chat-compact')
  assert.deepEqual(issues, [], 'Renderer must not report errors')
  console.log(
    '[ui-smoke] ' + passed + ' checks passed; screenshots: ' + process.env.YORUPRISM_SMOKE_DIR,
  )
}
