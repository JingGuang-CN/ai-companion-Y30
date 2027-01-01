// Y30 宿主内建 · API 通道配置组件（设置页 section）。
//
// 目的：把 API 配置 UI 从 api-config 插件收进宿主内置前端，实现「API 对接 UI 内置化」。
// 逻辑照搬 api-config/renderer.jsx（多上游降级 / 备用 Key 轮换 / 掩码 / 保存回读校验）。
//
// RPC 面：走宿主顶层 core.plugin.rpc，method 用 api-config 短名 config.get / config.set。
// 宿主在 session.rs try_native_chat 已按 plugin_id=="api-config" 拦截这两方法并落到内置
// ChatEngine.config_get/config_set 执行 —— 因此这里完全不依赖 api-config 插件存在，
// 即使稳定后删除插件目录，本组件依旧读写同一份宿主内置配置。
//
// 与插件的差异：这是宿主 ES Module（Vite 打包），可用 import；非插件单文件协议。

import React, { useState, useEffect, useRef } from "react";
import { rpc } from "../core.js";

// 经宿主顶层 core.plugin.rpc 调用；解包宿主信封，只认成功 response。
async function cfgRpc(method, params = {}) {
  const res = await rpc("core.plugin.rpc", { plugin_id: "api-config", method, params });
  if (res && typeof res === "object") {
    if (res.type === "error" || res.status === "error") {
      throw new Error(String(res.message || res.code || "RPC 返回错误"));
    }
    if ("response" in res) return res.response;
    throw new Error(`RPC 信封异常: ${JSON.stringify(res).slice(0, 120)}`);
  }
  return res;
}

const CHANNEL_KEY = "chat";
const CHANNEL_LABEL = "聊天";
const MASK = "****";

function defaultUpstream(provider = "", presets = []) {
  const p = presets.find((x) => x.id === provider);
  return {
    provider,
    base_url: p ? p.base_url : "",
    api_key: "",
    fallback_keys: [],
    model: p ? p.default_model : "",
    max_tokens: 2048,
    temperature: 0.8,
    proxy: "",
    timeout_secs: 120,
    enabled: true,
  };
}

