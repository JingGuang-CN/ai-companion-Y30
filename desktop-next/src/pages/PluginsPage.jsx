import React from 'react'

export default function PluginsPage({ plugins, running, total, onToggle }) {
  const stateCls = (p) => {
    if (!p.wanted) return ''
    if (p.state === 2) return 'on'
    if (p.state === 0) return 'warn'
    if (p.state === 3) return 'off'
    return ''
  }
  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>插件管理</h2>
        </div>
        <div className="page-header-actions">
          <span className="badge">
            {running} / {total} 运行中
          </span>
        </div>
      </div>
      <div className="page-content">
        <div className="plugin-list">
          {plugins.map((p) => (
            <div key={p.id} className={'plugin-card' + (p.wanted ? '' : ' disabled')}>
              <div className="plugin-body">
                <div className="plugin-info">
                  <div className="plugin-name">
                    {p.name.replace(/^@y30\//, '')}
                    <span className="plugin-version">v{p.version}</span>
                    <span className={'badge ' + stateCls(p)}>{p.stateName}</span>
                  </div>
                </div>
              </div>
              <div className="plugin-actions">
                <label className="toggle-switch" title={p.wanted ? '停用' : '启用'}>
                  <input
                    type="checkbox"
                    checked={p.wanted}
                    data-plugin={p.id}
                    aria-label={`开关 ${p.id}`}
                    onChange={() => onToggle(p.id, p.wanted)}
                  />
                  <span className="toggle-slider" />
                </label>
              </div>
            </div>
          ))}
        </div>
      </div>
    </section>
  )
}
