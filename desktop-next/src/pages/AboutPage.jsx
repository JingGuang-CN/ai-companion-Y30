import React from 'react'

export default function AboutPage() {
  return (
    <section className="page">
      <div className="page-header">
        <div>
          <h2>关于</h2>
          <div className="page-sub">Y30 Desktop Next · v0.0.1</div>
        </div>
      </div>
      <div className="page-content">
        <div className="card">
          <dl className="kv">
            <dt>外壳</dt>
            <dd>Electron</dd>
            <dt>运行时</dt>
            <dd>Node + Cordis 4</dd>
            <dt>前端</dt>
            <dd>React 19 + Vite</dd>
            <dt>插件</dt>
            <dd>plugins/ 下每个目录一个模块</dd>
            <dt>旧桌面端</dt>
            <dd>已归档</dd>
          </dl>
        </div>
      </div>
    </section>
  )
}
