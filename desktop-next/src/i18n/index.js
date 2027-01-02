import { ref, watch } from 'vue'
import { createI18n } from 'winuionweb/components/i18n/index'
import { translate } from './messages.mjs'

function initialLocale() {
  try {
    const saved = localStorage.getItem('y30-locale')
    if (['zh-CN', 'en-US'].includes(saved)) return saved
  } catch {}
  return navigator.language.toLowerCase().startsWith('zh') ? 'zh-CN' : 'en-US'
}
export const locale = ref(initialLocale())
const controlResources = { 'zh-CN': createI18n('zh-CN'), 'en-US': createI18n('en-US') }
// 控件库使用同一响应式语言源，避免应用文本切换后控件辅助标签仍停留在旧语言。
export const controlI18n = {
  get locale() {
    return locale.value
  },
  t: (key, values) => controlResources[locale.value].t(key, values),
}
watch(
  locale,
  (value) => {
    document.documentElement.lang = value
    try {
      localStorage.setItem('y30-locale', value)
    } catch {}
  },
  { immediate: true },
)
export const t = (key, values) => translate(locale.value, key, values)
export const useI18n = () => ({ locale, t })
export const formatNumber = (value, options) =>
  new Intl.NumberFormat(locale.value, options).format(value)
export const formatTime = (value) =>
  new Intl.DateTimeFormat(locale.value, { hour: '2-digit', minute: '2-digit' }).format(
    new Date(value),
  )
export function formatDuration(value) {
  const seconds = Math.max(0, Math.round(Number(value || 0) / 1000))
  return Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0')
}
