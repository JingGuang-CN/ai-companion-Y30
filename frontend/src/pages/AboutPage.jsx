export default function AboutPage() {
  const shortcuts = [
    { keys: 'Ctrl+1', action: '切换到系统页面' },
    { keys: 'Ctrl+2', action: '切换到设置页面' },
    { keys: 'Ctrl+3', action: '切换到插件页面' },
    { keys: 'Ctrl+4', action: '切换到关于页面' },
  ]

  return (
    <div className="page">
      <div className="page-header">
        <h2>关于</h2>
      </div>
      <div className="page-content">
        <div className="section">
          <h3>应用信息</h3>
          <div className="info-grid">
            <div className="info-item">
              <span className="info-label">应用名称</span>
              <span className="info-value">YoruPrism Companion</span>
            </div>
            <div className="info-item">
              <span className="info-label">版本</span>
              <span className="info-value">0.1.0</span>
            </div>
            <div className="info-item">
              <span className="info-label">框架</span>
              <span className="info-value">React 18 + Vite 5</span>
            </div>
            <div className="info-item">
              <span className="info-label">UI 风格</span>
              <span className="info-value">QFluentWidgets (Fluent Design)</span>
            </div>
          </div>
        </div>

        <div className="section">
          <h3>快捷键一览</h3>
          <div className="section-desc">以下快捷键可在任意页面使用。</div>
          <div style={{ display: 'flex', flexDirection: 'column', gap: '8px' }}>
            {shortcuts.map((shortcut) => (
              <div
                key={shortcut.keys}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: '16px',
                  padding: '10px 14px',
                  background: 'var(--bg-card)',
                  borderRadius: 'var(--radius-sm)',
                  border: '1px solid var(--border)',
                }}
              >
                <span
                  style={{
                    fontFamily: "'Cascadia Code', 'Consolas', monospace",
                    fontSize: '13px',
                    padding: '3px 10px',
                    background: 'rgba(0,0,0,0.04)',
                    borderRadius: '3px',
                    fontWeight: 500,
                    minWidth: '80px',
                    textAlign: 'center',
                  }}
                >
                  {shortcut.keys}
                </span>
                <span style={{ fontSize: '14px', color: 'var(--text-secondary)' }}>
                  {shortcut.action}
                </span>
              </div>
            ))}
          </div>
        </div>

        <div className="section">
          <h3>关于本应用</h3>
          <p style={{ fontSize: '14px', color: 'var(--text-secondary)', lineHeight: 1.8 }}>
            YoruPrism Companion 是一个薄核心桌面 AI 伴侣应用：内置基础设置与关于。
            其余能力（聊天、立绘渲染、对话记忆、TTS 语音、日记、Agent 等）均按照「一切皆插件」的
            设计待由后续插件提供。插件通过 registerRenderer
            注册页面形态，位置/特性由配置驱动，不写死。
          </p>
        </div>
      </div>
    </div>
  )
}
