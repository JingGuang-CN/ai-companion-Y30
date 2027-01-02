import React, { useCallback, useEffect, useState } from 'react'
import { ICONS } from '../components/Icons.jsx'

const MEM_STATE_NAMES = ['活跃', '休眠', '过期']
const MEM_TYPE_NAMES = ['事实', '偏好', '事件']
const MEM_SOURCE_NAMES = ['对话', '通知', '电话', '种子', '手动']

export default function MemoryPage({ mem, error, onCall, onOpenPlugins }) {
  const [items, setItems] = useState([])
  const [query, setQuery] = useState('')
  const [searching, setSearching] = useState(false)
  const [results, setResults] = useState(null)
  const [content, setContent] = useState('')
  const [type, setType] = useState(0)
  const [importance, setImportance] = useState(0.7)
  const [busy, setBusy] = useState(false)
  const [note, setNote] = useState('')

  const total = mem?.stats?.total ?? 0
  const active = !!mem

  const loadList = useCallback(async () => {
    if (!window.y30?.memory) return
    try {
      const res = await window.y30.memory('listAll', [])
      if (res?.ok) setItems(res.result || [])
    } catch {}
  }, [])

  useEffect(() => {
    if (active) loadList()
    else setItems([])
  }, [active, total, loadList])

  const doSearch = async (e) => {
    e?.preventDefault?.()
    const q = query.trim()
    if (!q) return
    setSearching(true)
    setNote('')
    const res = await onCall('probe', [q, 5])
    setSearching(false)
    if (res?.ok) setResults(res.result || [])
  }

  const doWrite = async (e) => {
    e?.preventDefault?.()
    const text = content.trim()
    if (!text || busy) return
    setBusy(true)
    setNote('')
    const res = await onCall('write', [{ content: text, type: Number(type), importance: Number(importance) }])
    setBusy(false)
    if (res?.ok && res.result?.id > 0) {
      setContent('')
      setNote('已写入')
    } else if (res) {
      setNote('写入失败')
    }
  }

  const doDelete = async (id) => {
    const res = await onCall('delete', [id])
    if (res?.ok) setResults((r) => (r ? r.filter((x) => x.id !== id) : r))
  }

  const doMaintain = async () => {
    const res = await onCall('maintain', [])
    if (res?.ok) {
      const r = res.result
      setNote(`已维护：衰减 ${r.decayed} 条，回收 ${r.recycled} 条`)
      loadList()
    }
  }

  const doClear = async () => {
    if (!window.confirm('清空全部记忆？此操作不可撤销')) return
    const res = await onCall('clearAll', [])
    if (res?.ok) {
      setResults(null)
      setNote(`已清空 ${res.result} 条`)
    }
  }

  const toggle = (key) => onCall('updateSettings', [{ [key]: !mem[key] }])

  if (!mem) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>记忆</h2>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.memory}</div>
            <div className="text">vector-memory 插件未运行</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>记忆</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge">共 {mem.stats.total} 条</span>
          <span className="badge on">活跃 {mem.stats.active}</span>
          {mem.stats.dormant > 0 && <span className="badge warn">休眠 {mem.stats.dormant}</span>}
          {mem.stats.over > 0 && <span className="badge">过期 {mem.stats.over}</span>}
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}
        {mem.error && <div className="alert">嵌入模型加载失败：{mem.error}</div>}
        {!mem.ready && !mem.error && <div className="info-bar">嵌入模型加载中…</div>}

        <div className="card">
          <div className="card-row">
            <h3>开关</h3>
            <span className="badge">{mem.enabled ? '已启用' : '已停用'}</span>
          </div>
          <div className="switch-row">
            <div className="switch-title">启用记忆</div>
            <label className="toggle-switch">
              <input type="checkbox" checked={mem.enabled} onChange={() => toggle('enabled')} aria-label="启用记忆" />
              <span className="toggle-slider" />
            </label>
          </div>
          <div className="switch-row">
            <div className="switch-title">自动提取事实</div>
            <label className="toggle-switch">
              <input type="checkbox" checked={mem.autoExtract} onChange={() => toggle('autoExtract')} aria-label="自动提取事实" />
              <span className="toggle-slider" />
            </label>
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>检索测试</h3>
          </div>
          <form className="memory-search" onSubmit={doSearch}>
            <input
              value={query}
              onChange={(e) => setQuery(e.target.value)}
              placeholder="输入一句话检索…"
              spellCheck={false}
            />
            <button type="submit" className="btn btn-primary btn-sm" disabled={searching || !query.trim()}>
              {searching ? '检索中…' : '搜索'}
            </button>
          </form>
          {results &&
            (results.length === 0 ? (
              <div className="color-note" style={{ marginTop: 10 }}>
                {mem.stats.total === 0 ? '暂无记忆' : '没有候选'}
              </div>
            ) : (
              <>
                {results.every((h) => !h.injectable) && (
                  <div className="color-note" style={{ marginTop: 10 }}>
                    均低于注入线 0.55，仅供管理查看
                  </div>
                )}
                <div className="memory-list" style={{ marginTop: 10 }}>
                  {results.map((h) => (
                    <div className="memory-row" key={'hit-' + h.id}>
                      <div className="memory-row-main">
                        <div className="memory-content">{h.content}</div>
                        <div className="memory-meta">
                          <span className="badge accent">Sim {Number(h.sim).toFixed(2)}</span>
                          <span className={'badge ' + (h.injectable ? 'on' : 'warn')}>{h.injectable ? '可注入' : '未达线'}</span>
                          {h.literal && <span className="badge on">字面命中</span>}
                          <span className="badge">{MEM_TYPE_NAMES[h.type]}</span>
                        </div>
                      </div>
                    </div>
                  ))}
                </div>
              </>
            ))}
        </div>

        <form className="card" onSubmit={doWrite}>
          <div className="card-row">
            <h3>写入记忆</h3>
          </div>
          <div className="field">
            <label htmlFor="mem-content">内容</label>
            <input
              id="mem-content"
              type="text"
              value={content}
              onChange={(e) => setContent(e.target.value)}
              placeholder="用户…"
              spellCheck={false}
            />
          </div>
          <div className="memory-form-row">
            <div className="field">
              <label htmlFor="mem-type">类型</label>
              <select id="mem-type" value={type} onChange={(e) => setType(Number(e.target.value))}>
                <option value={0}>事实</option>
                <option value={1}>偏好</option>
                <option value={2}>事件</option>
              </select>
            </div>
            <div className="field">
              <label htmlFor="mem-imp">重要度 {Number(importance).toFixed(2)}</label>
              <input
                id="mem-imp"
                type="range"
                min="0.05"
                max="1"
                step="0.05"
                value={importance}
                onChange={(e) => setImportance(Number(e.target.value))}
              />
            </div>
            <button type="submit" className="btn btn-primary btn-sm" disabled={busy || !content.trim()}>
              {busy ? '写入中…' : '写入'}
            </button>
          </div>
        </form>

        <div className="card">
          <div className="card-row">
            <h3>全部记忆</h3>
            <span className="badge">{items.length} 条</span>
          </div>
          {items.length === 0 ? (
            <div className="color-note">暂无记忆</div>
          ) : (
            <div className="memory-list">
              {items.map((m) => (
                <div className="memory-row" key={m.id}>
                  <div className="memory-row-main">
                    <div className="memory-content">{m.content}</div>
                    <div className="memory-meta">
                      <span className={'badge ' + (m.state === 0 ? 'on' : m.state === 1 ? 'warn' : 'off')}>
                        {MEM_STATE_NAMES[m.state]}
                      </span>
                      <span className="badge">{MEM_TYPE_NAMES[m.type]}</span>
                      <span className="badge">w {Number(m.imp).toFixed(2)}</span>
                      <span className="badge">命中 {m.hitCount}</span>
                      <span className="memory-id">#{m.id}</span>
                    </div>
                  </div>
                  <button type="button" className="btn btn-sm" onClick={() => doDelete(m.id)}>
                    删除
                  </button>
                </div>
              ))}
            </div>
          )}
          <div className="card-foot">
            <button type="button" className="btn btn-sm" onClick={doMaintain}>
              立即维护
            </button>
            <button type="button" className="btn btn-sm" onClick={doClear} disabled={items.length === 0}>
              清空全部
            </button>
          </div>
        </div>

        {note && <div className="form-ok">{note}</div>}
      </div>
    </section>
  )
}
