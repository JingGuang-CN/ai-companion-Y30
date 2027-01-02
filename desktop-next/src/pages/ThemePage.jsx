import React from 'react'
import { ICONS } from '../components/Icons.jsx'

const TOKEN_LABELS = [
  ['bg', '页面背景'],
  ['card', '卡片背景'],
  ['text', '正文文字'],
  ['textSecondary', '次要文字'],
]

export default function ThemePage({ appearance, currentMode, error, onCall, onPickBackground, onOpenPlugins }) {
  const editMode = currentMode === 'dark' ? 'dark' : 'light'

  if (!appearance) {
    return (
      <section className="page">
        <div className="page-header">
          <div>
            <h2>主题</h2>
          </div>
        </div>
        <div className="page-content">
          <div className="empty-state">
            <div className="icon">{ICONS.palette}</div>
            <div className="text">theme 插件未运行</div>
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
          <h2>主题</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge accent">{appearance.mode === 'dark' ? '深色' : '浅色'}</span>
        </div>
      </div>

      <div className="page-content">
        {error && <div className="alert">{error}</div>}

        <div className="card">
          <div className="card-row">
            <h3>主题色</h3>
          </div>
          <div className="color-row">
            <input
              type="color"
              data-color="accent"
              value={appearance.accent}
              onChange={(e) => onCall('setAccent', [e.target.value])}
            />
            <code className="color-hex">{appearance.accent}</code>
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>{editMode === 'dark' ? '深色配色' : '浅色配色'}</h3>
          </div>
          {TOKEN_LABELS.map(([token, label]) => (
            <div className="color-row" key={token}>
              <span className="color-label">{label}</span>
              <input
                type="color"
                data-color={token}
                value={appearance[editMode][token]}
                onChange={(e) => onCall('setColor', [editMode, token, e.target.value])}
              />
              <code className="color-hex">{appearance[editMode][token]}</code>
            </div>
          ))}
          <div className="card-foot">
            <button type="button" className="btn btn-sm" onClick={() => onCall('resetColors', [])}>
              恢复默认颜色
            </button>
          </div>
        </div>

        <div className="card">
          <div className="card-row">
            <h3>背景图片</h3>
            <span className="badge">{appearance.background || '未设置'}</span>
          </div>
          {appearance.backgroundUrl ? (
            <div
              className="bg-preview"
              style={{ backgroundImage: `url("${appearance.backgroundUrl}")` }}
              onClick={onPickBackground}
              title="点击更换背景图片"
            />
          ) : (
            <div className="bg-empty" onClick={onPickBackground}>
              点击选择图片 · png / jpg / webp / gif / bmp
            </div>
          )}
          <div className="card-foot">
            <button type="button" className="btn btn-primary btn-sm" onClick={onPickBackground}>
              {appearance.background ? '更换图片' : '选择图片'}
            </button>
            {appearance.background && (
              <button type="button" className="btn btn-sm" onClick={() => onCall('clearBackground', [])}>
                移除背景
              </button>
            )}
          </div>
        </div>
      </div>
    </section>
  )
}
