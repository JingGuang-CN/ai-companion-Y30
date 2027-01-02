import React, { useCallback, useEffect, useState } from 'react'
import { ICONS } from '../components/Icons.jsx'

export default function PromptsPage({ info, error, onCall, onOpenPlugins }) {
  const [items, setItems] = useState([])
  const [drafts, setDrafts] = useState({})
  const [note, setNote] = useState('')
  const [busyKey, setBusyKey] = useState('')

  const load = useCallback(async () => {
    if (!window.y30?.prompts) return
    try {
      const res = await window.y30.prompts('list', [])
      if (res?.ok) {
        setItems(res.result || [])
        setDrafts({})
      }
    } catch {}
  }, [])

  useEffect(() => {
    if (info) load()
    else setItems([])
  }, [info?.total, info?.customized, info?.readonly, load])

  if (!info) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>提示词</h2>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.doc}</div>
            <div className="text">prompts 插件未运行</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  const groups = []
  for (const it of items) if (!groups.includes(it.group)) groups.push(it.group)
  const draftOf = (it) => (Object.prototype.hasOwnProperty.call(drafts, it.key) ? drafts[it.key] : it.text)
  const setDraft = (key, value) => setDrafts((d) => ({ ...d, [key]: value }))

  const save = async (it) => {
    setBusyKey(it.key)
    setNote('')
    const res = await onCall('set', [it.key, draftOf(it)])
    setBusyKey('')
    if (res?.ok) {
      setNote('已保存')
      await load()
    }
  }

  const reset = async (it) => {
    setNote('')
    const res = await onCall('reset', [it.key])
    if (res?.ok) {
      setNote('已恢复默认')
      await load()
    }
  }

  const resetAll = async () => {
    if (!window.confirm('把所有已自定义的提示词恢复默认？')) return
    setNote('')
    const res = await onCall('resetAll', [])
    if (res?.ok) {
      setNote(`已恢复 ${res.result?.reset ?? 0} 条`)
      await load()
    }
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>提示词</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge">共 {info.total} 条</span>
          {info.customized > 0 && <span className="badge warn">已自定义 {info.customized}</span>}
          <button type="button" className="btn btn-sm" disabled={info.customized === 0} onClick={resetAll}>
            全部恢复默认
          </button>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}
        {note && <div className="form-ok" style={{ marginBottom: 12 }}>{note}</div>}

        {groups.map((group) => (
          <div className="prompt-group" key={group}>
            <h3 className="prompt-group-title">{group}</h3>
            {items
              .filter((it) => it.group === group)
              .map((it) => {
                const value = draftOf(it)
                const dirty = !it.readonly && value !== it.text
                return (
                  <div className={'card prompt-card' + (it.readonly ? ' readonly' : '')} key={it.key}>
                    <div className="card-row">
                      <div className="prompt-head">
                        <h3>{it.title}</h3>
                        <code className="prompt-key">{it.key}</code>
                      </div>
                      <div className="prompt-badges">
                        {it.source === 'plugin' ? (
                          <span className="badge accent">只读{it.plugin ? ` · ${it.plugin}` : ''}</span>
                        ) : (
                          <span className="badge">内置</span>
                        )}
                        {it.customized && <span className="badge warn">已自定义</span>}
                      </div>
                    </div>
                    {it.vars?.length > 0 && (
                      <div className="color-note prompt-vars">
                        {it.vars.map((v) => (
                          <code key={v}>{`{{${v}}}`}</code>
                        ))}
                      </div>
                    )}
                    <textarea
                      className="prompt-text"
                      value={value}
                      readOnly={it.readonly}
                      spellCheck={false}
                      rows={Math.min(14, Math.max(4, value.split('\n').length + 1))}
                      onChange={(e) => setDraft(it.key, e.target.value)}
                    />
                    {!it.readonly && (
                      <div className="card-foot">
                        <button
                          type="button"
                          className="btn btn-primary btn-sm"
                          disabled={!dirty || busyKey === it.key}
                          onClick={() => save(it)}
                        >
                          {busyKey === it.key ? '保存中…' : '保存'}
                        </button>
                        <button type="button" className="btn btn-sm" disabled={!it.customized} onClick={() => reset(it)}>
                          恢复默认
                        </button>
                        <span className="color-note prompt-len">{value.length} 字</span>
                      </div>
                    )}
                  </div>
                )
              })}
          </div>
        ))}
      </div>
    </section>
  )
}