export default function ApiConfigSection() {
  const [config, setConfig] = useState(null);
  const [loadingError, setLoadingError] = useState(null);
  const [toast, setToast] = useState("");
  const [saving, setSaving] = useState(false);
  const configRef = useRef(config);
  configRef.current = config;

  const loadConfig = async () => {
    try {
      const c = await cfgRpc("config.get");
      if (!c || typeof c !== "object") throw new Error("返回非对象");
      if (typeof c.channels !== "object" || c.channels === null) throw new Error("返回缺少 channels 结构");
      setConfig(c);
    } catch (err) {
      console.error("加载 API 配置失败:", err);
      setLoadingError(`加载配置失败: ${err}`);
    }
  };
  useEffect(() => { loadConfig(); }, []);

  const showToast = (msg, ms = 2500) => { setToast(msg); setTimeout(() => setToast(""), ms); };

  if (loadingError) {
    return (
      <div className="card y30-api-config" style={{ padding: 14 }}>
        <div style={{ color: "var(--danger, #d33)", textAlign: "center", padding: "12px" }}>
          <p>{loadingError}</p>
          <button className="btn" onClick={() => { setLoadingError(null); loadConfig(); }}>重试</button>
        </div>
      </div>
    );
  }
  if (!config) {
    return (
      <div className="card y30-api-config" style={{ padding: 14 }}>
        <div className="muted" style={{ fontSize: 13 }}>API 配置加载中...</div>
      </div>
    );
  }

  const presets = Array.isArray(config.presets) ? config.presets : [];
  const channels = config.channels && typeof config.channels === "object" ? config.channels : {};
  const chatConfig = channels[CHANNEL_KEY] && typeof channels[CHANNEL_KEY] === "object"
    ? channels[CHANNEL_KEY]
    : { upstreams: [], fallback_to_chat: true };
  const upstreams = Array.isArray(chatConfig.upstreams) ? chatConfig.upstreams : [];

  const patchChannel = (mutator) => {
    const ch = { ...chatConfig, upstreams: [...upstreams] };
    mutator(ch);
    setConfig({ ...config, channels: { ...channels, [CHANNEL_KEY]: ch } });
  };

  const updateUpstream = (idx, field, value) => {
    if (field === "api_key" && (value === MASK || value === "")) return;
    if (field === "fallback_keys") return;
    patchChannel((ch) => { ch.upstreams[idx] = { ...ch.upstreams[idx], [field]: value }; });
  };

  const updateFallbackKey = (idx, ki, value) => patchChannel((ch) => {
    const keys = [...(ch.upstreams[idx].fallback_keys || [])];
    keys[ki] = value;
    ch.upstreams[idx] = { ...ch.upstreams[idx], fallback_keys: keys };
  });
  const addFallbackKey = (idx) => patchChannel((ch) => {
    const keys = [...(ch.upstreams[idx].fallback_keys || []), ""];
    ch.upstreams[idx] = { ...ch.upstreams[idx], fallback_keys: keys };
  });
  const removeFallbackKey = (idx, ki) => patchChannel((ch) => {
    const keys = (ch.upstreams[idx].fallback_keys || []).filter((_, i) => i !== ki);
    ch.upstreams[idx] = { ...ch.upstreams[idx], fallback_keys: keys };
  });
  const addUpstream = () => patchChannel((ch) => { ch.upstreams.push(defaultUpstream("", presets)); });
  const removeUpstream = (idx) => patchChannel((ch) => { ch.upstreams = ch.upstreams.filter((_, i) => i !== idx); });

  const applyPreset = async (provider) => {
    const p = presets.find((x) => x.id === provider);
    if (!p) return;
    const ch = { ...chatConfig, upstreams: [...upstreams] };
    if (ch.upstreams.length === 0) ch.upstreams.push(defaultUpstream(provider, presets));
    ch.upstreams[0] = { ...ch.upstreams[0], provider, base_url: p.base_url, model: p.default_model };
    setConfig({ ...config, channels: { ...channels, [CHANNEL_KEY]: ch } });
    await saveConfig(ch);
    showToast(`已应用 ${p.label} 预设`);
  };

  const saveConfig = async (channel) => {
    const top = configRef.current || config;
    const chans = (top && top.channels && typeof top.channels === "object") ? top.channels : {};
    const chBase = (chans[CHANNEL_KEY] && typeof chans[CHANNEL_KEY] === "object") ? chans[CHANNEL_KEY] : {};
    const srcChannel = channel || chBase;
    let srcUpstreams = Array.isArray(srcChannel.upstreams) ? srcChannel.upstreams : [];
    if (srcUpstreams.length === 0) srcUpstreams = [defaultUpstream("", presets)];
    const cleanUpstreams = srcUpstreams.map((u) => ({
      provider: u.provider || "",
      base_url: u.base_url || "",
      api_key: (u.api_key === MASK || !u.api_key) ? "" : u.api_key,
      fallback_keys: (u.fallback_keys || []).map((k) => (k === MASK || !k) ? "" : k),
      model: u.model || "",
      max_tokens: u.max_tokens || 2048,
      temperature: (typeof u.temperature === "number") ? u.temperature : 0.8,
      proxy: u.proxy || "",
      timeout_secs: u.timeout_secs || 120,
      enabled: u.enabled !== false,
    }));
    setSaving(true);
    try {
      await cfgRpc("config.set", { updates: { channels: { [CHANNEL_KEY]: { upstreams: cleanUpstreams, fallback_to_chat: true } } } });
      const verify = await cfgRpc("config.get");
      const vc = (verify && verify.channels && verify.channels[CHANNEL_KEY]) || null;
      const vu = (vc && Array.isArray(vc.upstreams)) ? vc.upstreams : [];
      if (!vc || vu.length === 0) throw new Error("保存后回读不到通道（数据未落盘）");
      setConfig(verify);
      showToast(`${CHANNEL_LABEL}通道配置保存成功`);
    } catch (e) {
      showToast(`保存失败: ${e}`);
      loadConfig();
    } finally { setSaving(false); }
  };

  return (
    <div className="y30-api-config" style={{ padding: 0, boxSizing: "border-box" }}>
      <style>{API_CSS}</style>
      {toast && <div className="api-toast">{toast}</div>}

      <div className="api-section">
        <div className="api-section-title">聊天通道 · 上游（多上游自动降级，主 Key 失败轮换备用 Key）</div>

        <div className="preset-grid">
          <span className="preset-label">快捷预设：</span>
          {presets.map((p) => (
            <button key={p.id} className="btn btn-sm" onClick={() => applyPreset(p.id)} disabled={saving}>
              {p.label}
            </button>
          ))}
        </div>

        {upstreams.map((upstream, idx) => (
          <div key={idx} className="upstream-card">
            <div className="upstream-header">
              <h4 style={{ margin: 0, fontSize: 14 }}>上游 #{idx + 1}</h4>
              <div className="upstream-actions">
                {upstreams.length > 1 && (
                  <button className="btn btn-sm btn-danger" onClick={() => removeUpstream(idx)}>移除</button>
                )}
              </div>
            </div>

            <div className="form-row">
              <div className="form-group">
                <label>启用</label>
                <label className="toggle-switch">
                  <input type="checkbox" checked={!!upstream.enabled} onChange={(e) => updateUpstream(idx, "enabled", e.target.checked)} />
                  <span className="toggle-slider" />
                </label>
              </div>
              <div className="form-group" style={{ flex: 2 }}>
                <label>服务商</label>
                <input className="input" value={upstream.provider || ""} onChange={(e) => updateUpstream(idx, "provider", e.target.value)} placeholder="openai / deepseek / zhipu / qwen / moonshot / claude ..." />
              </div>
            </div>

            <div className="form-group">
              <label>Base URL</label>
              <input className="input" value={upstream.base_url || ""} onChange={(e) => updateUpstream(idx, "base_url", e.target.value)} placeholder="https://api.openai.com/v1" />
            </div>

            <div className="form-group">
              <label>API Key（读取时掩码，输入新值即替换）</label>
              <input className="input" type="password"
                     value={upstream.api_key === MASK ? "" : (upstream.api_key || "")}
                     onChange={(e) => updateUpstream(idx, "api_key", e.target.value)}
                     placeholder={upstream.api_key === MASK ? "已配置（留空保持不变，输入新值替换）" : "sk-..."}
                     autoComplete="off" />
            </div>

            <div className="form-row">
              <div className="form-group">
                <label>模型</label>
                <input className="input" value={upstream.model || ""} onChange={(e) => updateUpstream(idx, "model", e.target.value)} placeholder="gpt-4o" />
              </div>
              <div className="form-group">
                <label>Max Tokens</label>
                <input className="input" type="number" value={upstream.max_tokens} onChange={(e) => updateUpstream(idx, "max_tokens", parseInt(e.target.value) || 2048)} />
              </div>
              <div className="form-group">
                <label>Temperature</label>
                <input className="input" type="number" step="0.1" min="0" max="2" value={upstream.temperature} onChange={(e) => updateUpstream(idx, "temperature", parseFloat(e.target.value) || 0.8)} />
              </div>
              <div className="form-group">
                <label>超时 (秒)</label>
                <input className="input" type="number" value={upstream.timeout_secs} onChange={(e) => updateUpstream(idx, "timeout_secs", parseInt(e.target.value) || 120)} />
              </div>
            </div>

            <div className="form-group">
              <label>代理地址</label>
              <input className="input" value={upstream.proxy || ""} onChange={(e) => updateUpstream(idx, "proxy", e.target.value)} placeholder="留空则不使用代理" />
            </div>

            {(upstream.fallback_keys && upstream.fallback_keys.length > 0) && (
              <div className="fallback-keys-section">
                <label>备用 Key（轮换：主 Key 失败时依次尝试；掩码 **** 保持不变）</label>
                {upstream.fallback_keys.map((k, ki) => (
                  <div key={ki} className="fallback-key-row">
                    <input className="input" type="password" value={k === MASK ? "" : (k || "")}
                           onChange={(e) => updateFallbackKey(idx, ki, e.target.value)}
                           placeholder={k === MASK ? `备用 Key #${ki + 1}（已配置，输入新值替换）` : `备用 Key #${ki + 1}`}
                           autoComplete="off" />
                    <button className="btn btn-sm btn-danger" onClick={() => removeFallbackKey(idx, ki)}>移除</button>
                  </div>
                ))}
              </div>
            )}
            <button className="btn btn-sm" onClick={() => addFallbackKey(idx)} style={{ marginTop: 8 }} disabled={saving}>
              + 添加备用 Key
            </button>
          </div>
        ))}

        <button className="btn btn-primary" onClick={addUpstream} style={{ marginBottom: 16 }} disabled={saving}>
          + 添加上游
        </button>

        <div className="channel-save-bar">
          <button className="btn btn-primary" onClick={() => saveConfig()} disabled={saving}>
            {saving ? "保存中..." : `保存 ${CHANNEL_LABEL}通道配置`}
          </button>
        </div>
      </div>
    </div>
  );
}

