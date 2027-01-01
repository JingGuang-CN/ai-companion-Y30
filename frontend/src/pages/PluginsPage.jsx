//! 插件中心页 —— Y20 版式仿照 + Y30 backend 真实数据。
//!
//! 展示：
//! - 插件清单（来自 backend core.plugins.list）
//! - 安装/卸载操作（真实调用 backend）
//! - 插件启停开关（真实调用 backend）
//!
//! 数据来源：backend 真实提供，不伪造。

import React, { useState, useEffect, useRef } from "react";
import { rpc, rpcSoft, isTauri } from "../core.js";
import { open } from "@tauri-apps/plugin-dialog";
import { subscribeTheme, getThemeState, applyTheme, reloadThemes, syncHooks, LAYER_LABELS, setPluginActive } from "../theme.js";
import { clearRemoteRendererCache } from "../remoteRenderer.js";

export default function PluginsPage() {
  const [plugins, setPlugins] = useState([]);
  const [loading, setLoading] = useState(true);
  const [loadingError, setLoadingError] = useState(null);
  const [toast, setToast] = useState("");
  const mounted = useRef(true);
  const [working, setWorking] = useState(false);
  const [installDir, setInstallDir] = useState("");
  const [themeState, setThemeState] = useState(getThemeState);

  const showToast = (msg, ms = 2500) => {
    setTimeout(() => setToast(""), ms);
    setToast(msg);
  };

  useEffect(() => {
    mounted.current = true;
    setLoading(true);
    setLoadingError(null);
    rpcSoft("core.plugins.list", {}, null)
      .then((res) => {
        if (mounted.current) {
          setPlugins(Array.isArray(res?.plugins) ? res.plugins : []);
        }
      })
      .catch((e) => {
        if (mounted.current) {
          setLoadingError(`加载插件清单失败: ${e}`);
        }
      })
      .finally(() => {
        if (mounted.current) setLoading(false);
      });
    rpcSoft("core.plugins.install_dir_path", {}, null)
      .then((res) => {
        if (mounted.current && res?.path) {
          setInstallDir(res.path);
        }
      })
      .catch(() => {});
    return () => { mounted.current = false; };
  }, []);

  useEffect(() => {
    const unsub = subscribeTheme((snap) => setThemeState(snap));
    return () => unsub();
  }, []);

  const notifyPluginsChanged = (pluginId) => {
    window.dispatchEvent(new CustomEvent("y30:plugins-changed", { detail: { plugin_id: pluginId || null } }));
  };

  const applyAppearance = async (id) => {
    const ok = await applyTheme(id);
    if (ok) showToast(ok && id === "default" ? "已恢复默认外观" : "已应用该主题外观");
  };

  const togglePluginTheme = async (pluginId, active) => {
    await setPluginActive(pluginId, active);
    clearRemoteRendererCache();
    showToast(active ? `已启用「${pluginId}」` : `已停用「${pluginId}」`);
  };

  const reloadPlugins = async () => {
    try {
      const res = await rpc("core.plugins.list", {});
      if (mounted.current) {
        setPlugins(Array.isArray(res?.plugins) ? res.plugins : []);
      }
      // 安装后同步 theme/hook/overlay 状态
      await reloadThemes();
      await syncHooks();
    } catch (e) {
      showToast(`刷新失败: ${e}`);
    }
  };

  const togglePlugin = async (p, enabled) => {
    try {
      const res = await rpc("core.plugins.set_enabled", { id: p.id, enabled });
      if (Array.isArray(res?.plugins)) setPlugins(res.plugins);
      // 启停会改变插件 renderer 源码状态，清空远程渲染器缓存，下次打开拉最新源码（热更新）
      clearRemoteRendererCache();
      showToast(`已${enabled ? "启用" : "停用"}「${p.name || p.id}」`);
      notifyPluginsChanged(null);
    } catch (err) {
      showToast(`操作失败: ${err}`);
    }
  };

  const uninstallPlugin = async (p) => {
    if (working) return;
    setWorking(true);
    try {
      await rpc("core.plugins.uninstall", { id: p.id });
      setPlugins((prev) => prev.filter((x) => x.id !== p.id));
      clearRemoteRendererCache();
      showToast(`已卸载「${p.name || p.id}」`);
      notifyPluginsChanged(p.id);
    } catch (err) {
      showToast(`卸载失败: ${err}`);
    } finally {
      setWorking(false);
    }
  };

  // 选择文件夹（仅桌面模式弹系统对话框；浏览器模式交给手动输入）
  const pickDir = async () => {
    if (!isTauri()) return;
    try {
      const selected = await open({ directory: true, multiple: false });
      if (selected && !working) {
        const dir = Array.isArray(selected) ? selected[0] : selected;
        setInstallDir(dir);
        // 选完直接安装，符合「点安装文件夹→弹窗→装」的预期
        await doInstall(dir);
      }
    } catch (e) {
      console.warn("[PluginsPage] 文件夹选择失败:", e);
      showToast(`文件夹选择失败: ${e}`);
    }
  };

  // 执行真实安装
  const doInstall = async (dir) => {
    if (!dir || working) return;
    setWorking(true);
    try {
      await rpc("core.plugins.install_dir", { dir });
      await reloadPlugins();
      setInstallDir("");
      showToast(`已从目录安装插件: ${dir}`);
      // 通知 App.jsx 刷新顶部菜单（宿主未向 Webview 派发此事件，需前端手动通知）
      notifyPluginsChanged(null);
    } catch (err) {
      showToast(`安装失败: ${err}`, 4000);
    } finally {
      setWorking(false);
    }
  };

  // 顶栏「安装文件夹」：总入口。桌面模式→弹选择框并直接安装；否则提示手动输入
  const handleInstallDir = async () => {
    if (working) return;
    if (isTauri()) {
      await pickDir();
    } else {
      if (installDir) await doInstall(installDir);
    }
  };

  const openPluginDir = async () => {
    try {
      await rpc("core.plugins.open_dir", {});
      showToast(`已打开插件文件夹`);
    } catch (err) {
      showToast(`打开失败: ${err}`);
    }
  };

  const tauri = isTauri();

  return (
    <div className="page">
      <div className="page-header">
        <h2>插件管理</h2>
        <div className="page-header-actions">
          <button className="btn btn-sm" onClick={reloadPlugins} title="重新加载">
            刷新
          </button>
          <button
            className="btn btn-sm"
            disabled={working}
            onClick={handleInstallDir}
            title="从本地目录安装插件（需包含 plugin.json）"
          >
            安装文件夹
          </button>
          <button
            className="btn btn-sm"
            onClick={openPluginDir}
            title="在文件管理器中打开插件所在文件夹"
          >
            插件文件夹
          </button>
        </div>
      </div>

      <div className="page-content">
        <div className="section-desc">
          Y30 采用「一切皆插件」架构：核心仅内置系统 / 设置 / 插件 / 关于，其余能力由插件扩展。
          这里管理插件的启用、停用与安装；插件具体运行逻辑由宿主运行时（Sidecar）加载。
          甚至「外观主题」本身也是插件——在下方装上某个主题插件，即可切换到该 UI 风格。
          支持「多层膜」混搭：不同 UI 层次（色彩/按钮/对话框等）可独立选择不同主题。
        </div>

        {/* 外观主题：UI 即插件（独立膜） */}
        {themeState.themes.length > 1 && (
          <div className="section" style={{ marginTop: 16 }}>
            <h3>外观主题（独立膜）</h3>
            <div className="section-desc" style={{ marginBottom: 8 }}>每个主题插件贡献一个独立膜，启用即叠加，停用即揭膜。</div>
            <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
              {themeState.themes.map((t) => {
                if (t.builtin) return null;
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
                      onClick={() => togglePluginTheme(t.plugin_id, true)}
                    >
                      {isActive ? "已启用" : "启用"}
                    </button>
                  </div>
                );
              })}
            </div>
          </div>
        )}

        {/* 快速安装 */}
        <div className="section" style={{ marginTop: 16 }}>
          <h3>快速安装</h3>
          <div style={{ display: "flex", gap: 8, alignItems: "center", flexWrap: "wrap" }}>
            <button
              className="btn btn-sm btn-primary"
              onClick={handleInstallDir}
              disabled={working}
              title={tauri ? "打开系统文件夹选择对话框，选中的插件目录将直接安装" : "在下方输入插件目录路径后点击安装"}
            >
              {working ? "安装中..." : tauri ? "选择文件夹并安装" : "安装"}
            </button>
            {!tauri && (
              <>
                <input
                  type="text"
                  placeholder="输入插件目录路径..."
                  value={installDir}
                  onChange={(e) => setInstallDir(e.target.value)}
                  style={{ flex: 1, minWidth: 200, padding: "6px 10px", borderRadius: "var(--radius-sm)", border: "1px solid var(--border-strong)", background: "var(--bg-input)", color: "var(--text)" }}
                />
                <button
                  className="btn btn-sm"
                  onClick={() => doInstall(installDir)}
                  disabled={working || !installDir}
                >
                  确认安装
                </button>
              </>
            )}
          </div>
          <p className="muted" style={{ fontSize: 12, marginTop: 8 }}>
            插件目录需包含 <code>plugin.json</code> 清单文件。{tauri ? "点击上方按钮选择插件所在文件夹，选中即自动安装。" : ""}
          </p>
        </div>

        {loading ? (
          <div className="loading"><div className="spinner" />加载中...</div>
        ) : loadingError ? (
          <div className="empty-state">
            <div className="icon">⚠</div>
            <div className="text">加载插件清单失败</div>
            <div className="empty-hint">{loadingError}</div>
            <button className="btn btn-sm" onClick={reloadPlugins}>重试</button>
          </div>
        ) : plugins.length === 0 ? (
          <div className="empty-state">
            <div className="icon">▦</div>
            <div className="text">暂无插件</div>
            <div className="empty-hint">
              当前插件目录为空。你可以通过「选择文件夹」添加插件。
              插件目录：{installDir || "（未设置）"}
            </div>
          </div>
        ) : (
          <div className="plugin-list">
            {plugins.map((p) => (
              <div key={p.id} className={`plugin-card ${!p.enabled ? "disabled" : ""}`}>
                <div className="plugin-body">
                  <div className="plugin-icon">
                    <span className="plugin-icon-glyph">▦</span>
                  </div>
                  <div className="plugin-info">
                    <div className="plugin-name">
                      {p.name || p.id}
                      <span className="plugin-version">v{p.version}</span>
                      {p.bundled ? (
                        <span className="tag tag-bundled">内置</span>
                      ) : (
                        <span className="tag tag-user">用户安装</span>
                      )}
                      {p.kind && <span className="tag tag-kind">{p.kind}</span>}
                    </div>
                    {p.description && <div className="plugin-desc">{p.description}</div>}
                    {p.author && (
                      <div className="plugin-meta">
                        <span className="plugin-id">{p.id}</span>
                        <span>· {p.author}</span>
                        {p.depends?.length > 0 && <span>· 依赖: {p.depends.join(", ")}</span>}
                      </div>
                    )}
                    {/* 显示运行时信息 */}
                    {p.runtime && (
                      <div className="plugin-meta">
                        <span className="tag tag-runtime">运行时: {p.runtime.command || "未知"}</span>
                        {p.runtime.args?.length > 0 && (
                          <span>· 参数: {p.runtime.args.join(" ")}</span>
                        )}
                      </div>
                    )}
                    {/* 显示服务声明 */}
                    {p.provides?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-service">服务</span>
                        {p.provides.map((svc, idx) => (
                          <span key={idx} className="tag tag-service-item">
                            {svc.name}{svc.version ? `@${svc.version}` : ""}
                          </span>
                        ))}
                      </div>
                    )}
                    {/* 显示事件订阅 */}
                    {p.subscribes?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-event">事件</span>
                        {p.subscribes.map((sub, idx) => (
                          <span key={idx} className="tag tag-event-item">
                            {sub.topic}{sub.method ? `→${sub.method}` : ""}
                          </span>
                        ))}
                      </div>
                    )}
                    {/* 显示解析规则 */}
                    {p.parses?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-parser">解析</span>
                        {p.parses.map((parse, idx) => (
                          <span key={idx} className="tag tag-parser-item">
                            {parse.name || parse.id}
                          </span>
                        ))}
                      </div>
                    )}
                    {/* 显示提示词 */}
                    {p.prompts?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-prompt">提示词</span>
                        <span>{p.prompts.length} 条</span>
                      </div>
                    )}
                    {/* 显示 UI 配置 */}
                    {p.ui && (
                      <div className="plugin-meta">
                        <span className="tag tag-ui">UI</span>
                        {p.ui.slots?.length > 0 && (
                          <span>· 槽位: {p.ui.slots.join(", ")}</span>
                        )}
                        {p.ui.entries?.length > 0 && (
                          <span>· 条目: {p.ui.entries.length}</span>
                        )}
                      </div>
                    )}
                    {/* 显示权限 */}
                    {p.permissions?.length > 0 && (
                      <div className="plugin-meta">
                        <span className="tag tag-perm">权限</span>
                        {p.permissions.map((perm, idx) => (
                          <span key={idx} className="tag tag-perm-item">
                            {typeof perm === 'string' ? perm : perm.type || JSON.stringify(perm)}
                          </span>
                        ))}
                      </div>
                    )}
                    {/* 显示安装路径 */}
                    {p.path && (
                      <div className="plugin-meta">
                        <span className="plugin-path" title={p.path}>{p.path}</span>
                      </div>
                    )}
                  </div>
                </div>
                <div className="plugin-actions">
                  {!p.bundled && (
                    <button
                      className="btn btn-sm btn-danger"
                      onClick={() => uninstallPlugin(p)}
                      disabled={working}
                      title="卸载该插件（连同插件目录一起删除）"
                    >
                      卸载
                    </button>
                  )}
                  <label className="toggle-switch" title={p.enabled ? "点击停用" : "点击启用"}>
                    <input
                      type="checkbox"
                      checked={p.enabled}
                      onChange={(e) => togglePlugin(p, e.target.checked)}
                      disabled={working}
                    />
                    <span className="toggle-slider" />
                  </label>
                </div>
              </div>
            ))}
          </div>
        )}

        {toast && <div className="toast">{toast}</div>}
      </div>
    </div>
  );
}
