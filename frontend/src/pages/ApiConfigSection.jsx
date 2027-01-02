import React, { useState, useEffect, useRef } from 'react'
import { rpc } from '../core.js'

async function configRpc(method, params = {}) {
  const response = await rpc('core.plugin.rpc', { plugin_id: 'api-config', method, params })
  if (response && typeof response === 'object') {
    if (response.type === 'error' || response.status === 'error') {
      throw new Error(String(response.message || response.code || 'RPC 返回错误'))
    }
    if ('response' in response) return response.response
    throw new Error(`RPC 信封异常: ${JSON.stringify(response).slice(0, 120)}`)
  }
  return response
}

const CHANNEL_KEY = 'chat'
const CHANNEL_LABEL = '聊天'
const MASK = '****'

function defaultUpstream(provider = '', presets = []) {
  const preset = presets.find((candidate) => candidate.id === provider)
  return {
    provider,
    base_url: preset ? preset.base_url : '',
    api_key: '',
    fallback_keys: [],
    model: preset ? preset.default_model : '',
    max_tokens: 2048,
    temperature: 0.8,
    proxy: '',
    timeout_secs: 120,
    enabled: true,
  }
}

export default function ApiConfigSection() {
  const [config, setConfig] = useState(null)
  const [loadingError, setLoadingError] = useState(null)
  const [toast, setToast] = useState('')
  const [saving, setSaving] = useState(false)
  const configRef = useRef(config)
  configRef.current = config

  const loadConfig = async () => {
    try {
      const loadedConfig = await configRpc('config.get')
      if (!loadedConfig || typeof loadedConfig !== 'object') throw new Error('返回非对象')
      if (typeof loadedConfig.channels !== 'object' || loadedConfig.channels === null)
        throw new Error('返回缺少 channels 结构')
      setConfig(loadedConfig)
    } catch (error) {
      console.error('加载 API 配置失败:', error)
      setLoadingError(`加载配置失败: ${error}`)
    }
  }
  useEffect(() => {
    loadConfig()
  }, [])

  const showToast = (message, durationMs = 2500) => {
    setToast(message)
    setTimeout(() => setToast(''), durationMs)
  }

  if (loadingError) {
    return (
      <div className="card yoruprism-api-config" style={{ padding: 14 }}>
        <div style={{ color: 'var(--danger, #d33)', textAlign: 'center', padding: '12px' }}>
          <p>{loadingError}</p>
          <button
            className="btn"
            onClick={() => {
              setLoadingError(null)
              loadConfig()
            }}
          >
            重试
          </button>
        </div>
      </div>
    )
  }
  if (!config) {
    return (
      <div className="card yoruprism-api-config" style={{ padding: 14 }}>
        <div className="muted" style={{ fontSize: 13 }}>
          API 配置加载中...
        </div>
      </div>
    )
  }

  const presets = Array.isArray(config.presets) ? config.presets : []
  const channels = config.channels && typeof config.channels === 'object' ? config.channels : {}
  const chatConfig =
    channels[CHANNEL_KEY] && typeof channels[CHANNEL_KEY] === 'object'
      ? channels[CHANNEL_KEY]
      : { upstreams: [], fallback_to_chat: true }
  const upstreams = Array.isArray(chatConfig.upstreams) ? chatConfig.upstreams : []

  const updateChannel = (updater) => {
    const channel = { ...chatConfig, upstreams: [...upstreams] }
    updater(channel)
    setConfig({ ...config, channels: { ...channels, [CHANNEL_KEY]: channel } })
  }

  const updateUpstream = (upstreamIndex, field, value) => {
    if (field === 'api_key' && (value === MASK || value === '')) return
    if (field === 'fallback_keys') return
    updateChannel((channel) => {
      channel.upstreams[upstreamIndex] = { ...channel.upstreams[upstreamIndex], [field]: value }
    })
  }

  const updateFallbackKey = (upstreamIndex, keyIndex, value) =>
    updateChannel((channel) => {
      const keys = [...(channel.upstreams[upstreamIndex].fallback_keys || [])]
      keys[keyIndex] = value
      channel.upstreams[upstreamIndex] = {
        ...channel.upstreams[upstreamIndex],
        fallback_keys: keys,
      }
    })
  const addFallbackKey = (upstreamIndex) =>
    updateChannel((channel) => {
      const keys = [...(channel.upstreams[upstreamIndex].fallback_keys || []), '']
      channel.upstreams[upstreamIndex] = {
        ...channel.upstreams[upstreamIndex],
        fallback_keys: keys,
      }
    })
  const removeFallbackKey = (upstreamIndex, keyIndex) =>
    updateChannel((channel) => {
      const keys = (channel.upstreams[upstreamIndex].fallback_keys || []).filter(
        (_, position) => position !== keyIndex,
      )
      channel.upstreams[upstreamIndex] = {
        ...channel.upstreams[upstreamIndex],
        fallback_keys: keys,
      }
    })
  const addUpstream = () =>
    updateChannel((channel) => {
      channel.upstreams.push(defaultUpstream('', presets))
    })
  const removeUpstream = (upstreamIndex) =>
    updateChannel((channel) => {
      channel.upstreams = channel.upstreams.filter((_, position) => position !== upstreamIndex)
    })

  const applyPreset = async (provider) => {
    const preset = presets.find((candidate) => candidate.id === provider)
    if (!preset) return
    const channel = { ...chatConfig, upstreams: [...upstreams] }
    if (channel.upstreams.length === 0) channel.upstreams.push(defaultUpstream(provider, presets))
    channel.upstreams[0] = {
      ...channel.upstreams[0],
      provider,
      base_url: preset.base_url,
      model: preset.default_model,
    }
    setConfig({ ...config, channels: { ...channels, [CHANNEL_KEY]: channel } })
    await saveConfig(channel)
    showToast(`已应用 ${preset.label} 预设`)
  }

  const saveConfig = async (channelOverride) => {
    const currentConfig = configRef.current || config
    const allChannels =
      currentConfig && currentConfig.channels && typeof currentConfig.channels === 'object'
        ? currentConfig.channels
        : {}
    const baseChannel =
      allChannels[CHANNEL_KEY] && typeof allChannels[CHANNEL_KEY] === 'object'
        ? allChannels[CHANNEL_KEY]
        : {}
    const sourceChannel = channelOverride || baseChannel
    let sourceUpstreams = Array.isArray(sourceChannel.upstreams) ? sourceChannel.upstreams : []
    if (sourceUpstreams.length === 0) sourceUpstreams = [defaultUpstream('', presets)]
    const sanitizedUpstreams = sourceUpstreams.map((upstream) => ({
      provider: upstream.provider || '',
      base_url: upstream.base_url || '',
      api_key: upstream.api_key === MASK || !upstream.api_key ? '' : upstream.api_key,
      fallback_keys: (upstream.fallback_keys || []).map((key) => (key === MASK || !key ? '' : key)),
      model: upstream.model || '',
      max_tokens: upstream.max_tokens || 2048,
      temperature: typeof upstream.temperature === 'number' ? upstream.temperature : 0.8,
      proxy: upstream.proxy || '',
      timeout_secs: upstream.timeout_secs || 120,
      enabled: upstream.enabled !== false,
    }))
    setSaving(true)
    try {
      await configRpc('config.set', {
        updates: {
          channels: { [CHANNEL_KEY]: { upstreams: sanitizedUpstreams, fallback_to_chat: true } },
        },
      })
      const verifiedConfig = await configRpc('config.get')
      const verifiedChannel =
        (verifiedConfig && verifiedConfig.channels && verifiedConfig.channels[CHANNEL_KEY]) || null
      const verifiedUpstreams =
        verifiedChannel && Array.isArray(verifiedChannel.upstreams) ? verifiedChannel.upstreams : []
      if (!verifiedChannel || verifiedUpstreams.length === 0)
        throw new Error('保存后回读不到通道（数据未落盘）')
      setConfig(verifiedConfig)
      showToast(`${CHANNEL_LABEL}通道配置保存成功`)
    } catch (error) {
      showToast(`保存失败: ${error}`)
      loadConfig()
    } finally {
      setSaving(false)
    }
  }

  return (
    <div className="yoruprism-api-config" style={{ padding: 0, boxSizing: 'border-box' }}>
      <style>{API_CSS}</style>
      {toast && <div className="api-toast">{toast}</div>}

      <div className="api-section">
        <div className="api-section-title">
          聊天通道 · 上游（多上游自动降级，主 Key 失败轮换备用 Key）
        </div>

        <div className="preset-grid">
          <span className="preset-label">快捷预设：</span>
          {presets.map((preset) => (
            <button
              key={preset.id}
              className="btn btn-sm"
              onClick={() => applyPreset(preset.id)}
              disabled={saving}
            >
              {preset.label}
            </button>
          ))}
        </div>

        {upstreams.map((upstream, upstreamIndex) => (
          <div key={upstreamIndex} className="upstream-card">
            <div className="upstream-header">
              <h4 style={{ margin: 0, fontSize: 14 }}>上游 #{upstreamIndex + 1}</h4>
              <div className="upstream-actions">
                {upstreams.length > 1 && (
                  <button
                    className="btn btn-sm btn-danger"
                    onClick={() => removeUpstream(upstreamIndex)}
                  >
                    移除
                  </button>
                )}
              </div>
            </div>

            <div className="form-row">
              <div className="form-group">
                <label>启用</label>
                <label className="toggle-switch">
                  <input
                    type="checkbox"
                    checked={!!upstream.enabled}
                    onChange={(event) =>
                      updateUpstream(upstreamIndex, 'enabled', event.target.checked)
                    }
                  />
                  <span className="toggle-slider" />
                </label>
              </div>
              <div className="form-group" style={{ flex: 2 }}>
                <label>服务商</label>
                <input
                  className="input"
                  value={upstream.provider || ''}
                  onChange={(event) =>
                    updateUpstream(upstreamIndex, 'provider', event.target.value)
                  }
                  placeholder="openai / deepseek / zhipu / qwen / moonshot / claude ..."
                />
              </div>
            </div>

            <div className="form-group">
              <label>Base URL</label>
              <input
                className="input"
                value={upstream.base_url || ''}
                onChange={(event) => updateUpstream(upstreamIndex, 'base_url', event.target.value)}
                placeholder="https://api.openai.com/v1"
              />
            </div>

            <div className="form-group">
              <label>API Key（读取时掩码，输入新值即替换）</label>
              <input
                className="input"
                type="password"
                value={upstream.api_key === MASK ? '' : upstream.api_key || ''}
                onChange={(event) => updateUpstream(upstreamIndex, 'api_key', event.target.value)}
                placeholder={
                  upstream.api_key === MASK ? '已配置（留空保持不变，输入新值替换）' : 'sk-...'
                }
                autoComplete="off"
              />
            </div>

            <div className="form-row">
              <div className="form-group">
                <label>模型</label>
                <input
                  className="input"
                  value={upstream.model || ''}
                  onChange={(event) => updateUpstream(upstreamIndex, 'model', event.target.value)}
                  placeholder="gpt-4o"
                />
              </div>
              <div className="form-group">
                <label>Max Tokens</label>
                <input
                  className="input"
                  type="number"
                  value={upstream.max_tokens}
                  onChange={(event) =>
                    updateUpstream(
                      upstreamIndex,
                      'max_tokens',
                      parseInt(event.target.value) || 2048,
                    )
                  }
                />
              </div>
              <div className="form-group">
                <label>Temperature</label>
                <input
                  className="input"
                  type="number"
                  step="0.1"
                  min="0"
                  max="2"
                  value={upstream.temperature}
                  onChange={(event) =>
                    updateUpstream(
                      upstreamIndex,
                      'temperature',
                      parseFloat(event.target.value) || 0.8,
                    )
                  }
                />
              </div>
              <div className="form-group">
                <label>超时 (秒)</label>
                <input
                  className="input"
                  type="number"
                  value={upstream.timeout_secs}
                  onChange={(event) =>
                    updateUpstream(
                      upstreamIndex,
                      'timeout_secs',
                      parseInt(event.target.value) || 120,
                    )
                  }
                />
              </div>
            </div>

            <div className="form-group">
              <label>代理地址</label>
              <input
                className="input"
                value={upstream.proxy || ''}
                onChange={(event) => updateUpstream(upstreamIndex, 'proxy', event.target.value)}
                placeholder="留空则不使用代理"
              />
            </div>

            {upstream.fallback_keys && upstream.fallback_keys.length > 0 && (
              <div className="fallback-keys-section">
                <label>备用 Key（轮换：主 Key 失败时依次尝试；掩码 **** 保持不变）</label>
                {upstream.fallback_keys.map((key, keyIndex) => (
                  <div key={keyIndex} className="fallback-key-row">
                    <input
                      className="input"
                      type="password"
                      value={key === MASK ? '' : key || ''}
                      onChange={(event) =>
                        updateFallbackKey(upstreamIndex, keyIndex, event.target.value)
                      }
                      placeholder={
                        key === MASK
                          ? `备用 Key #${keyIndex + 1}（已配置，输入新值替换）`
                          : `备用 Key #${keyIndex + 1}`
                      }
                      autoComplete="off"
                    />
                    <button
                      className="btn btn-sm btn-danger"
                      onClick={() => removeFallbackKey(upstreamIndex, keyIndex)}
                    >
                      移除
                    </button>
                  </div>
                ))}
              </div>
            )}
            <button
              className="btn btn-sm"
              onClick={() => addFallbackKey(upstreamIndex)}
              style={{ marginTop: 8 }}
              disabled={saving}
            >
              + 添加备用 Key
            </button>
          </div>
        ))}

        <button
          className="btn btn-primary"
          onClick={addUpstream}
          style={{ marginBottom: 16 }}
          disabled={saving}
        >
          + 添加上游
        </button>

        <div className="channel-save-bar">
          <button className="btn btn-primary" onClick={() => saveConfig()} disabled={saving}>
            {saving ? '保存中...' : `保存 ${CHANNEL_LABEL}通道配置`}
          </button>
        </div>
      </div>
    </div>
  )
}

