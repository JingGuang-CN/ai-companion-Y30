// Y30 宿主内建 · 提示词整合（PromptStore 管理页面）。
//
// 定位：把 prompt-consolidator 插件的管理 UI 收进宿主内置前端，实现「提示词管理 UI 内置化」。
// 逻辑照搬原插件 renderer.jsx：汇总宿主 PromptStore 全部提示词（用户自有 + 插件只读）、
// 用户提示词增删改/启用停用、插件只读提示词恢复出厂、回收站撤销/清除。
//
// 与插件的差异：
// - 数据与改动全部走宿主原生 core.prompts.* 端点，不依赖提示词插件存在；
// - 视图偏好（标签页 / 是否显示只读）改为 localStorage 持久化，不再调用插件的 view.* 服务；
// - 这是宿主 ES Module（Vite 打包），可用 import，非插件单文件协议。

import React, { useState, useEffect } from "react";
import { rpc } from "../core.js";

const KIND_LABEL = { system: "系统提示词", role: "角色人设", user_template: "用户提示词" };

// 统一解包 core.* 端点返回（含 status/ok|err 包装）。
function unwrap(res, field) {
  if (!res) return null;
  if (res.status === "error") throw new Error(res.message || "宿主调用失败");
  return res[field] !== undefined ? res[field] : res;
}

// 视图偏好（localStorage 持久化，避免依赖插件 view.* 服务）。
const LS_TAB = "y30:pc:active_tab";
const LS_RO = "y30:pc:show_readonly";
function readView() {
  let vt = "all", vr = true;
  try { if (localStorage.getItem(LS_TAB)) vt = localStorage.getItem(LS_TAB); } catch {}
  try { if (localStorage.getItem(LS_RO) !== null) vr = localStorage.getItem(LS_RO) === "1"; } catch {}
  return { active_tab: vt, show_readonly: vr };
}
function writeView(patch) {
  try {
    if (patch.active_tab !== undefined) localStorage.setItem(LS_TAB, patch.active_tab);
    if (patch.show_readonly !== undefined) localStorage.setItem(LS_RO, patch.show_readonly ? "1" : "0");
  } catch {}
}

