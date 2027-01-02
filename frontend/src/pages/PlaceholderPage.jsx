import React from 'react'

export default function PlaceholderPage({ title = '（未命名）', note = '' }) {
  return (
    <div className="page">
      <div className="gap-block">
        <span className="gap-badge">Gap</span>
        <div>
          <h2>{title}</h2>
          <p className="muted">
            {note ||
              '该能力尚未接入渲染器：请在协调器注册表中注册对应的 renderer 组件，插件安装后此页将由真实组件填充。'}
          </p>
        </div>
      </div>
    </div>
  )
}