const API_CSS = `
.yoruprism-api-config { --radius-sm: 8px; }
.yoruprism-api-config, .yoruprism-api-config * { box-sizing: border-box; }
.yoruprism-api-config .api-toast { position: fixed; top: 16px; left: 50%; transform: translateX(-50%); background: var(--bg-card, #fff); border: 1px solid var(--border, rgba(0,0,0,0.12)); border-radius: 8px; padding: 8px 16px; box-shadow: 0 4px 16px rgba(0,0,0,0.12); z-index: 1000; }
.yoruprism-api-config .api-section { background: var(--bg-card, #fff); border: 1px solid var(--border, rgba(0,0,0,0.08)); border-radius: var(--radius-sm); padding: 14px; }
.yoruprism-api-config .api-section-title { margin: 0 0 10px; font-size: 13px; font-weight: 600; color: var(--text-secondary, #616161); }
.yoruprism-api-config .preset-grid { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 14px; }
.yoruprism-api-config .preset-label { font-size: 12px; color: var(--text-secondary, #616161); }
.yoruprism-api-config .form-row { display: flex; gap: 12px; flex-wrap: wrap; margin-bottom: 12px; }
.yoruprism-api-config .form-group { flex: 1; min-width: 120px; display: flex; flex-direction: column; gap: 4px; }
.yoruprism-api-config .form-group label { font-size: 12px; color: var(--text-secondary, #616161); }
.yoruprism-api-config .input { width: 100%; padding: 8px 10px; background: var(--bg-input, var(--bg-card, #fff)); border: 1px solid var(--border, rgba(0,0,0,0.12)); border-radius: 6px; color: var(--text, #1a1a1a); font-size: 13px; outline: none; font-family: inherit; }
.yoruprism-api-config .input:focus { border-color: var(--accent, #009faa); }
.yoruprism-api-config .upstream-card { border: 1px solid var(--border, rgba(0,0,0,0.12)); border-radius: var(--radius-sm); padding: 14px; margin-bottom: 14px; background: var(--bg, #fff); }
.yoruprism-api-config .upstream-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
.yoruprism-api-config .upstream-actions { display: flex; gap: 6px; }
.yoruprism-api-config .fallback-keys-section { margin-top: 12px; display: flex; flex-direction: column; gap: 6px; }
.yoruprism-api-config .fallback-keys-section > label { font-size: 12px; color: var(--text-secondary, #616161); }
.yoruprism-api-config .fallback-key-row { display: flex; gap: 6px; align-items: center; }
.yoruprism-api-config .channel-save-bar { display: flex; gap: 10px; align-items: center; }
.yoruprism-api-config .btn { padding: 7px 14px; border: 1px solid var(--border-strong, rgba(0,0,0,0.18)); border-radius: 6px; font-size: 13px; cursor: pointer; background: var(--bg-input, var(--bg-card, #fff)); color: var(--text, #1a1a1a); font-family: inherit; }
.yoruprism-api-config .btn:disabled { opacity: .5; cursor: not-allowed; }
.yoruprism-api-config .btn-sm { padding: 5px 10px; font-size: 12px; }
.yoruprism-api-config .btn-primary { background: var(--accent, #009faa); color: var(--text-on-accent, #fff); border: 1px solid var(--accent, #009faa); font-weight: 500; }
.yoruprism-api-config .btn-danger { color: var(--danger, #d33); border-color: var(--danger, #d33); background: transparent; }
.yoruprism-api-config .toggle-switch { position: relative; display: inline-block; width: 40px; height: 22px; }
.yoruprism-api-config .toggle-switch input { opacity: 0; width: 0; height: 0; }
.yoruprism-api-config .toggle-slider { position: absolute; cursor: pointer; inset: 0; background: var(--bg2, rgba(0,0,0,0.16)); border-radius: 22px; transition: .2s; }
.yoruprism-api-config .toggle-slider:before { content: ''; position: absolute; height: 16px; width: 16px; left: 3px; bottom: 3px; background: #fff; border-radius: 50%; transition: .2s; }
.yoruprism-api-config .toggle-switch input:checked + .toggle-slider { background: var(--accent, #009faa); }
.yoruprism-api-config .toggle-switch input:checked + .toggle-slider:before { transform: translateX(18px); }
`
