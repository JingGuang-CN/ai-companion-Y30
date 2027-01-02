import React, { useEffect, useRef, useState } from 'react'
import { ICONS } from '../components/Icons.jsx'
import { fmtDur } from '../lib/format.js'

const TTS_PY_STATES = { idle: '未启动', starting: '预热中…', ready: '已就绪', error: '预热失败' }
const TTS_MODEL_STATES = { unloaded: '未启动', starting: '启动中…', loaded: '已加载', stopping: '关闭中…', error: '失败' }

export default function VoicePage({ tts, error, onCall, onPlayAudio, playingFile, onOpenPlugins }) {
  const [selectedId, setSelectedId] = useState('')
  const [draft, setDraft] = useState(null)
  const [note, setNote] = useState('')
  const [busySave, setBusySave] = useState(false)
  const [previewText, setPreviewText] = useState('')
  const [speaking, setSpeaking] = useState(false)
  const [lastSpeak, setLastSpeak] = useState(null)
  const [acting, setActing] = useState(false)
  const previewInit = useRef(false)

  const engines = tts?.engines || []
  const selected = engines.find((e) => e.id === selectedId) || null
  const active = engines.find((e) => e.id === tts?.activeEngine) || null

  useEffect(() => {
    if (!tts) return
    if (!selectedId || !engines.some((e) => e.id === selectedId)) setSelectedId(tts.activeEngine)
  }, [tts, engines, selectedId])

  const selectedSnap = selected
    ? JSON.stringify([
        selected.id,
        selected.name,
        selected.character,
        selected.language,
        selected.modelDir,
        selected.refAudioPath,
        selected.refAudioText,
      ])
    : ''

  useEffect(() => {
    if (!selected) {
      setDraft(null)
      return
    }
    setDraft({
      name: selected.name,
      character: selected.character,
      language: selected.language,
      modelDir: selected.modelDir,
      refAudioPath: selected.refAudioPath,
      refAudioText: selected.refAudioText,
    })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [selectedSnap])

  useEffect(() => {
    if (previewInit.current) return
    previewInit.current = true
    setPreviewText(tts?.defaults?.preview || '你好，我是 Y30 的语音助手。')
  }, [tts?.defaults?.preview])

  if (!tts) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>语音</h2>
            <div className="page-sub">本机 Python 常驻（genie_tts，进程内调用不走 HTTP）· 启动即预热 · 点「启动TTS」才加载模型</div>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.volume}</div>
            <div className="text">tts 插件未运行</div>
            <div className="empty-hint">去插件管理里开启 tts 插件，才能预热本机 Python 并启动 TTS 模型。</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  const patch = (k, v) => setDraft((d) => (d ? { ...d, [k]: v } : d))
  const languages = tts.languages || ['Chinese', 'English', 'Japanese']
  const py = tts.python || {}
  const model = tts.model || { state: 'unloaded' }
  const busy = !!model.busy || acting
  const loadedMatches = !!tts.defaults?.loadedMatches
  const canSpeak = model.state === 'loaded' && loadedMatches && !busy && !!tts.enabled

  const saveSettings = (patchObj) => onCall('updateSettings', [patchObj])

  const saveEngine = async (e) => {
    e?.preventDefault?.()
    if (!selected || !draft) return
    setBusySave(true)
    setNote('')
    const res = await onCall('upsertEngine', [{ id: selected.id, ...draft }])
    setBusySave(false)
    if (res?.ok) setNote(`已保存「${draft.name}」`)
  }

  const addEngine = async () => {
    setNote('')
    const used = new Set(engines.map((e) => e.id))
    let n = engines.length + 1
    while (used.has(`engine-${n}`)) n++
    const id = `engine-${n}`
    const base = active || engines[0]
    const res = await onCall('upsertEngine', [
      {
        id,
        name: `新语音引擎 ${n}`,
        character: base?.character || 'YUKI',
        language: base?.language || 'Chinese',
        modelDir: base?.modelDir || '',
        refAudioPath: base?.refAudioPath || '',
        refAudioText: base?.refAudioText || '',
      },
    ])
    if (res?.ok) {
      setSelectedId(id)
      setNote(`已新增 ${id}`)
    }
  }

  const removeEngine = async () => {
    if (!selected) return
    if (!window.confirm(`删除引擎「${selected.name}」（${selected.id}）？`)) return
    setNote('')
    const res = await onCall('removeEngine', [selected.id])
    if (res?.ok) {
      setNote(`已删除 ${selected.id}`)
      setSelectedId(res.result?.activeEngine || '')
    }
  }

  const activateEngine = async () => {
    if (!selected) return
    setNote('')
    const res = await onCall('setActiveEngine', [selected.id])
    if (res?.ok) setNote(`当前引擎 →「${selected.name}」，重启TTS后生效`)
  }

  const startModel = async () => {
    if (busy) return
    setNote('')
    setActing(true)
    const res = await onCall('startModel', [])
    setActing(false)
    const m = res?.result?.model
    if (res?.ok && m) {
      if (m.state === 'loaded') setNote(`已启动：${m.engineName}（${m.loadMs ?? '?'}ms）`)
      else if (m.state === 'error') setNote(`启动TTS失败：${m.error || '未知错误'}`)
    }
  }

  const stopModel = async () => {
    if (busy) return
    setNote('')
    setActing(true)
    setLastSpeak(null)
    const res = await onCall('stopModel', [])
    setActing(false)
    const m = res?.result?.model
    if (res?.ok && m) {
      if (m.state === 'unloaded') setNote('已关闭TTS，模型已卸载')
      else if (m.state === 'error') setNote(`关闭TTS失败：${m.error || '未知错误'}`)
    }
  }

  const preview = async (e) => {
    e?.preventDefault?.()
    const text = previewText.trim()
    if (!text || !canSpeak) return
    setSpeaking(true)
    setLastSpeak(null)
    const res = await onCall('speak', [text, { cache: true }])
    setSpeaking(false)
    if (res?.ok && res.result?.audio) {
      setLastSpeak(res.result)
      onPlayAudio(res.result.audio)
    }
  }

  const clearAudio = async () => {
    if (!window.confirm('清空 .data/tts/audio/ 里的全部语音文件？已发出的语音气泡将无法重播。')) return
    setNote('')
    const res = await onCall('clearAudio', [])
    if (res?.ok) {
      const r = res.result || {}
      if (r.failed) setNote(`清空语音文件：成功 ${r.removed ?? 0} 个，失败 ${r.failed} 个（${r.error || '未知原因'}），剩余 ${r.stats?.files ?? 0} 个`)
      else setNote(`已清空 ${r.removed ?? 0} 个语音文件`)
    }
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>语音</h2>
          <div className="page-sub">本机 Python 常驻 · 启动即预热 · 手动启动 / 关闭模型</div>
        </div>
        <div className="page-header-actions">
          <span className={'badge ' + (py.state === 'ready' ? 'on' : py.state === 'error' ? 'off' : 'warn')}>
            Python {TTS_PY_STATES[py.state] || py.state || '未启动'}
          </span>
          <span
            className={
              'badge ' +
              (model.state === 'loaded' ? 'on' : model.state === 'starting' || model.state === 'stopping' ? 'warn' : model.state === 'error' ? 'off' : '')
            }
          >
            模型 {TTS_MODEL_STATES[model.state] || model.state}
          </span>
          <span className="badge">{tts.stats.files} 个音频</span>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}
        {note && (
          <div className="form-ok" style={{ marginBottom: 12 }}>
            {note}
          </div>
        )}

        <div className="card">
          <div className="card-row">
            <h3>TTS 模型</h3>
            <div className="tts-engine-bar">
              <button
                type="button"
                className="btn btn-primary btn-sm"
                data-tts="start-tts"
                onClick={startModel}
                disabled={busy || (model.state === 'loaded' && loadedMatches)}
              >
                {model.state === 'starting' ? '启动中…' : '启动TTS'}
              </button>
              <button
                type="button"
                className="btn btn-sm"
                data-tts="close-tts"
                onClick={stopModel}
                disabled={busy || model.state === 'unloaded'}
              >
                {model.state === 'stopping' ? '关闭中…' : '关闭TTS'}
              </button>
            </div>
          </div>
          <div className="tts-status-line">
            <span>
              {active?.name || tts.activeEngine} · <code>{active?.character}</code> / {active?.language}
            </span>
            <span>
              {model.state === 'loaded'
                ? `已加载 ${model.engineName}（${model.loadMs ?? '?'}ms）`
                : model.state === 'error'
                  ? `失败：${model.error || '未知错误'}`
                  : TTS_MODEL_STATES[model.state] || model.state}
            </span>
          </div>
          {model.state === 'loaded' && !loadedMatches && (
            <div className="color-note" style={{ marginTop: 8 }}>
              配置已变更：请先「关闭TTS」再「启动TTS」。
            </div>
          )}
          {py.state === 'ready' && (
            <div className="tts-runtime" title={py.interpreter || ''}>
              Python {py.version || '?'} · genie_tts {py.genieTts || '?'} · onnxruntime {py.onnxruntime || '?'} · 预热 {py.prewarmMs ?? '?'}ms
            </div>
          )}
          {py.state === 'error' && (
            <div className="color-note" style={{ marginTop: 8 }}>
              Python 预热失败：{py.error}
            </div>
          )}
        </div>

        <div className="card">
          <div className="card-row">
            <h3>开关与播放</h3>
          </div>
          <div className="switch-row">
            <div className="switch-title">启用语音</div>
            <label className="toggle-switch">
              <input
                type="checkbox"
                data-tts="enabled"
                checked={!!tts.enabled}
                onChange={() => saveSettings({ enabled: !tts.enabled })}
                aria-label="启用语音"
              />
              <span className="toggle-slider" />
            </label>
          </div>
          <div className="switch-row">
            <div className="switch-title">自动播放语音消息</div>
            <label className="toggle-switch">
              <input
                type="checkbox"
                data-tts="autoplay"
                checked={!!tts.autoPlay}
                onChange={() => saveSettings({ autoPlay: !tts.autoPlay })}
                aria-label="自动播放语音消息"
              />
              <span className="toggle-slider" />
            </label>
          </div>
          <div className="field" style={{ marginTop: 12 }}>
            <label htmlFor="tts-prob">
              语音概率 <span className="tts-range-value">{Math.round((tts.voiceProb || 0) * 100)}%</span>
            </label>
            <input
              id="tts-prob"
              data-tts="voice-prob"
              type="range"
              min="0"
              max="1"
              step="0.05"
              value={tts.voiceProb}
              onChange={(e) => saveSettings({ voiceProb: Number(e.target.value) })}
            />
          </div>
          <div className="field" style={{ marginBottom: 0 }}>
            <label htmlFor="tts-rate">
              播放语速 <span className="tts-range-value">{Number(tts.playbackRate || 1).toFixed(2)}×</span>
            </label>
            <input
              id="tts-rate"
              data-tts="playback-rate"
              type="range"
              min="0.5"
              max="2"
              step="0.05"
              value={tts.playbackRate}
              onChange={(e) => saveSettings({ playbackRate: Number(e.target.value) })}
            />
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>引擎配置</h3>
            <div className="tts-engine-bar">
              <select
                className="tts-engine-select"
                data-tts="engine-select"
                value={selectedId}
                onChange={(e) => {
                  setSelectedId(e.target.value)
                  setNote('')
                }}
                aria-label="选择语音引擎"
              >
                {engines.map((e) => (
                  <option key={e.id} value={e.id}>
                    {e.name}
                    {e.id === tts.activeEngine ? '（当前）' : ''}
                  </option>
                ))}
              </select>
              <button type="button" className="btn btn-sm" data-tts="add-engine" onClick={addEngine}>
                新增
              </button>
              <button type="button" className="btn btn-sm" data-tts="remove-engine" onClick={removeEngine} disabled={engines.length <= 1}>
                删除
              </button>
            </div>
          </div>

          {draft && selected && (
            <form onSubmit={saveEngine}>
              <div className="tts-grid">
                <div className="field">
                  <label htmlFor="tts-name">名称</label>
                  <input id="tts-name" data-tts="name" type="text" value={draft.name} onChange={(e) => patch('name', e.target.value)} spellCheck={false} />
                </div>
                <div className="field">
                  <label htmlFor="tts-character">角色名</label>
                  <input
                    id="tts-character"
                    data-tts="character"
                    type="text"
                    value={draft.character}
                    onChange={(e) => patch('character', e.target.value)}
                    spellCheck={false}
                  />
                </div>
                <div className="field">
                  <label htmlFor="tts-language">语言</label>
                  <select id="tts-language" data-tts="language" value={draft.language} onChange={(e) => patch('language', e.target.value)}>
                    {languages.map((l) => (
                      <option key={l} value={l}>
                        {l}
                      </option>
                    ))}
                  </select>
                </div>
                <div className="field tts-wide">
                  <label htmlFor="tts-model-dir">模型目录</label>
                  <input
                    id="tts-model-dir"
                    data-tts="modelDir"
                    type="text"
                    value={draft.modelDir}
                    onChange={(e) => patch('modelDir', e.target.value)}
                    spellCheck={false}
                  />
                </div>
                <div className="field tts-wide">
                  <label htmlFor="tts-ref-path">参考音频</label>
                  <input
                    id="tts-ref-path"
                    data-tts="refAudioPath"
                    type="text"
                    value={draft.refAudioPath}
                    onChange={(e) => patch('refAudioPath', e.target.value)}
                    spellCheck={false}
                  />
                </div>
                <div className="field tts-wide">
                  <label htmlFor="tts-ref-text">参考音频文本</label>
                  <input
                    id="tts-ref-text"
                    data-tts="refAudioText"
                    type="text"
                    value={draft.refAudioText}
                    onChange={(e) => patch('refAudioText', e.target.value)}
                    spellCheck={false}
                  />
                </div>
              </div>
              <div className="card-foot">
                <button type="submit" className="btn btn-primary btn-sm" data-tts="save-engine" disabled={busySave}>
                  {busySave ? '保存中…' : '保存'}
                </button>
                {selected.id !== tts.activeEngine ? (
                  <button type="button" className="btn btn-sm" data-tts="activate-engine" onClick={activateEngine}>
                    设为当前引擎
                  </button>
                ) : (
                  <span className="badge accent">当前引擎</span>
                )}
              </div>
            </form>
          )}
        </div>

        <div className="card">
          <div className="card-row">
            <h3>试听</h3>
          </div>
          <form className="memory-search" onSubmit={preview}>
            <input
              data-tts="preview-input"
              value={previewText}
              onChange={(e) => setPreviewText(e.target.value)}
              placeholder="输入要合成的文字…"
              spellCheck={false}
            />
            <button
              type="submit"
              className="btn btn-primary btn-sm"
              data-tts="preview-btn"
              disabled={speaking || !canSpeak || !previewText.trim()}
              title={!tts.enabled ? '先启用语音' : model.state !== 'loaded' ? '先启动TTS' : !loadedMatches ? '配置已变更：请关闭并重新启动TTS' : ''}
            >
              {speaking ? '合成中…' : '合成并播放'}
            </button>
          </form>
          {lastSpeak && (
            <div className="color-note" style={{ marginTop: 8 }}>
              已合成：{lastSpeak.audio} · {String(lastSpeak.container || '').toUpperCase()} · {lastSpeak.sampleRate ?? '?'}Hz/{lastSpeak.channels ?? '?'}ch · 时长{' '}
              {fmtDur(lastSpeak.durationMs)} · {lastSpeak.latencyMs}ms{lastSpeak.cached ? '（缓存）' : ''}
            </div>
          )}
        </div>

        <div className="card">
          <div className="card-row">
            <h3>语音文件</h3>
            <div className="tts-engine-bar">
              <span className="badge">
                {tts.stats.files} 个 · {(Number(tts.stats.bytes || 0) / 1024).toFixed(0)} KB
              </span>
              <button type="button" className="btn btn-sm" data-tts="clear-audio" onClick={clearAudio} disabled={tts.stats.files === 0}>
                清空
              </button>
            </div>
          </div>
        </div>
      </div>
    </section>
  )
}
