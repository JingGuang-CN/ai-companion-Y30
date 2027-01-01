//! 占位页 —— 协调器回落的渲染器。
//!
//! 当某 UI 条目的 renderer 未被（插件）注册、或没有激活页时，协调器如实渲染本页：
//! 提示"该能力由插件提供，请注册对应渲染器"，而不是崩页或假装有内容。
//! 这也对应 Y30「坏扩展产出 Gap、不静默吞」的契约——这里展示 Gap 而非伪造数据。

import React from "react";

export default function PlaceholderPage({ title = "（未命名）", note = "" }) {
  return (
    <div className="page">
      <div className="gap-block">
        <span className="gap-badge">Gap</span>
        <div>
          <h2>{title}</h2>
          <p className="muted">
            {note || "该能力尚未接入渲染器：请在协调器注册表中注册对应的 renderer 组件，插件安装后此页将由真实组件填充。"}
          </p>
        </div>
      </div>
    </div>
  );
}