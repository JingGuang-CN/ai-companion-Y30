//! 未知内容锚点兜底宿主（前端内容扩展 · 锚点管线）。
//!
//! 插件声明的 `content.anchor` 若不在宿主预留孔位（known_anchors）内，不丢弃：
//! 统一渲染进带 `data-content-anchor="<锚点名>"` 的通用容器，顺序保留。
//! 与 OverlayHost 的"未知槽位兜底"同构 —— 宿主对插件自由声明的新区域开放。

import React, { useCallback, useEffect, useRef, useState } from "react";
import { rpcSoft } from "../core.js";

function wrapHtml(html) {
  return `<!doctype html><html><head><meta charset="utf-8">
<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:auto;box-sizing:border-box;}</style>
</head><body class="y30-content-item">${html}</body></html>`;
}

export default function ContentHostFallback() {
  const [groups, setGroups] = useState(null); // [{anchor, items[]}]
  const mounted = useRef(true);

  const refresh = useCallback(async () => {
    const res = await rpcSoft("core.content.list", {}, null);
    // 响应结构：{ content: { known_anchors: [...], entries: [...] } }
    const payload = res && res.content ? res.content : null;
    const entries = (payload && Array.isArray(payload.entries)) ? payload.entries : [];
    const known = (payload && Array.isArray(payload.known_anchors)) ? payload.known_anchors : [];
    const byAnchor = new Map();
    for (const e of entries) {
      if (known.includes(e.anchor)) continue; // 已知锚点由各 ContentSlot 负责
      if (!byAnchor.has(e.anchor)) byAnchor.set(e.anchor, []);
      byAnchor.get(e.anchor).push(e);
    }
    const groups = Array.from(byAnchor.entries()).map(([anchor, items]) => ({
      anchor,
      items: items.sort((a, b) => (a.order ?? 0) - (b.order ?? 0)),
    }));
    if (mounted.current) setGroups(groups);
  }, []);

  useEffect(() => {
    mounted.current = true;
    refresh();
    const onChanged = () => refresh();
    window.addEventListener("y30:plugins-changed", onChanged);
    return () => {
      mounted.current = false;
      window.removeEventListener("y30:plugins-changed", onChanged);
    };
  }, [refresh]);

  if (!groups || groups.length === 0) return null;

  return (
    <div className="y30-content-host-fallback">
      {groups.map((g) => (
        <div key={g.anchor} className="y30-content-anchor" data-content-anchor={g.anchor}>
          <div className="y30-content-anchor-name">{g.anchor}</div>
          {g.items.map((it) => (
            <div key={it.id} className="y30-content-item" data-content-id={it.id} title={it.title || it.id}>
              <iframe
                className="y30-content-frame"
                title={it.title || it.id}
                srcDoc={wrapHtml(it.html)}
                sandbox="allow-scripts allow-forms allow-modals"
                loading="lazy"
              />
            </div>
          ))}
        </div>
      ))}
    </div>
  );
}