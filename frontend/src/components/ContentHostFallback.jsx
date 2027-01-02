//!

import React, { useCallback, useEffect, useRef, useState } from "react";
import { rpcSoft } from "../core.js";

function wrapHtml(html) {
  return `<!doctype html><html><head><meta charset="utf-8">
<style>html,body{margin:0;padding:0;width:100%;height:100%;overflow:auto;box-sizing:border-box;}</style>
</head><body class="yoruprism-content-item">${html}</body></html>`;
}

export default function ContentHostFallback() {
  const [groups, setGroups] = useState(null); // [{anchor, items[]}]
  const mounted = useRef(true);

  const refresh = useCallback(async () => {
    const res = await rpcSoft("core.content.list", {}, null);
    const payload = res && res.content ? res.content : null;
    const entries = (payload && Array.isArray(payload.entries)) ? payload.entries : [];
    const known = (payload && Array.isArray(payload.known_anchors)) ? payload.known_anchors : [];
    const byAnchor = new Map();
    for (const e of entries) {
      if (known.includes(e.anchor)) continue;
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
    window.addEventListener("yoruprism:plugins-changed", onChanged);
    return () => {
      mounted.current = false;
      window.removeEventListener("yoruprism:plugins-changed", onChanged);
    };
  }, [refresh]);

  if (!groups || groups.length === 0) return null;

  return (
    <div className="yoruprism-content-host-fallback">
      {groups.map((g) => (
        <div key={g.anchor} className="yoruprism-content-anchor" data-content-anchor={g.anchor}>
          <div className="yoruprism-content-anchor-name">{g.anchor}</div>
          {g.items.map((it) => (
            <div key={it.id} className="yoruprism-content-item" data-content-id={it.id} title={it.title || it.id}>
              <iframe
                className="yoruprism-content-frame"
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
