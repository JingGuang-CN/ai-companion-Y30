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

const normalizeHex = (value) => (typeof value === 'string' ? value.trim().toLowerCase() : '')
const isHexColor = (value) => HEX.test(value)
const cloneData = (value) => JSON.parse(JSON.stringify(value))

function hexToRgba(hex, alpha) {
  const numeric = parseInt(hex.slice(1), 16)
  const red = (numeric >> 16) & 255
  const green = (numeric >> 8) & 255
  const blue = numeric & 255
  return `rgba(${red}, ${green}, ${blue}, ${alpha})`
}

export default {
  name: 'theme',
  inject: ['theme'],
  apply(ctx, config = {}) {
    const themeDir = path.join(config.dataDir, 'theme')
    const jsonFile = path.join(themeDir, 'theme.json')
    const themeData = cloneData(DEFAULTS)
    let mode = config.mode === 'dark' ? 'dark' : 'light'
    let saveTimer = null
    let disposeThemeVariables = null

    try {
      const saved = JSON.parse(fs.readFileSync(jsonFile, 'utf8'))
      if (isHexColor(normalizeHex(saved?.accent))) themeData.accent = normalizeHex(saved.accent)
      for (const modeName of MODES) {
        for (const token of MODE_TOKENS) {
          const value = normalizeHex(saved?.[modeName]?.[token])
          if (isHexColor(value)) themeData[modeName][token] = value
        }
      }
      if (
        typeof saved?.background === 'string' &&
        saved.background &&
        !saved.background.includes('/') &&
        !saved.background.includes('\\')
      ) {
        if (fs.existsSync(path.join(themeDir, saved.background)))
          themeData.background = saved.background
      }
    } catch {}

    const saveNow = () => {
      try {
        fs.mkdirSync(themeDir, { recursive: true })
        fs.writeFileSync(jsonFile, JSON.stringify(themeData, null, 2), 'utf8')
      } catch (error) {
        console.error('[theme] 写 theme.json 失败：', error)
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
      const palette = themeData[mode]
      return {
        '--accent': themeData.accent,
        '--bg': palette.bg,
        '--bg-secondary': palette.bg,
        '--bg-card': hexToRgba(palette.card, 0.78),
        '--bg-input': hexToRgba(palette.card, 0.72),
        '--nav-bg': hexToRgba(palette.bg, 0.96),
        '--text': palette.text,
        '--text-secondary': palette.textSecondary,
      }
    }

    const applyVars = () => {
      disposeThemeVariables?.()
      disposeThemeVariables = ctx.theme.apply(toVars())
    }

    const backgroundPath = () =>
      themeData.background ? path.join(themeDir, themeData.background) : null
    const backgroundUrl = () => {
      const filePath = backgroundPath()
      return filePath && fs.existsSync(filePath) ? pathToFileURL(filePath).href : null
    }

    const view = () => ({
      mode,
      accent: themeData.accent,
      light: { ...themeData.light },
      dark: { ...themeData.dark },
      background: themeData.background || null,
      backgroundUrl: backgroundUrl(),
    })

    ctx.provide('appearance', {
      view,
      setMode(nextMode) {
        mode = nextMode === 'dark' ? 'dark' : 'light'
        applyVars()
        return view()
      },
      setAccent(hex) {
        const normalized = normalizeHex(hex)
        if (!isHexColor(normalized)) throw new Error(`颜色格式不对：${hex}（要 #rrggbb）`)
        themeData.accent = normalized
        applyVars()
        scheduleSave()
        return view()
      },
      setColor(targetMode, token, hex) {
        if (!MODES.includes(targetMode)) throw new Error(`未知模式：${targetMode}`)
        if (!MODE_TOKENS.includes(token)) throw new Error(`未知颜色项：${token}`)
        const normalized = normalizeHex(hex)
        if (!isHexColor(normalized)) throw new Error(`颜色格式不对：${hex}（要 #rrggbb）`)
        themeData[targetMode][token] = normalized
        applyVars()
        scheduleSave()
        return view()
      },
      resetColors() {
        themeData.accent = DEFAULTS.accent
        themeData.light = { ...DEFAULTS.light }
        themeData.dark = { ...DEFAULTS.dark }
        applyVars()
        scheduleSave()
        return view()
      },
      setBackground(filePath) {
        const sourcePath = String(filePath ?? '')
        if (!sourcePath || !fs.existsSync(sourcePath) || !fs.statSync(sourcePath).isFile()) {
          throw new Error('背景图片文件不存在')
        }
        const extension = path.extname(sourcePath).toLowerCase()
        if (!IMAGE_EXT.includes(extension)) {
          throw new Error(
            `不支持的图片格式：${extension || '(无后缀)'}（支持 ${IMAGE_EXT.join(' / ')}）`,
          )
        }
        fs.mkdirSync(themeDir, { recursive: true })
        const fileName = `bg-${Date.now()}${extension}`
        fs.copyFileSync(sourcePath, path.join(themeDir, fileName))
        const previousBackground = themeData.background
        themeData.background = fileName
        saveNow()
        if (previousBackground && previousBackground !== fileName) {
          try {
            fs.unlinkSync(path.join(themeDir, previousBackground))
          } catch {}
        }
        applyVars()
        return view()
      },
      clearBackground() {
        const previousBackground = themeData.background
        delete themeData.background
        saveNow()
        if (previousBackground) {
          try {
            fs.unlinkSync(path.join(themeDir, previousBackground))
          } catch {}
        }
        applyVars()
        return view()
      },
    })

    ctx.effect(() => {
      applyVars()
      return () => {
        disposeThemeVariables?.()
        disposeThemeVariables = null
        if (saveTimer) {
          clearTimeout(saveTimer)
          saveTimer = null
          saveNow()
        }
      }
    }, 'theme:apply')
  },
}
