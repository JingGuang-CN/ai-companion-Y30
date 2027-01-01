//! 设置页 —— Y30 backend 真实数据填充。
//!
//! 展示：
//! - 日志查看（来源筛选/导出/清除）

import React, { useState, useEffect, useRef } from "react";
import { rpc, rpcSoft } from "../core.js";
import { subscribeTheme, getThemeState, applyTheme, setPluginActive, getThemesByLayer, getLayerList, getActivePluginList } from "../theme.js";
import { clearRemoteRendererCache } from "../remoteRenderer.js";
import ApiConfigSection from "./ApiConfigSection.jsx";

const LAYER_LABELS = {
  default: "整体风格",
  colors: "色彩",
  buttons: "按钮",
  chat: "对话框",
  wallpaper: "壁纸",
  layout: "布局",
};

export default function SettingsPage() {
  const [toast, setToast] = useState("");
  const [logs, setLogs] = useState([]);
  const [logLoading, setLogLoading] = useState(false);
  const [logLevel, setLogLevel] = useState("");
  const [logSource, setLogSource] = useState("");
  const [themeState, setThemeState] = useState(getThemeState);
  const [mode, setMode] = useState(() =>
    document.documentElement.getAttribute("data-theme") === "dark" ? "dark" : "light"
  );
  const [layerOptions, setLayerOptions] = useState({});
  const [availableLayers, setAvailableLayers] = useState([]);
  const mounted = useRef(true);
  const toastTimer = useRef(null);
  const logEndRef = useRef(null);
  const logViewerRef = useRef(null);
  const userScrolledUp = useRef(false);
  const isFirstLoad = useRef(true);
  // 插件配置区：可配置插件清单 + 每插件命名空间编辑副本 + 持久化状态
  const [cfgPlugins, setCfgPlugins] = useState([]);
  const [cfgEdits, setCfgEdits] = useState({});
  const [cfgSaving, setCfgSaving] = useState({});

  const showToast = (msg, ms = 2000) => {
    if (toastTimer.current) clearTimeout(toastTimer.current);
    setToast(msg);
    toastTimer.current = setTimeout(() => setToast(""), ms);
  };

  useEffect(() => {
    mounted.current = true;
    fetchLogs("system");
    return () => {
      mounted.current = false;
      if (toastTimer.current) clearTimeout(toastTimer.current);
    };
  }, []);

  // 订阅外观主题状态（主题插件安装/切换时同步）
  useEffect(() => {
    const unsub = subscribeTheme((snap) => setThemeState(snap));
    return () => unsub();
  }, []);

  // 加载 layer 列表（用于描述信息）
  useEffect(() => {
    const load = async () => {
      const layers = await getLayerList();
      setAvailableLayers(layers);
    };
    load();
  }, []);

  const handlePluginToggle = async (pluginId, active) => {
    await setPluginActive(pluginId, active);
    clearRemoteRendererCache();
    showToast(active ? `已启用「${pluginId}」` : `已停用「${pluginId}」`);
  };

  const setModeHandler = (m) => {
    setMode(m);
    document.documentElement.setAttribute("data-theme", m);
    try { localStorage.setItem("y30-theme", m); } catch {}
  };

  const applyAppearance = async (id) => {
    const ok = await applyTheme(id);
    if (ok) showToast(ok && id === "default" ? "已恢复默认外观" : "外观已切换");
  };

  // 加载可配置插件（manifest 声明了 config 对象）并读取其命名空间持久值
  useEffect(() => {
    let alive = true;
    const load = async () => {
      const res = await rpcSoft("core.plugins.list", {}, null)
        .catch(() => null);
      const plugins = Array.isArray(res?.plugins) ? res.plugins : [];
      const configurable = plugins.filter((p) => p.config && typeof p.config === "object" && !Array.isArray(p.config));
      setCfgPlugins(configurable);
      const nextEdits = {};
      for (const p of configurable) {
        const nsRes = await rpcSoft("core.config.ns.get", { plugin_id: p.id }, null)
          .catch(() => null);
        const persisted = (nsRes && nsRes.namespace && nsRes.namespace.config)
          ? nsRes.namespace.config
          : {};
        // 合并：默认值 + 持久值覆盖，缺省的键补默认
        const merged = { ...p.config };
        for (const k of Object.keys(persisted)) merged[k] = persisted[k];
        nextEdits[p.id] = merged;
      }
      if (alive) setCfgEdits(nextEdits);
    };
    load();
    return () => { alive = false; };
  }, []);

  const setCfgKey = (pluginId, key, value) => {
    setCfgEdits((prev) => ({
      ...prev,
      [pluginId]: { ...(prev[pluginId] || {}), [key]: value },
    }));
  };

  const savePluginConfig = async (pluginId) => {
    const edits = cfgEdits[pluginId] || {};
    const SAVE_TIMEOUT = 5000; // 5 秒超时
    setCfgSaving((s) => ({ ...s, [pluginId]: true }));

    try {
      // ── 步骤1：保存（带超时）────────────────────────────────────────────
      const savePromise = rpc("core.config.ns.set", { plugin_id: pluginId, ...edits });
      const timeoutPromise = new Promise((_, reject) =>
        setTimeout(() => reject(new Error("TIMEOUT")), SAVE_TIMEOUT)
      );
      const saveResult = await Promise.race([savePromise, timeoutPromise]);

      if (saveResult?.saved !== true) {
        // 保存链路返回异常（未返回 saved=true）
        setCfgSaving((s) => ({ ...s, [pluginId]: false }));
        showToast(`保存失败 (ERR_SAVE_LINK): 保存链路返回异常`);
        return;
      }

      // ── 步骤2：验返（读取并比对）────────────────────────────────────────
      const getPromise = rpc("core.config.ns.get", { plugin_id: pluginId });
      const verifyResult = await Promise.race([getPromise, timeoutPromise]);

      const persistedConfig = verifyResult?.namespace?.config || {};

      // 逐键比对：前端编辑值 vs 后端持久值
      let mismatch = false;
      for (const [key, value] of Object.entries(edits)) {
        if (JSON.stringify(persistedConfig[key]) !== JSON.stringify(value)) {
          mismatch = true;
          break;
        }
      }

      setCfgSaving((s) => ({ ...s, [pluginId]: false }));

      if (mismatch) {
        // 验返失败：内容不相符
        showToast(`保存失败 (ERR_VERIFY_MISMATCH): 验返内容不一致`);
      } else {
        // 验返成功
        showToast(`保存成功 (OK_SAVED)`);
      }
    } catch (e) {
      setCfgSaving((s) => ({ ...s, [pluginId]: false }));
      if (e?.message === "TIMEOUT" || String(e).includes("TIMEOUT")) {
        showToast(`超时 (ERR_TIMEOUT): 操作超过 ${SAVE_TIMEOUT / 1000} 秒`);
      } else {
        showToast(`保存失败 (ERR_SAVE): ${e}`);
      }
    }
  };

  // 渲染单个配置项：boolean → 开关，number → 数字输入，字符串 → 文本输入，其它 → JSON 文本框
  const renderCfgField = (pluginId, key, value) => {
    if (typeof value === "boolean") {
      return (
        <input
          type="checkbox"
          checked={value}
          onChange={(e) => setCfgKey(pluginId, key, e.target.checked)}
          style={{ width: 18, height: 18, accentColor: "var(--accent)" }}
        />
      );
    }
    if (typeof value === "number") {
      return (
        <input
          type="number"
          step="any"
          value={Number.isFinite(value) ? value : ""}
          onChange={(e) => setCfgKey(pluginId, key, e.target.value === "" ? 0 : Number(e.target.value))}
          style={{ width: 160, padding: "4px 8px", borderRadius: "var(--radius-sm)", border: "1px solid var(--border-strong)", background: "var(--bg-input)", color: "var(--text)" }}
        />
      );
    }
    if (typeof value === "string") {
      return (
        <input
          type="text"
          value={value}
          onChange={(e) => setCfgKey(pluginId, key, e.target.value)}
          style={{ minWidth: 220, padding: "4px 8px", borderRadius: "var(--radius-sm)", border: "1px solid var(--border-strong)", background: "var(--bg-input)", color: "var(--text)" }}
        />
      );
    }
    // 对象/数组等：JSON 文本框
    return (
      <textarea
        rows={2}
        value={typeof value === "string" ? value : JSON.stringify(value, null, 2)}
        onChange={(e) => {
          try { setCfgKey(pluginId, key, JSON.parse(e.target.value)); }
          catch { /* 中间态非法 JSON 不写入，保持原值 */ }
        }}
        style={{ minWidth: 220, fontFamily: "monospace", fontSize: 12, padding: "4px 8px", borderRadius: "var(--radius-sm)", border: "1px solid var(--border-strong)", background: "var(--bg-input)", color: "var(--text)" }}
      />
    );
  };

  useEffect(() => {
    const el = logViewerRef.current;
    if (!el) return;
    const onScroll = () => {
      userScrolledUp.current = el.scrollHeight - el.scrollTop - el.clientHeight > 80;
    };
    el.addEventListener("scroll", onScroll, { passive: true });
    return () => el.removeEventListener("scroll", onScroll);
  }, []);

  useEffect(() => {
    if (isFirstLoad.current || !userScrolledUp.current) {
      setTimeout(() => {
        logEndRef.current?.scrollIntoView({ behavior: "smooth" });
      }, 50);
    }
    isFirstLoad.current = false;
  }, [logs]);

  const fetchLogs = async (source = logSource) => {
    setLogLoading(true);
    try {
      const res = await rpc("core.log.list", {
        limit: 200,
        offset: 0,
        ...(logLevel ? { level: logLevel } : {}),
        ...(source ? { source } : {}),
      });
      setLogs(Array.isArray(res?.entries) ? res.entries : []);
    } catch (e) {
      showToast(`加载日志失败: ${e}`);
    } finally {
      setLogLoading(false);
    }
  };

  const handleLoadLogs = async () => {
    userScrolledUp.current = false;
    isFirstLoad.current = true;
    await fetchLogs(logSource || "system");
  };

  const handleSourceChange = (e) => {
    const v = e.target.value;
    setLogSource(v);
    userScrolledUp.current = false;
    isFirstLoad.current = true;
    fetchLogs(v);
  };

  const handleExportLogs = async () => {
    try {
      const res = await rpc("core.log.export", { limit: 1000 });
      const content = res?.content || "";
      const blob = new Blob([content], { type: "text/plain" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = `y30-log-${new Date().toISOString().slice(0, 10)}.txt`;
      a.click();
      URL.revokeObjectURL(url);
      showToast("日志已导出");
    } catch (e) {
      showToast(`导出失败: ${e}`);
    }
  };

  const handleClearLogs = async () => {
    try {
      await rpc("core.log.clear", {});
      setLogs([]);
      showToast("日志已清空");
    } catch (e) {
      showToast(`清空失败: ${e}`);
    }
  };

  return (
    <div className="page">
      <div className="page-header">
        <h2>设置</h2>
      </div>
      <div className="page-content">
        {toast && <div className="toast">{toast}</div>}

        {/* 外观：明暗模式 + 分层主题 */}
        <div className="section">
          <h3>外观</h3>
          <div className="card">
            <div className="card-row">
              <h3>显示模式</h3>
              <div style={{ display: "flex", gap: 8 }}>
                <button
                  className={`btn btn-sm ${mode === "light" ? "btn-primary" : ""}`}
                  onClick={() => setModeHandler("light")}
                >
                  浅色
                </button>
                <button
                  className={`btn btn-sm ${mode === "dark" ? "btn-primary" : ""}`}
                  onClick={() => setModeHandler("dark")}
                >
                  深色
                </button>
              </div>
            </div>
            <div className="section-desc" style={{ marginBottom: 0 }}>
              明暗模式决定底色明暗；外观主题采用「插件独立膜」架构——每个主题插件贡献一个独立膜，卸载 = 揭膜，天然支持混搭。
            </div>
          </div>

          {/* 插件独立膜：启用/停用 */}
          <div className="card">
            <div className="card-row">
              <h3>外观插件（独立膜）</h3>
              <span className="muted">{themeState.themes.filter(t => !t.builtin).length} 个可用</span>
            </div>
            <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
              {themeState.themes.filter(t => !t.builtin).map((t) => {
                const isActive = themeState.activePlugins && themeState.activePlugins.includes(t.plugin_id);
                return (
                  <div
                    key={t.id}
                    style={{
                      display: "flex",
                      alignItems: "center",
                      justifyContent: "space-between",
                      gap: 12,
                      padding: "10px 14px",
                      background: "var(--bg-elevated, var(--bg-card))",
                      border: "1px solid var(--border)",
                      borderRadius: "var(--radius)",
                    }}
                  >
                    <div style={{ minWidth: 0 }}>
                      <div style={{ fontSize: 14, fontWeight: 600, color: "var(--text)" }}>
                        {t.name}
                        {isActive && (
                          <span className="badge on" style={{ marginLeft: 8 }}>启用</span>
                        )}
                        <span className="tag" style={{ marginLeft: 8 }}>{LAYER_LABELS[t.layer] || t.layer}</span>
                        {t.order !== 0 && (
                          <span className="tag" style={{ marginLeft: 4, opacity: 0.7 }}>order:{t.order}</span>
                        )}
                      </div>
                      {t.description && (
                        <div className="muted" style={{ fontSize: 12, marginTop: 2 }}>{t.description}</div>
                      )}
                    </div>
                    <button
                      className="btn btn-sm"
                      disabled={isActive}
                      onClick={() => handlePluginToggle(t.plugin_id, true)}
                    >
                      {isActive ? "已启用" : "启用"}
                    </button>
                  </div>
                );
              })}
            </div>
          </div>
        </div>

        {/* API 通道配置（宿主内置，替代 api-config 插件 UI） */}
        <div className="section">
          <h3>API 配置</h3>
          <div className="section-desc" style={{ marginBottom: 12 }}>
            AI 对话通道的 API 对接集中管理：多上游降级 + 备用 Key 轮换。此界面为宿主内置，不依赖 api-config 插件。
          </div>
          <ApiConfigSection />
        </div>

        {/* 插件配置：插件命名空间（读默认+持久值→编辑→保存） */}
        <div className="section">
          <h3>插件配置</h3>
          {cfgPlugins.length === 0 ? (
            <div className="card">
              <div className="muted" style={{ fontSize: 13 }}>
                暂无可配置插件。插件在 manifest 里声明 <code>config</code> 对象后，这里即为它提供独立的配置编辑器。
              </div>
            </div>
          ) : (
            cfgPlugins.map((p) => {
              const edits = cfgEdits[p.id] || {};
              const keys = Object.keys(edits);
              return (
                <div key={p.id} className="card">
                  <div className="card-row">
                    <h3 style={{ fontSize: 14 }}>
                      {p.name || p.id}
                      <span className="tag" style={{ marginLeft: 8 }}>{p.kind || "unknown"}</span>
                      <span className="tag" style={{ marginLeft: 4, opacity: 0.7 }}>{p.version || ""}</span>
                    </h3>
                    <button
                      className="btn btn-sm"
                      disabled={cfgSaving[p.id]}
                      onClick={() => savePluginConfig(p.id)}
                    >
                      {cfgSaving[p.id] ? "保存中..." : "保存配置"}
                    </button>
                  </div>
                  {p.description && (
                    <div className="muted" style={{ fontSize: 12, marginBottom: 10 }}>{p.description}</div>
                  )}
                  <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
                    {keys.map((k) => (
                      <div key={k} style={{ display: "flex", alignItems: "center", gap: 12 }}>
                        <label
                          title="键名"
                          style={{ minWidth: 120, fontSize: 13, color: "var(--text)", fontWeight: 500 }}
                        >
                          {k}
                        </label>
                        {renderCfgField(p.id, k, edits[k])}
                      </div>
                    ))}
                  </div>
                  <div className="section-desc" style={{ marginBottom: 0, marginTop: 10 }}>
                    配置隔离存储在 <code>plugins.{p.id}</code>，可跨重启持久化；插件可在运行时装在宿主命令读取。
                  </div>
                </div>
              );
            })
          )}
        </div>

        {/* 日志 */}
        <div className="section">
          <h3>日志</h3>
          <div style={{ display: "flex", gap: 8, flexWrap: "wrap", marginBottom: 12 }}>
            <select
              value={logSource}
              onChange={handleSourceChange}
              style={{ padding: "4px 8px", borderRadius: "var(--radius-sm)", border: "1px solid var(--border-strong)", background: "var(--bg-input)", color: "var(--text)" }}
            >
              <option value="">全部来源</option>
              <option value="system">system</option>
              <option value="rpc">rpc</option>
            </select>
            <select
              value={logLevel}
              onChange={(e) => { setLogLevel(e.target.value); isFirstLoad.current = true; }}
              style={{ padding: "4px 8px", borderRadius: "var(--radius-sm)", border: "1px solid var(--border-strong)", background: "var(--bg-input)", color: "var(--text)" }}
            >
              <option value="">所有级别</option>
              <option value="INFO">INFO</option>
              <option value="WARN">WARN</option>
              <option value="ERROR">ERROR</option>
            </select>
            <button className="btn btn-sm" onClick={handleLoadLogs} disabled={logLoading}>
              {logLoading ? "加载中..." : "加载"}
            </button>
            <button className="btn btn-sm" onClick={handleExportLogs}>
              导出
            </button>
            <button className="btn btn-sm btn-danger" onClick={handleClearLogs}>
              清空
            </button>
            <span className="muted" style={{ fontSize: 12, alignSelf: "center" }}>{logs.length} 条记录</span>
          </div>
          <div
            ref={logViewerRef}
            style={{ maxHeight: 400, overflowY: "auto", border: "1px solid var(--border)", borderRadius: "var(--radius-sm)", background: "var(--bg-elevated)" }}
          >
            {logs.length > 0 ? (
              logs.map((entry, i) => (
                <div
                  key={i}
                  style={{ padding: "4px 8px", borderBottom: "1px solid var(--border)", color: entry.level === "ERROR" ? "var(--danger)" : entry.level === "WARN" ? "var(--warning)" : "var(--text)", fontSize: 12, fontFamily: "monospace" }}
                >
                  [{entry.timestamp}] [{entry.level}] [{entry.source}] {entry.message}
                </div>
              ))
            ) : (
              <div className="muted" style={{ padding: 12, fontSize: 12 }}>暂无日志</div>
            )}
            <div ref={logEndRef} />
          </div>
        </div>
      </div>
    </div>
  );
}