export default function PromptConsolidatorPage() {
  const [all, setAll] = useState([]);       // 全部提示词（用户 + 插件）
  const [backups, setBackups] = useState([]);
  const [activeTab, setActiveTab] = useState("all");
  const [showReadonly, setShowReadonly] = useState(true);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [msg, setMsg] = useState("");
  // 新增/编辑表单
  const [draftOpen, setDraftOpen] = useState(false);
  const [draft, setDraft] = useState({ id: null, name: "", kind: "user_template", content: "", tags: "" });
  const [editingId, setEditingId] = useState(null);
  const [showBackups, setShowBackups] = useState(false);

  const userPrompts = all.filter((p) => !p.readonly);
  const pluginPrompts = all.filter((p) => p.readonly);

  const showMsg = (text) => { setMsg(text); setTimeout(() => setMsg(""), 2200); };

  useEffect(() => {
    const v = readView();
    setActiveTab(v.active_tab);
    setShowReadonly(v.show_readonly);
    load();
  }, []);

  async function load() {
    setLoading(true); setError("");
    return Promise.all([
      rpc("core.prompts.list_all").then((r) => unwrap(r, "prompts") || []),
      rpc("core.prompts.list_backups").then((r) => unwrap(r, "backups") || []),
    ])
      .then(([prompts, bkups]) => {
        setAll(prompts);
        setBackups(bkups);
      })
      .catch((e) => setError(String((e && e.message) || e)))
      .finally(() => setLoading(false));
  }

  function setTab(tab) {
    setActiveTab(tab);
    writeView({ active_tab: tab });
  }

  function toggleReadonly() {
    const next = !showReadonly;
    setShowReadonly(next);
    writeView({ show_readonly: next });
  }

  function kindOf(p) {
    return p.readonly ? "plugin" : p.kind;
  }

  // 标签页过滤后的列表。
  function filtered() {
    if (activeTab === "all") return all;
    if (activeTab === "plugin") return pluginPrompts;
    return all.filter((p) => kindOf(p) === activeTab);
  }

  // 标签上的数量角标。
  function countOf(tab) {
    if (tab === "all") return all.length;
    if (tab === "plugin") return pluginPrompts.length;
    return all.filter((p) => kindOf(p) === tab).length;
  }

  function openAdd(kind) {
    setEditingId(null);
    setDraft({ id: null, name: "", kind: kind || "user_template", content: "", tags: "" });
    setDraftOpen(true);
  }

  function openEdit(p) {
    setEditingId(p.id);
    setDraft({ id: p.id, name: p.name, kind: p.kind, content: p.content, tags: (p.tags || []).join(", ") });
    setDraftOpen(true);
  }

  async function saveDraft() {
    setError("");
    if (!draft.name.trim() || !draft.content.trim()) { setError("名称与内容不能为空"); return; }
    const tags = draft.tags.split(/[,，;；]/).map((s) => s.trim()).filter(Boolean);
    try {
      if (draft.id) {
        await rpc("core.prompts.update", { id: draft.id, name: draft.name, content: draft.content, tags });
        showMsg("已更新提示词");
      } else {
        await rpc("core.prompts.add", { name: draft.name, kind: draft.kind, content: draft.content, tags });
        showMsg("已新增提示词");
      }
      setDraftOpen(false);
      load();
    } catch (e) { setError(String((e && e.message) || e)); }
  }

  async function removePrompt(p) {
    setError("");
    try {
      await rpc("core.prompts.remove", { id: p.id });
      showMsg("已删除（已存入回收站，可撤销）");
      load();
    } catch (e) { setError(String((e && e.message) || e)); }
  }

  async function togglePrompt(p) {
    setError("");
    try {
      const r = await rpc("core.prompts.toggle", { id: p.id });
      const enabled = r && r.enabled !== undefined ? r.enabled : !p.enabled;
      showMsg(enabled ? "已启用" : "已停用");
      load();
    } catch (e) { setError(String((e && e.message) || e)); }
  }

  async function resetFactory(p) {
    setError("");
    try {
      await rpc("core.prompts.reset_plugin_prompt", { id: p.id });
      showMsg("已恢复出厂内容");
      load();
    } catch (e) { setError(String((e && e.message) || e)); }
  }

  async function restoreBackup(b) {
    setError("");
    try {
      const r = await rpc("core.prompts.restore_backup", { backup_id: b.backup_id });
      showMsg(`已恢复，新 id=${(r && r.id) || ""}`);
      load();
      setShowBackups(false);
    } catch (e) { setError(String((e && e.message) || e)); }
  }

  async function deleteBackup(b) {
    setError("");
    try {
      await rpc("core.prompts.delete_backup", { backup_id: b.backup_id });
      showMsg("已彻底删除该备份");
      load();
    } catch (e) { setError(String((e && e.message) || e)); }
  }

  if (loading) {
    return (<div className="page"><div className="loading"><div className="spinner" />加载中...</div></div>);
  }

  const tabMeta = [
    { id: "all", label: "全部" },
    { id: "system", label: "系统" },
    { id: "role", label: "角色" },
    { id: "user_template", label: "用户模板" },
    { id: "plugin", label: "插件贡献" },
  ];

  return (
    <div className="page" style={{ padding: "12px 16px" }}>
      {error && (
        <div style={{ marginBottom: 12, padding: "8px 12px", background: "var(--danger-bg)", color: "var(--danger)", borderRadius: "var(--radius-sm)", fontSize: 13, display: "flex", alignItems: "center", gap: 8 }}>
          <span style={{ flex: 1 }}>⚠ {error}</span>
          <button className="btn btn-sm" onClick={() => setError("")}>关闭</button>
        </div>
      )}
      {msg && <div className="toast">✓ {msg}</div>}

      {/* 工具栏 */}
      <div style={{ display: "flex", gap: 8, alignItems: "center", marginBottom: 12, flexWrap: "wrap" }}>
        <span style={{ fontSize: 13, fontWeight: 600, color: "var(--text)" }}>提示词整合</span>
        <span style={{ fontSize: 11, color: "var(--text-muted)" }}>
          共 {all.length} 条 · 用户 {userPrompts.length} · 插件 {pluginPrompts.length}
        </span>
        <div style={{ flex: 1 }} />
        <button className="btn btn-sm" onClick={() => setShowBackups(!showBackups)}>
          回收站（{backups.length}）
        </button>
        <button className="btn btn-sm" onClick={() => load()}>刷新</button>
        <label style={{ fontSize: 11, color: "var(--text-secondary)", display: "flex", alignItems: "center", gap: 4, cursor: "pointer" }}>
          <input type="checkbox" checked={showReadonly} onChange={toggleReadonly} /> 显示插件只读
        </label>
        <button className="btn btn-sm btn-primary" style={{ marginLeft: 4 }} onClick={() => openAdd("user_template")}>
          + 新增提示词
        </button>
      </div>

      {/* 标签页 */}
      <div style={{ display: "flex", gap: 6, flexWrap: "wrap", marginBottom: 12 }}>
        {tabMeta.map((t) => (
          <button key={t.id} className="btn btn-sm" onClick={() => setTab(t.id)}
            style={{ borderColor: activeTab === t.id ? "var(--accent)" : "var(--border-strong)", color: activeTab === t.id ? "var(--accent)" : "var(--text-secondary)" }}>
            {t.label}（{countOf(t.id)}）
          </button>
        ))}
      </div>

      {/* 回收站面板 */}
      {showBackups && (
        <div className="section" style={{ marginBottom: 14, border: "1px solid var(--border)", borderRadius: "var(--radius-sm)", padding: 12 }}>
          <h3 style={{ fontSize: 13, marginBottom: 8, color: "var(--text-secondary)" }}>回收站（撤销删除/覆盖）</h3>
          {backups.length === 0 ? (
            <div style={{ fontSize: 12, color: "var(--text-muted)" }}>回收站为空。用户提示词的删除与覆盖会自动备份到这里。</div>
          ) : (
            backups.map((b) => (
              <div key={b.backup_id} style={{ display: "flex", gap: 8, alignItems: "center", padding: "6px 0", borderBottom: "1px solid var(--border)" }}>
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div style={{ fontSize: 12, fontWeight: 600 }}>{b.entry.name}</div>
                  <div style={{ fontSize: 11, color: "var(--text-muted)", overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>
                    [{KIND_LABEL[b.entry.kind] || b.entry.kind}] {b.entry.content}
                  </div>
                </div>
                <button className="btn btn-sm" onClick={() => restoreBackup(b)}>恢复</button>
                <button className="btn btn-sm" style={{ color: "var(--danger)" }} onClick={() => deleteBackup(b)}>清除</button>
              </div>
            ))
          )}
        </div>
      )}

      {/* 新增/编辑表单 */}
      {draftOpen && (
        <div className="section" style={{ marginBottom: 14, border: "1px solid var(--border-accent, var(--border))", borderRadius: "var(--radius-sm)", padding: 12 }}>
          <h3 style={{ fontSize: 13, marginBottom: 8, color: "var(--text-secondary)" }}>
            {draft.id ? "编辑提示词" : "新增提示词"}
          </h3>
          <div style={{ display: "flex", flexDirection: "column", gap: 8 }}>
            <div style={{ display: "flex", gap: 8 }}>
              <input className="input" placeholder="名称" value={draft.name}
                onChange={(e) => setDraft({ ...draft, name: e.target.value })}
                style={{ flex: 1, padding: "6px 8px", border: "1px solid var(--border-strong)", borderRadius: "var(--radius-sm)", background: "var(--bg-input, var(--bg-card))", color: "var(--text)" }} />
              <select className="input" value={draft.kind}
                onChange={(e) => setDraft({ ...draft, kind: e.target.value })}
                style={{ padding: "6px 8px", border: "1px solid var(--border-strong)", borderRadius: "var(--radius-sm)", background: "var(--bg-input, var(--bg-card))", color: "var(--text)" }}>
                <option value="user_template">用户提示词</option>
                <option value="system">系统提示词</option>
                <option value="role">角色人设</option>
              </select>
            </div>
            <textarea className="input" placeholder="提示词内容" rows={5} value={draft.content}
              onChange={(e) => setDraft({ ...draft, content: e.target.value })}
              style={{ padding: "6px 8px", border: "1px solid var(--border-strong)", borderRadius: "var(--radius-sm)", background: "var(--bg-input, var(--bg-card))", color: "var(--text)", resize: "vertical" }} />
            <input className="input" placeholder="标签（逗号分隔，可选）" value={draft.tags}
              onChange={(e) => setDraft({ ...draft, tags: e.target.value })}
              style={{ padding: "6px 8px", border: "1px solid var(--border-strong)", borderRadius: "var(--radius-sm)", background: "var(--bg-input, var(--bg-card))", color: "var(--text)" }} />
            <div style={{ display: "flex", gap: 8, justifyContent: "flex-end" }}>
              <button className="btn btn-sm" onClick={() => setDraftOpen(false)}>取消</button>
              <button className="btn btn-sm btn-primary" onClick={saveDraft}>保存</button>
            </div>
          </div>
        </div>
      )}

      {/* 提示词列表 */}
      <div style={{ display: "flex", flexDirection: "column", gap: 10 }}>
        {filtered().length === 0 && (
          <div style={{ fontSize: 12, color: "var(--text-muted)", padding: 12 }}>该分类暂无提示词。</div>
        )}

        {filtered().map((p) => {
          const isUser = !p.readonly;
          const pluginIdOf = p.plugin_id || "";
          return (
            <div key={p.id} className="section" style={{ border: "1px solid var(--border)", borderRadius: "var(--radius-sm)", padding: 10 }}>
              <div style={{ display: "flex", alignItems: "center", gap: 8, marginBottom: 4 }}>
                <span style={{ fontSize: 11, padding: "1px 6px", borderRadius: 999, background: "var(--accent)", color: "#fff" }}>
                  {KIND_LABEL[p.kind] || p.kind}
                </span>
                {p.readonly ? (
                  <span title="该提示词由插件贡献，受宿主装配管理" style={{ fontSize: 11, color: "var(--text-muted)" }}>🔒 插件贡献</span>
                ) : (
                  <span title="可编辑" style={{ fontSize: 11, color: "var(--text-muted)" }}>{p.enabled ? "● 启用" : "○ 停用"}</span>
                )}
                <span style={{ fontSize: 12, fontWeight: 600, color: "var(--text)", flex: 1, overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap" }}>{p.name}</span>
                {p.readonly && pluginIdOf && <span style={{ fontSize: 11, color: "var(--text-muted)" }}>来源·{pluginIdOf}</span>}
              </div>
              <div style={{ fontSize: 12, color: "var(--text-secondary)", whiteSpace: "pre-wrap", marginBottom: 6, maxHeight: 90, overflowY: "auto" }}>{p.content}</div>
              {(p.tags || []).length > 0 && (
                <div style={{ display: "flex", gap: 4, flexWrap: "wrap", marginBottom: 6 }}>
                  {(p.tags || []).map((t, i) => (
                    <span key={i} style={{ fontSize: 10, padding: "1px 6px", borderRadius: 999, background: "var(--bg-secondary, var(--bg-card))", border: "1px solid var(--border)", color: "var(--text-muted)" }}>#{t}</span>
                  ))}
                </div>
              )}
              <div style={{ display: "flex", gap: 6, justifyContent: "flex-end" }}>
                {isUser ? (
                  <>
                    <button className="btn btn-sm" onClick={() => openEdit(p)}>编辑</button>
                    <button className="btn btn-sm" onClick={() => togglePrompt(p)}>{p.enabled ? "停用" : "启用"}</button>
                    <button className="btn btn-sm" style={{ color: "var(--danger)" }} onClick={() => removePrompt(p)}>删除</button>
                  </>
                ) : (
                  <>
                    <button className="btn btn-sm" title="恢复为该插件在宿主装配时的原始内容" onClick={() => resetFactory(p)}>恢复出厂</button>
                  </>
                )}
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}