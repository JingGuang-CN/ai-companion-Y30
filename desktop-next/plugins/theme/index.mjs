//     setMode(mode) / setAccent(hex) / setColor(mode, token, hex) / resetColors()
//     setBackground(absPath) / clearBackground() / view()
import fs from 'node:fs'
import path from 'node:path'
import { pathToFileURL } from 'node:url'

const DEFAULTS = {
  accent: '#009faa',
  light: { bg: '#f3f3f3', card: '#ffffff', text: '#1a1a1a', textSecondary: '#616161' },
  dark: { bg: '#202020', card: '#2d2d2d', text: '#e0e0e0', textSecondary: '#999999' },
}
const MODES = ['light', 'dark']
const MODE_TOKENS = ['bg', 'card', 'text', 'textSecondary']
const IMAGE_EXT = ['.png', '.jpg', '.jpeg', '.webp', '.gif', '.bmp']
const HEX = /^#[0-9a-fA-F]{6}$/

const normHex = (v) => (typeof v === 'string' ? v.trim().toLowerCase() : '')
const isHex = (v) => HEX.test(v)
const clone = (o) => JSON.parse(JSON.stringify(o))

function hexToRgba(hex, alpha) {
  const n = parseInt(hex.slice(1), 16)
  const r = (n >> 16) & 255
  const g = (n >> 8) & 255
  const b = n & 255
  return `rgba(${r}, ${g}, ${b}, ${alpha})`
}

export default {
  name: 'theme',
  inject: ['theme'],
  apply(ctx, config = {}) {
    const themeDir = path.join(config.dataDir, 'theme')
    const jsonFile = path.join(themeDir, 'theme.json')
    const data = clone(DEFAULTS)
    let mode = config.mode === 'dark' ? 'dark' : 'light'
    let saveTimer = null
    let disposeVars = null

    try {
      const saved = JSON.parse(fs.readFileSync(jsonFile, 'utf8'))
      if (isHex(normHex(saved?.accent))) data.accent = normHex(saved.accent)
      for (const m of MODES) {
        for (const k of MODE_TOKENS) {
          const v = normHex(saved?.[m]?.[k])
          if (isHex(v)) data[m][k] = v
        }
      }
      if (typeof saved?.background === 'string' && saved.background && !saved.background.includes('/') && !saved.background.includes('\\')) {
        if (fs.existsSync(path.join(themeDir, saved.background))) data.background = saved.background
      }
    } catch {
    }

    const saveNow = () => {
      try {
        fs.mkdirSync(themeDir, { recursive: true })
        fs.writeFileSync(jsonFile, JSON.stringify(data, null, 2), 'utf8')
      } catch (err) {
        console.error('[theme] 写 theme.json 失败：', err)
      }
    }
    const scheduleSave = () => {
      if (saveTimer) clearTimeout(saveTimer)
      saveTimer = setTimeout(() => {
        saveTimer = null
        saveNow()
      }, 160)
    }

    const toVars = () => {
      const p = data[mode]
      return {
        '--accent': data.accent,
        '--bg': p.bg,
        '--bg-secondary': p.bg,
        '--bg-card': hexToRgba(p.card, 0.78),
        '--bg-input': hexToRgba(p.card, 0.72),
        '--nav-bg': hexToRgba(p.bg, 0.96),
        '--text': p.text,
        '--text-secondary': p.textSecondary,
      }
    }

    const applyVars = () => {
      disposeVars?.()
      disposeVars = ctx.theme.apply(toVars())
    }

    const backgroundPath = () => (data.background ? path.join(themeDir, data.background) : null)
    const backgroundUrl = () => {
      const p = backgroundPath()
      return p && fs.existsSync(p) ? pathToFileURL(p).href : null
    }

    const view = () => ({
      mode,
      accent: data.accent,
      light: { ...data.light },
      dark: { ...data.dark },
      background: data.background || null,
      backgroundUrl: backgroundUrl(),
    })

    ctx.provide('appearance', {
      view,
      setMode(next) {
        mode = next === 'dark' ? 'dark' : 'light'
        applyVars()
        return view()
      },
      setAccent(hex) {
        const v = normHex(hex)
        if (!isHex(v)) throw new Error(`颜色格式不对：${hex}（要 #rrggbb）`)
        data.accent = v
        applyVars()
        scheduleSave()
        return view()
      },
      setColor(targetMode, token, hex) {
        if (!MODES.includes(targetMode)) throw new Error(`未知模式：${targetMode}`)
        if (!MODE_TOKENS.includes(token)) throw new Error(`未知颜色项：${token}`)
        const v = normHex(hex)
        if (!isHex(v)) throw new Error(`颜色格式不对：${hex}（要 #rrggbb）`)
        data[targetMode][token] = v
        applyVars()
        scheduleSave()
        return view()
      },
      resetColors() {
        data.accent = DEFAULTS.accent
        data.light = { ...DEFAULTS.light }
        data.dark = { ...DEFAULTS.dark }
        applyVars()
        scheduleSave()
        return view()
      },
      setBackground(filePath) {
        const src = String(filePath ?? '')
        if (!src || !fs.existsSync(src) || !fs.statSync(src).isFile()) {
          throw new Error('背景图片文件不存在')
        }
        const ext = path.extname(src).toLowerCase()
        if (!IMAGE_EXT.includes(ext)) {
          throw new Error(`不支持的图片格式：${ext || '(无后缀)'}（支持 ${IMAGE_EXT.join(' / ')}）`)
        }
        fs.mkdirSync(themeDir, { recursive: true })
        const name = `bg-${Date.now()}${ext}`
        fs.copyFileSync(src, path.join(themeDir, name))
        const old = data.background
        data.background = name
        saveNow()
        if (old && old !== name) {
          try {
            fs.unlinkSync(path.join(themeDir, old))
          } catch {}
        }
        applyVars()
        return view()
      },
      clearBackground() {
        const old = data.background
        delete data.background
        saveNow()
        if (old) {
          try {
            fs.unlinkSync(path.join(themeDir, old))
          } catch {}
        }
        applyVars()
        return view()
      },
    })

    ctx.effect(() => {
      applyVars()
      return () => {
        disposeVars?.()
        disposeVars = null
        if (saveTimer) {
          clearTimeout(saveTimer)
          saveTimer = null
          saveNow()
        }
      }
    }, 'theme:apply')
  },
}