const API_CSS = `
.y30-api-config { --radius-sm: 8px; }
.y30-api-config, .y30-api-config * { box-sizing: border-box; }
.y30-api-config .api-toast { position: fixed; top: 16px; left: 50%; transform: translateX(-50%); background: var(--bg-card, #fff); border: 1px solid var(--border, rgba(0,0,0,0.12)); border-radius: 8px; padding: 8px 16px; box-shadow: 0 4px 16px rgba(0,0,0,0.12); z-index: 1000; }
.y30-api-config .api-section { background: var(--bg-card, #fff); border: 1px solid var(--border, rgba(0,0,0,0.08)); border-radius: var(--radius-sm); padding: 14px; }
.y30-api-config .api-section-title { margin: 0 0 10px; font-size: 13px; font-weight: 600; color: var(--text-secondary, #616161); }
.y30-api-config .preset-grid { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-bottom: 14px; }
.y30-api-config .preset-label { font-size: 12px; color: var(--text-secondary, #616161); }
.y30-api-config .form-row { display: flex; gap: 12px; flex-wrap: wrap; margin-bottom: 12px; }
.y30-api-config .form-group { flex: 1; min-width: 120px; display: flex; flex-direction: column; gap: 4px; }
.y30-api-config .form-group label { font-size: 12px; color: var(--text-secondary, #616161); }
.y30-api-config .input { width: 100%; padding: 8px 10px; background: var(--bg-input, var(--bg-card, #fff)); border: 1px solid var(--border, rgba(0,0,0,0.12)); border-radius: 6px; color: var(--text, #1a1a1a); font-size: 13px; outline: none; font-family: inherit; }
.y30-api-config .input:focus { border-color: var(--accent, #009faa); }
.y30-api-config .upstream-card { border: 1px solid var(--border, rgba(0,0,0,0.12)); border-radius: var(--radius-sm); padding: 14px; margin-bottom: 14px; background: var(--bg, #fff); }
.y30-api-config .upstream-header { display: flex; justify-content: space-between; align-items: center; margin-bottom: 12px; }
.y30-api-config .upstream-actions { display: flex; gap: 6px; }
.y30-api-config .fallback-keys-section { margin-top: 12px; display: flex; flex-direction: column; gap: 6px; }
.y30-api-config .fallback-keys-section > label { font-size: 12px; color: var(--text-secondary, #616161); }
.y30-api-config .fallback-key-row { display: flex; gap: 6px; align-items: center; }
.y30-api-config .channel-save-bar { display: flex; gap: 10px; align-items: center; }
.y30-api-config .btn { padding: 7px 14px; border: 1px solid var(--border-strong, rgba(0,0,0,0.18)); border-radius: 6px; font-size: 13px; cursor: pointer; background: var(--bg-input, var(--bg-card, #fff)); color: var(--text, #1a1a1a); font-family: inherit; }
.y30-api-config .btn:disabled { opacity: .5; cursor: not-allowed; }
.y30-api-config .btn-sm { padding: 5px 10px; font-size: 12px; }
.y30-api-config .btn-primary { background: var(--accent, #009faa); color: var(--text-on-accent, #fff); border: 1px solid var(--accent, #009faa); font-weight: 500; }
.y30-api-config .btn-danger { color: var(--danger, #d33); border-color: var(--danger, #d33); background: transparent; }
.y30-api-config .toggle-switch { position: relative; display: inline-block; width: 40px; height: 22px; }
.y30-api-config .toggle-switch input { opacity: 0; width: 0; height: 0; }
.y30-api-config .toggle-slider { position: absolute; cursor: pointer; inset: 0; background: var(--bg2, rgba(0,0,0,0.16)); border-radius: 22px; transition: .2s; }
.y30-api-config .toggle-slider:before { content: ''; position: absolute; height: 16px; width: 16px; left: 3px; bottom: 3px; background: #fff; border-radius: 50%; transition: .2s; }
.y30-api-config .toggle-switch input:checked + .toggle-slider { background: var(--accent, #009faa); }
.y30-api-config .toggle-switch input:checked + .toggle-slider:before { transform: translateX(18px); }
`;