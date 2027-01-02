import React, { useState, useEffect } from 'react'
import { rpc } from '../core.js'

const KIND_LABEL = { system: '系统提示词', role: '角色人设', user_template: '用户提示词' }

function unwrap(response, field) {
  if (!response) return null
  if (response.status === 'error') throw new Error(response.message || '宿主调用失败')
  return response[field] !== undefined ? response[field] : response
}

const TAB_STORAGE_KEY = 'yoruprism:pc:active_tab'
const READONLY_STORAGE_KEY = 'yoruprism:pc:show_readonly'
function readViewPreferences() {
  let activeTab = 'all'
  let showReadonly = true
  try {
    if (localStorage.getItem(TAB_STORAGE_KEY)) activeTab = localStorage.getItem(TAB_STORAGE_KEY)
  } catch {}
  try {
    if (localStorage.getItem(READONLY_STORAGE_KEY) !== null)
      showReadonly = localStorage.getItem(READONLY_STORAGE_KEY) === '1'
  } catch {}
  return { active_tab: activeTab, show_readonly: showReadonly }
}
function writeViewPreferences(preferences) {
  try {
    if (preferences.active_tab !== undefined)
      localStorage.setItem(TAB_STORAGE_KEY, preferences.active_tab)
    if (preferences.show_readonly !== undefined)
      localStorage.setItem(READONLY_STORAGE_KEY, preferences.show_readonly ? '1' : '0')
  } catch {}
}

