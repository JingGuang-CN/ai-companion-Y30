import React, { useEffect, useState } from 'react'
import { ICONS } from '../components/Icons.jsx'

export default function ApiPage({ llm, error, onUpdate, onTest, onOpenPlugins }) {
  const [baseUrl, setBaseUrl] = useState('')
  const [model, setModel] = useState('')
  const [apiKey, setApiKey] = useState('')
  const [saving, setSaving] = useState(false)
  const [testing, setTesting] = useState(false)
  const [testResult, setTestResult] = useState(null)
  const [localMsg, setLocalMsg] = useState('')

  useEffect(() => {
    if (!llm) return
    setBaseUrl(llm.baseUrl || '')
    setModel(llm.model || '')
  }, [llm?.baseUrl, llm?.model])

  if (!llm) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>API 设置</h2>
            <div className="page-sub">OpenAI 兼容接口</div>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.settings}</div>
            <div className="text">llm-deepseek 插件未运行</div>
            <button type="button" className="btn btn-sm" onClick={onOpenPlugins}>
              去插件管理
            </button>
          </div>
        </div>
      </section>
    )
  }

  const online = llm.mode === 'deepseek'

  const save = async (e) => {
    e?.preventDefault?.()
    setLocalMsg('')
    setTestResult(null)
    setSaving(true)
    const patch = { baseUrl: baseUrl.trim(), model: model.trim() }
    if (apiKey.trim()) patch.apiKey = apiKey.trim()
    const res = await onUpdate(patch)
    setSaving(false)
    if (res?.ok) {
      setApiKey('')
      setLocalMsg('已保存')
    }
  }

  const clearKey = async () => {
    setLocalMsg('')
    setTestResult(null)
    const res = await onUpdate({ apiKey: '' })
    if (res?.ok) setLocalMsg('已清除 Key')
  }

  const runTest = async () => {
    setTesting(true)
    setTestResult(null)
    const res = await onTest()
    setTestResult(res)
    setTesting(false)
  }

  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>API 设置</h2>
          <div className="page-sub">OpenAI 兼容接口</div>
        </div>
        <div className="page-header-actions">
          <span className={'badge ' + (online ? 'on' : '')}>{online ? 'DeepSeek 在线' : '离线演示'}</span>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}

        <form className="card" onSubmit={save}>
          <div className="card-row">
            <h3>接口配置</h3>
            <span className="badge">{llm.model}</span>
          </div>
          <div className="field">
            <label htmlFor="api-base">Base URL</label>
            <input
              id="api-base"
              type="text"
              value={baseUrl}
              onChange={(e) => setBaseUrl(e.target.value)}
              placeholder={llm.defaults.baseUrl}
              spellCheck={false}
            />
          </div>
          <div className="field">
            <label htmlFor="api-model">模型</label>
            <input
              id="api-model"
              type="text"
              value={model}
              onChange={(e) => setModel(e.target.value)}
              placeholder={llm.defaults.model}
              spellCheck={false}
            />
          </div>
          <div className="field">
            <label htmlFor="api-key">API Key</label>
            <input
              id="api-key"
              type="password"
              value={apiKey}
              onChange={(e) => setApiKey(e.target.value)}
              placeholder={llm.hasKey ? `已保存 ${llm.keyHint}` : 'sk-...'}
              autoComplete="off"
              spellCheck={false}
            />
          </div>
          {localMsg && <div className="form-ok">{localMsg}</div>}
          <div className="card-foot">
            <button type="submit" className="btn btn-primary btn-sm" disabled={saving}>
              {saving ? '保存中…' : '保存'}
            </button>
            <button type="button" className="btn btn-sm" onClick={runTest} disabled={testing}>
              {testing ? '测试中…' : '测试连接'}
            </button>
            {llm.hasKey && llm.keySource === 'saved' && (
              <button type="button" className="btn btn-sm" onClick={clearKey}>
                清除 Key
              </button>
            )}
          </div>
          {testResult && (
            <div className={'test-result ' + (testResult.ok ? 'ok' : 'err')}>
              {testResult.ok
                ? `连接成功 · ${testResult.model} · ${testResult.latencyMs}ms${testResult.reply ? ` · ${testResult.reply}` : ''}`
                : `连接失败：${testResult.error || '未知错误'}（${testResult.latencyMs}ms）`}
            </div>
          )}
        </form>
      </div>
    </section>
  )
}