export default function PromptConsolidatorPage() {
  const [allPrompts, setAllPrompts] = useState([])
  const [backups, setBackups] = useState([])
  const [activeTab, setActiveTab] = useState('all')
  const [showReadonly, setShowReadonly] = useState(true)
  const [loading, setLoading] = useState(true)
  const [error, setError] = useState('')
  const [notice, setNotice] = useState('')
  const [draftOpen, setDraftOpen] = useState(false)
  const [draft, setDraft] = useState({
    id: null,
    name: '',
    kind: 'user_template',
    content: '',
    tags: '',
  })
  const [editingId, setEditingId] = useState(null)
  const [showBackups, setShowBackups] = useState(false)

  const userPrompts = allPrompts.filter((prompt) => !prompt.readonly)
  const pluginPrompts = allPrompts.filter((prompt) => prompt.readonly)

  const showNotice = (text) => {
    setNotice(text)
    setTimeout(() => setNotice(''), 2200)
  }

  useEffect(() => {
    const preferences = readViewPreferences()
    setActiveTab(preferences.active_tab)
    setShowReadonly(preferences.show_readonly)
    load()
  }, [])

  async function load() {
    setLoading(true)
    setError('')
    return Promise.all([
      rpc('core.prompts.list_all').then((response) => unwrap(response, 'prompts') || []),
      rpc('core.prompts.list_backups').then((response) => unwrap(response, 'backups') || []),
    ])
      .then(([prompts, backupList]) => {
        setAllPrompts(prompts)
        setBackups(backupList)
      })
      .catch((loadError) => setError(String((loadError && loadError.message) || loadError)))
      .finally(() => setLoading(false))
  }

  function setTab(tab) {
    setActiveTab(tab)
    writeViewPreferences({ active_tab: tab })
  }

  function toggleReadonly() {
    const nextValue = !showReadonly
    setShowReadonly(nextValue)
    writeViewPreferences({ show_readonly: nextValue })
  }

  function kindOf(prompt) {
    return prompt.readonly ? 'plugin' : prompt.kind
  }

  function filtered() {
    if (activeTab === 'all') return allPrompts
    if (activeTab === 'plugin') return pluginPrompts
    return allPrompts.filter((prompt) => kindOf(prompt) === activeTab)
  }

  function countOf(tab) {
    if (tab === 'all') return allPrompts.length
    if (tab === 'plugin') return pluginPrompts.length
    return allPrompts.filter((prompt) => kindOf(prompt) === tab).length
  }

  function openAdd(kind) {
    setEditingId(null)
    setDraft({ id: null, name: '', kind: kind || 'user_template', content: '', tags: '' })
    setDraftOpen(true)
  }

  function openEdit(prompt) {
    setEditingId(prompt.id)
    setDraft({
      id: prompt.id,
      name: prompt.name,
      kind: prompt.kind,
      content: prompt.content,
      tags: (prompt.tags || []).join(', '),
    })
    setDraftOpen(true)
  }

  async function saveDraft() {
    setError('')
    if (!draft.name.trim() || !draft.content.trim()) {
      setError('名称与内容不能为空')
      return
    }
    const tags = draft.tags
      .split(/[,，;；]/)
      .map((part) => part.trim())
      .filter(Boolean)
    try {
      if (draft.id) {
        await rpc('core.prompts.update', {
          id: draft.id,
          name: draft.name,
          content: draft.content,
          tags,
        })
        showNotice('已更新提示词')
      } else {
        await rpc('core.prompts.add', {
          name: draft.name,
          kind: draft.kind,
          content: draft.content,
          tags,
        })
        showNotice('已新增提示词')
      }
      setDraftOpen(false)
      load()
    } catch (saveError) {
      setError(String((saveError && saveError.message) || saveError))
    }
  }

  async function removePrompt(prompt) {
    setError('')
    try {
      await rpc('core.prompts.remove', { id: prompt.id })
      showNotice('已删除（已存入回收站，可撤销）')
      load()
    } catch (removeError) {
      setError(String((removeError && removeError.message) || removeError))
    }
  }

  async function togglePrompt(prompt) {
    setError('')
    try {
      const response = await rpc('core.prompts.toggle', { id: prompt.id })
      const enabled =
        response && response.enabled !== undefined ? response.enabled : !prompt.enabled
      showNotice(enabled ? '已启用' : '已停用')
      load()
    } catch (toggleError) {
      setError(String((toggleError && toggleError.message) || toggleError))
    }
  }

  async function resetFactory(prompt) {
    setError('')
    try {
      await rpc('core.prompts.reset_plugin_prompt', { id: prompt.id })
      showNotice('已恢复出厂内容')
      load()
    } catch (resetError) {
      setError(String((resetError && resetError.message) || resetError))
    }
  }

  async function restoreBackup(backup) {
    setError('')
    try {
      const response = await rpc('core.prompts.restore_backup', {
        backup_id: backup.backup_id,
      })
      showNotice(`已恢复，新 id=${(response && response.id) || ''}`)
      load()
      setShowBackups(false)
    } catch (restoreError) {
      setError(String((restoreError && restoreError.message) || restoreError))
    }
  }

  async function deleteBackup(backup) {
    setError('')
    try {
      await rpc('core.prompts.delete_backup', { backup_id: backup.backup_id })
      showNotice('已彻底删除该备份')
      load()
    } catch (deleteError) {
      setError(String((deleteError && deleteError.message) || deleteError))
    }
  }

  if (loading) {
    return (
      <div className="page">
        <div className="loading">
          <div className="spinner" />
          加载中...
        </div>
      </div>
    )
  }

  const tabMeta = [
    { id: 'all', label: '全部' },
    { id: 'system', label: '系统' },
    { id: 'role', label: '角色' },
    { id: 'user_template', label: '用户模板' },
    { id: 'plugin', label: '插件贡献' },
  ]

  return (
    <div className="page" style={{ padding: '12px 16px' }}>
      {error && (
        <div
          style={{
            marginBottom: 12,
            padding: '8px 12px',
            background: 'var(--danger-bg)',
            color: 'var(--danger)',
            borderRadius: 'var(--radius-sm)',
            fontSize: 13,
            display: 'flex',
            alignItems: 'center',
            gap: 8,
          }}
        >
          <span style={{ flex: 1 }}>⚠ {error}</span>
          <button className="btn btn-sm" onClick={() => setError('')}>
            关闭
          </button>
        </div>
      )}
      {notice && <div className="toast">✓ {notice}</div>}

      <div
        style={{
          display: 'flex',
          gap: 8,
          alignItems: 'center',
          marginBottom: 12,
          flexWrap: 'wrap',
        }}
      >
        <span style={{ fontSize: 13, fontWeight: 600, color: 'var(--text)' }}>提示词整合</span>
        <span style={{ fontSize: 11, color: 'var(--text-muted)' }}>
          共 {allPrompts.length} 条 · 用户 {userPrompts.length} · 插件 {pluginPrompts.length}
        </span>
        <div style={{ flex: 1 }} />
        <button className="btn btn-sm" onClick={() => setShowBackups(!showBackups)}>
          回收站（{backups.length}）
        </button>
        <button className="btn btn-sm" onClick={() => load()}>
          刷新
        </button>
        <label
          style={{
            fontSize: 11,
            color: 'var(--text-secondary)',
            display: 'flex',
            alignItems: 'center',
            gap: 4,
            cursor: 'pointer',
          }}
        >
          <input type="checkbox" checked={showReadonly} onChange={toggleReadonly} /> 显示插件只读
        </label>
        <button
          className="btn btn-sm btn-primary"
          style={{ marginLeft: 4 }}
          onClick={() => openAdd('user_template')}
        >
          + 新增提示词
        </button>
      </div>

      <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', marginBottom: 12 }}>
        {tabMeta.map((tab) => (
          <button
            key={tab.id}
            className="btn btn-sm"
            onClick={() => setTab(tab.id)}
            style={{
              borderColor: activeTab === tab.id ? 'var(--accent)' : 'var(--border-strong)',
              color: activeTab === tab.id ? 'var(--accent)' : 'var(--text-secondary)',
            }}
          >
            {tab.label}（{countOf(tab.id)}）
          </button>
        ))}
      </div>

      {showBackups && (
        <div
          className="section"
          style={{
            marginBottom: 14,
            border: '1px solid var(--border)',
            borderRadius: 'var(--radius-sm)',
            padding: 12,
          }}
        >
          <h3 style={{ fontSize: 13, marginBottom: 8, color: 'var(--text-secondary)' }}>
            回收站（撤销删除/覆盖）
          </h3>
          {backups.length === 0 ? (
            <div style={{ fontSize: 12, color: 'var(--text-muted)' }}>
              回收站为空。用户提示词的删除与覆盖会自动备份到这里。
            </div>
          ) : (
            backups.map((backup) => (
              <div
                key={backup.backup_id}
                style={{
                  display: 'flex',
                  gap: 8,
                  alignItems: 'center',
                  padding: '6px 0',
                  borderBottom: '1px solid var(--border)',
                }}
              >
                <div style={{ flex: 1, minWidth: 0 }}>
                  <div style={{ fontSize: 12, fontWeight: 600 }}>{backup.entry.name}</div>
                  <div
                    style={{
                      fontSize: 11,
                      color: 'var(--text-muted)',
                      overflow: 'hidden',
                      textOverflow: 'ellipsis',
                      whiteSpace: 'nowrap',
                    }}
                  >
                    [{KIND_LABEL[backup.entry.kind] || backup.entry.kind}] {backup.entry.content}
                  </div>
                </div>
                <button className="btn btn-sm" onClick={() => restoreBackup(backup)}>
                  恢复
                </button>
                <button
                  className="btn btn-sm"
                  style={{ color: 'var(--danger)' }}
                  onClick={() => deleteBackup(backup)}
                >
                  清除
                </button>
              </div>
            ))
          )}
        </div>
      )}

      {draftOpen && (
        <div
          className="section"
          style={{
            marginBottom: 14,
            border: '1px solid var(--border-accent, var(--border))',
            borderRadius: 'var(--radius-sm)',
            padding: 12,
          }}
        >
          <h3 style={{ fontSize: 13, marginBottom: 8, color: 'var(--text-secondary)' }}>
            {draft.id ? '编辑提示词' : '新增提示词'}
          </h3>
          <div style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
            <div style={{ display: 'flex', gap: 8 }}>
              <input
                className="input"
                placeholder="名称"
                value={draft.name}
                onChange={(event) => setDraft({ ...draft, name: event.target.value })}
                style={{
                  flex: 1,
                  padding: '6px 8px',
                  border: '1px solid var(--border-strong)',
                  borderRadius: 'var(--radius-sm)',
                  background: 'var(--bg-input, var(--bg-card))',
                  color: 'var(--text)',
                }}
              />
              <select
                className="input"
                value={draft.kind}
                onChange={(event) => setDraft({ ...draft, kind: event.target.value })}
                style={{
                  padding: '6px 8px',
                  border: '1px solid var(--border-strong)',
                  borderRadius: 'var(--radius-sm)',
                  background: 'var(--bg-input, var(--bg-card))',
                  color: 'var(--text)',
                }}
              >
                <option value="user_template">用户提示词</option>
                <option value="system">系统提示词</option>
                <option value="role">角色人设</option>
              </select>
            </div>
            <textarea
              className="input"
              placeholder="提示词内容"
              rows={5}
              value={draft.content}
              onChange={(event) => setDraft({ ...draft, content: event.target.value })}
              style={{
                padding: '6px 8px',
                border: '1px solid var(--border-strong)',
                borderRadius: 'var(--radius-sm)',
                background: 'var(--bg-input, var(--bg-card))',
                color: 'var(--text)',
                resize: 'vertical',
              }}
            />
            <input
              className="input"
              placeholder="标签（逗号分隔，可选）"
              value={draft.tags}
              onChange={(event) => setDraft({ ...draft, tags: event.target.value })}
              style={{
                padding: '6px 8px',
                border: '1px solid var(--border-strong)',
                borderRadius: 'var(--radius-sm)',
                background: 'var(--bg-input, var(--bg-card))',
                color: 'var(--text)',
              }}
            />
            <div style={{ display: 'flex', gap: 8, justifyContent: 'flex-end' }}>
              <button className="btn btn-sm" onClick={() => setDraftOpen(false)}>
                取消
              </button>
              <button className="btn btn-sm btn-primary" onClick={saveDraft}>
                保存
              </button>
            </div>
          </div>
        </div>
      )}

      <div style={{ display: 'flex', flexDirection: 'column', gap: 10 }}>
        {filtered().length === 0 && (
          <div style={{ fontSize: 12, color: 'var(--text-muted)', padding: 12 }}>
            该分类暂无提示词。
          </div>
        )}

        {filtered().map((prompt) => {
          const isUser = !prompt.readonly
          const sourcePluginId = prompt.plugin_id || ''
          return (
            <div
              key={prompt.id}
              className="section"
              style={{
                border: '1px solid var(--border)',
                borderRadius: 'var(--radius-sm)',
                padding: 10,
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 4 }}>
                <span
                  style={{
                    fontSize: 11,
                    padding: '1px 6px',
                    borderRadius: 999,
                    background: 'var(--accent)',
                    color: '#fff',
                  }}
                >
                  {KIND_LABEL[prompt.kind] || prompt.kind}
                </span>
                {prompt.readonly ? (
                  <span
                    title="该提示词由插件贡献，受宿主装配管理"
                    style={{ fontSize: 11, color: 'var(--text-muted)' }}
                  >
                    🔒 插件贡献
                  </span>
                ) : (
                  <span title="可编辑" style={{ fontSize: 11, color: 'var(--text-muted)' }}>
                    {prompt.enabled ? '● 启用' : '○ 停用'}
                  </span>
                )}
                <span
                  style={{
                    fontSize: 12,
                    fontWeight: 600,
                    color: 'var(--text)',
                    flex: 1,
                    overflow: 'hidden',
                    textOverflow: 'ellipsis',
                    whiteSpace: 'nowrap',
                  }}
                >
                  {prompt.name}
                </span>
                {prompt.readonly && sourcePluginId && (
                  <span style={{ fontSize: 11, color: 'var(--text-muted)' }}>
                    来源·{sourcePluginId}
                  </span>
                )}
              </div>
              <div
                style={{
                  fontSize: 12,
                  color: 'var(--text-secondary)',
                  whiteSpace: 'pre-wrap',
                  marginBottom: 6,
                  maxHeight: 90,
                  overflowY: 'auto',
                }}
              >
                {prompt.content}
              </div>
              {(prompt.tags || []).length > 0 && (
                <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap', marginBottom: 6 }}>
                  {(prompt.tags || []).map((tag, tagIndex) => (
                    <span
                      key={tagIndex}
                      style={{
                        fontSize: 10,
                        padding: '1px 6px',
                        borderRadius: 999,
                        background: 'var(--bg-secondary, var(--bg-card))',
                        border: '1px solid var(--border)',
                        color: 'var(--text-muted)',
                      }}
                    >
                      #{tag}
                    </span>
                  ))}
                </div>
              )}
              <div style={{ display: 'flex', gap: 6, justifyContent: 'flex-end' }}>
                {isUser ? (
                  <>
                    <button className="btn btn-sm" onClick={() => openEdit(prompt)}>
                      编辑
                    </button>
                    <button className="btn btn-sm" onClick={() => togglePrompt(prompt)}>
                      {prompt.enabled ? '停用' : '启用'}
                    </button>
                    <button
                      className="btn btn-sm"
                      style={{ color: 'var(--danger)' }}
                      onClick={() => removePrompt(prompt)}
                    >
                      删除
                    </button>
                  </>
                ) : (
                  <>
                    <button
                      className="btn btn-sm"
                      title="恢复为该插件在宿主装配时的原始内容"
                      onClick={() => resetFactory(prompt)}
                    >
                      恢复出厂
                    </button>
                  </>
                )}
              </div>
            </div>
          )
        })}
      </div>
    </div>
  )
}
